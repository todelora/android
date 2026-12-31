package com.alondra1.app.data.sync

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import kotlin.random.Random

/*
 * Adaptive sync (BL-098; backend ADR 0009, contract `/v1/sync/heartbeat`). Pure parts: the heartbeat answer, the
 * effective schedule it gives this device, the conflict boost and the reconnect backoff. No Android, no I/O.
 */

data class SyncCapabilities(val adaptive: Boolean = false, val autoResolve: Boolean = false, val events: Boolean = false)

/** The server's effective policy: bounded, expiring, never stored as the user's preference. */
data class EffectivePolicy(
    val mode: String,
    val state: String,
    val syncIntervalSeconds: Long,
    val heartbeatIntervalSeconds: Long,
    val leaseSeconds: Long,
    val debounceMinMs: Long,
    val debounceMaxMs: Long,
    val channel: String,
    val conflictIntervalSeconds: Long,
    val conflictBoostSeconds: Long,
    val expiresAt: Instant,
)

data class Heartbeat(
    val serverTime: Instant,
    val capabilities: SyncCapabilities,
    val policy: EffectivePolicy?,
    val foregroundDevices: Int,
    /** Null when no cursor was sent (or the server does not say). */
    val changesPending: Boolean?,
) {
    companion object {
        /** Reads a heartbeat answer; null when it is not one (then the device keeps its usual schedule). */
        fun parse(o: JsonObject): Heartbeat? {
            val serverTime = o.instant("server_time") ?: return null
            val caps = o["capabilities"] as? JsonObject
            val p = o["policy"] as? JsonObject
            val policy = p?.let {
                EffectivePolicy(
                    mode = it.string("mode") ?: "adaptive",
                    state = it.string("state") ?: "single_device",
                    syncIntervalSeconds = it.long("sync_interval_seconds")?.takeIf { s -> s > 0 } ?: DEFAULT_INTERVAL_SECONDS,
                    heartbeatIntervalSeconds = it.long("heartbeat_interval_seconds")?.coerceAtLeast(0) ?: 0,
                    leaseSeconds = it.long("lease_seconds") ?: 0,
                    debounceMinMs = it.long("upload_debounce_min_ms")?.coerceAtLeast(0) ?: 0,
                    debounceMaxMs = it.long("upload_debounce_max_ms")?.coerceAtLeast(0) ?: 0,
                    channel = it.string("channel") ?: "none",
                    conflictIntervalSeconds = it.long("conflict_interval_seconds")?.takeIf { s -> s > 0 } ?: CONFLICT_INTERVAL_SECONDS,
                    conflictBoostSeconds = it.long("conflict_boost_seconds")?.takeIf { s -> s > 0 } ?: CONFLICT_BOOST_SECONDS,
                    expiresAt = it.instant("expires_at") ?: serverTime,
                )
            }
            return Heartbeat(
                serverTime = serverTime,
                capabilities = SyncCapabilities(
                    adaptive = caps?.bool("adaptive") == true,
                    autoResolve = caps?.bool("auto_resolve") == true,
                    events = caps?.bool("events") == true,
                ),
                policy = policy,
                foregroundDevices = (o["foreground_devices"]?.jsonPrimitive?.intOrNull) ?: 1,
                changesPending = o.bool("changes_pending"),
            )
        }
    }
}

/** Push answer's `sync_hint`: pull now, then sync every [intervalSeconds] for [durationSeconds]. */
data class SyncHint(val pullNow: Boolean, val intervalSeconds: Long, val durationSeconds: Long) {
    companion object {
        fun parse(o: JsonObject?): SyncHint? = o?.let {
            SyncHint(it.bool("pull_now") == true,
                it.long("interval_seconds")?.takeIf { s -> s > 0 } ?: CONFLICT_INTERVAL_SECONDS,
                it.long("duration_seconds")?.takeIf { s -> s > 0 } ?: CONFLICT_BOOST_SECONDS)
        }
    }
}

const val DEFAULT_INTERVAL_SECONDS = 15 * 60L
const val DEFAULT_HEARTBEAT_SECONDS = 5 * 60L
const val CONFLICT_INTERVAL_SECONDS = 30L
const val CONFLICT_BOOST_SECONDS = 600L
/** Never faster than this, whatever a server says (a bad answer cannot make the phone spin). */
const val MIN_INTERVAL_SECONDS = 10L
/** A conflict boost never lasts longer than this. */
const val MAX_BOOST_SECONDS = 3600L

/** What a local change should do now. */
sealed interface UploadPlan {
    /** No adaptive policy: the usual WorkManager debounce. */
    data object Legacy : UploadPlan
    /** One foreground device: batched until the next interval. */
    data object Batch : UploadPlan
    /** Several devices or Real-time: upload after this many milliseconds. */
    data class After(val millis: Long) : UploadPlan
}

/**
 * The schedule this device follows: the last heartbeat's policy until it expires, a bounded conflict boost, and the
 * usual schedule otherwise. Times are this device's clock; the policy's expiry is compared on the server's clock
 * (local time plus the offset the heartbeat observed).
 */
class AdaptiveSchedule {
    @Volatile var heartbeat: Heartbeat? = null
        private set
    /** Server time minus local time, as observed at the last heartbeat (0 before the first). */
    @Volatile var offsetMillis: Long = 0
        private set
    @Volatile private var boostUntil: Instant? = null
    @Volatile private var boostSeconds: Long = CONFLICT_INTERVAL_SECONDS
    /** The stream was refused (429) or is not offered (404) for this policy: rely on changes_pending. */
    @Volatile var eventsRefusedUntil: Instant? = null

    /** Records a heartbeat answer sent at [sentAt] and received at [receivedAt] (local clock). */
    fun accept(hb: Heartbeat, sentAt: Instant, receivedAt: Instant) {
        val midpoint = sentAt.toEpochMilli() + (receivedAt.toEpochMilli() - sentAt.toEpochMilli()) / 2
        offsetMillis = hb.serverTime.toEpochMilli() - midpoint
        heartbeat = hb
    }

    /** The server does not offer adaptive sync (404) or is unreachable: back to the usual schedule. */
    fun forget() { heartbeat = null; eventsRefusedUntil = null }

    fun serverNow(local: Instant): Instant = local.plusMillis(offsetMillis)

    /** The policy to obey now, or null (usual schedule). */
    fun policy(now: Instant): EffectivePolicy? {
        val hb = heartbeat ?: return null
        if (!hb.capabilities.adaptive) return null
        val p = hb.policy ?: return null
        return p.takeIf { serverNow(now).isBefore(it.expiresAt) }
    }

    fun autoResolve(): Boolean = heartbeat?.capabilities?.autoResolve == true

    fun boosted(now: Instant): Boolean = boostUntil?.let { now.isBefore(it) } == true

    /** A merged conflict: pull now (the caller does) and sync at the short interval for a bounded time. */
    fun boost(hint: SyncHint, now: Instant) {
        val p = heartbeat?.policy
        boostSeconds = hint.intervalSeconds.coerceAtLeast(MIN_INTERVAL_SECONDS)
        val duration = hint.durationSeconds.takeIf { it > 0 } ?: p?.conflictBoostSeconds ?: CONFLICT_BOOST_SECONDS
        boostUntil = now.plusSeconds(duration.coerceAtMost(MAX_BOOST_SECONDS))
    }

    /** Seconds between foreground syncs: the boost, else the policy, else [legacySeconds]. */
    fun syncIntervalSeconds(now: Instant, legacySeconds: Long = DEFAULT_INTERVAL_SECONDS): Long {
        val base = policy(now)?.syncIntervalSeconds ?: legacySeconds
        val chosen = if (boosted(now)) minOf(base, boostSeconds) else base
        return chosen.coerceAtLeast(MIN_INTERVAL_SECONDS)
    }

    /** Seconds until the next foreground heartbeat (0 or missing: the default 5 minutes). */
    fun heartbeatSeconds(now: Instant): Long =
        (policy(now)?.heartbeatIntervalSeconds?.takeIf { it > 0 } ?: DEFAULT_HEARTBEAT_SECONDS).coerceAtLeast(MIN_INTERVAL_SECONDS)

    fun uploadPlan(now: Instant, random: Random): UploadPlan {
        val p = policy(now) ?: return UploadPlan.Legacy
        if (p.debounceMinMs <= 0 && p.debounceMaxMs <= 0) return UploadPlan.Batch
        val lo = p.debounceMinMs
        val hi = maxOf(p.debounceMaxMs, lo)
        return UploadPlan.After(if (hi == lo) lo else random.nextLong(lo, hi + 1))
    }

    /** True while the policy asks for the event stream and nothing refused it. */
    fun eventsWanted(now: Instant): Boolean {
        val p = policy(now) ?: return false
        if (p.channel != "events" || heartbeat?.capabilities?.events != true) return false
        return eventsRefusedUntil?.let { !now.isBefore(it) } ?: true
    }
}

/**
 * Exponential backoff with jitter for reconnecting the event stream: attempt 0 waits about the server's retry hint,
 * each failure doubles it up to [maxMillis]; the wait is drawn between half and all of that (no herd of devices).
 */
object Backoff {
    const val RETRY_HINT_MILLIS = 10_000L
    const val MAX_MILLIS = 5 * 60_000L

    fun delayMillis(attempt: Int, random: Random, baseMillis: Long = RETRY_HINT_MILLIS, maxMillis: Long = MAX_MILLIS): Long {
        val base = baseMillis.coerceAtLeast(100)
        val ceiling = if (attempt >= 20) maxMillis else minOf(maxMillis, base shl attempt.coerceAtLeast(0))
        val floor = ceiling / 2
        return random.nextLong(floor, ceiling + 1)
    }
}

private fun JsonObject.string(key: String) = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
private fun JsonObject.long(key: String) = string(key)?.toLongOrNull()
private fun JsonObject.bool(key: String) = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull
private fun JsonObject.instant(key: String) = string(key)?.let { runCatching { Instant.parse(it) }.getOrNull()
    ?: runCatching { java.time.OffsetDateTime.parse(it).toInstant() }.getOrNull() }
