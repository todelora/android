package com.alondra1.app.data.sync

import com.alondra1.app.auth.ApiClient
import com.alondra1.app.auth.ApiException
import com.alondra1.app.auth.SessionStore
import com.alondra1.app.core.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

/**
 * Adaptive sync on this phone (BL-098; backend ADR 0009, runbook adaptive-sync.md). While the app is in the foreground
 * it sends heartbeats, follows the server's effective policy until it expires (sync interval, upload debounce, event
 * stream, conflict boost) and pulls when told to. In the background it sends one `background` heartbeat, closes the
 * stream and leaves the phone to WorkManager, as before. A server without the heartbeat (404), or with adaptive sync
 * off, changes nothing: the usual schedule stays. The policy is never stored as the user's preference.
 */
class AdaptiveSync(
    private val api: ApiClient,
    private val session: SessionStore,
    private val engine: SyncEngine,
    private val time: TimeSource,
    private val scope: CoroutineScope,
    private val events: SyncEventSource = ApiSyncEventSource(api),
    private val random: Random = Random.Default,
    /** The usual schedule: WorkManager a few seconds after a change (background, or no adaptive policy). */
    private val legacyRequestSync: () -> Unit = {},
    /** The preferred interval in minutes, from the heartbeat: the background schedule follows it. */
    private val onPreferredInterval: (Int) -> Unit = {},
    /** Base of the reconnect backoff when the server sent no `retry` hint (shorter only in tests). */
    private val retryHintMillis: Long = Backoff.RETRY_HINT_MILLIS,
) {
    val schedule = AdaptiveSchedule()
    private val _heartbeats = MutableStateFlow<Heartbeat?>(null)
    /** The last heartbeat answer (null before the first, or when the server has no adaptive sync). */
    val heartbeats: StateFlow<Heartbeat?> = _heartbeats

    @Volatile var foreground = false
        private set
    private var foregroundJob: Job? = null
    @Volatile private var eventsJob: Job? = null
    @Volatile private var uploadJob: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val syncs = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var heartbeatWanted = false
    @Volatile private var lastHeartbeat: Instant? = null
    @Volatile private var unsupportedUntil: Instant? = null
    @Volatile private var rateLimitedUntil: Instant? = null
    @Volatile private var preferredMinutes: Int? = null
    private val heartbeatLock = Mutex()

    init {
        engine.onSyncHint = { hint ->
            schedule.boost(hint, time.now())
            if (hint.pullNow && foreground) requestSync()
            wake.trySend(Unit)
        }
    }

    private fun ready(): Boolean {
        val s = session.state.value
        return api.configured && s.signedIn && s.tenantId != null && s.syncEnabled
    }

    // ------------------------------------------------------------------------------------------- lifecycle

    /** App start and every resume: heartbeat and sync at once, then follow the policy while in the foreground. */
    @Synchronized fun onForeground() {
        if (foreground) return
        foreground = true
        foregroundJob?.cancel()
        foregroundJob = scope.launch { runForeground() }
    }

    /** Backgrounded: stream closed, best-effort departure and flush; WorkManager takes over. */
    @Synchronized fun onBackground() {
        if (!foreground) return
        foreground = false
        val hadUpload = uploadJob?.isActive == true
        foregroundJob?.cancel(); foregroundJob = null
        eventsJob?.cancel(); eventsJob = null
        uploadJob?.cancel(); uploadJob = null
        scope.launch {
            if (ready() && schedule.heartbeat?.capabilities?.adaptive == true) runCatching { heartbeat("background") }
            if (hadUpload || (ready() && engine.pendingCount() > 0)) legacyRequestSync()
        }
    }

    /** Sync was turned on or off, or the account changed: start over with the new state. */
    @Synchronized fun restart() {
        if (!ready()) { schedule.forget(); engine.autoResolve = false; _heartbeats.value = null; preferredMinutes = null }
        while (syncs.tryReceive().isSuccess) Unit // a sync asked for under the old state is not run under the new one
        if (!foreground) return
        foreground = false
        foregroundJob?.cancel(); eventsJob?.cancel(); uploadJob?.cancel()
        onForeground()
    }

    /** A local change was queued: upload as the policy says (debounced, batched) or as before. */
    fun localChange() {
        if (!foreground) return legacyRequestSync()
        when (val plan = schedule.uploadPlan(time.now(), random)) {
            UploadPlan.Legacy -> legacyRequestSync()
            UploadPlan.Batch -> Unit // the next interval sync sends it (and WorkManager in the background)
            is UploadPlan.After -> {
                uploadJob?.cancel()
                uploadJob = scope.launch { delay(plan.millis); requestSync() }
            }
        }
    }

    /** The settings changed or the stream sent `policy`: heartbeat soon (spaced, the server allows 20 a minute). */
    fun requestHeartbeat() { heartbeatWanted = true; wake.trySend(Unit) }

    private fun requestSync() { if (foreground) syncs.trySend(Unit) else legacyRequestSync() }

    // ------------------------------------------------------------------------------------------- heartbeat

    /**
     * Sends one heartbeat and adopts its answer. Null when nothing was learnt (not set up, offline, rate limited, or
     * a server without adaptive sync, which then keeps the usual schedule).
     */
    suspend fun heartbeat(state: String = "foreground"): Heartbeat? = heartbeatLock.withLock {
        val s = session.state.value
        val tenant = s.tenantId
        if (!ready() || tenant == null) return null
        val now = time.now()
        if (unsupportedUntil?.let { now.isBefore(it) } == true) return null
        if (rateLimitedUntil?.let { now.isBefore(it) } == true) return null
        // Scheduling counts attempts, so an unreachable server is asked again at the interval, not every second.
        if (state == "foreground") lastHeartbeat = now
        val body = buildJsonObject {
            put("state", state)
            session.cursor()?.let { put("cursor", it) }
        }
        val answer = try {
            api.call("POST", "/v1/sync/heartbeat", body, tenant)
        } catch (e: ApiException) {
            when {
                // An older server: no heartbeat at all. Ask again after a while (an update may bring it).
                (e.status == 404 && e.code != "TENANT_NOT_FOUND") || e.status == 405 || e.status == 501 -> {
                    unsupportedUntil = now.plus(UNSUPPORTED_RECHECK)
                    schedule.forget(); engine.autoResolve = false; _heartbeats.value = null
                }
                e.status == 429 -> rateLimitedUntil = now.plusSeconds((e.retryAfterSeconds ?: 60).coerceIn(5, 600))
            }
            return null // offline or refused: the last policy holds until it expires
        }
        val received = time.now()
        val hb = Heartbeat.parse(answer) ?: return null
        schedule.accept(hb, now, received)
        engine.clockOffsetMillis = schedule.offsetMillis
        engine.autoResolve = hb.capabilities.autoResolve
        (answer["preference"] as? kotlinx.serialization.json.JsonObject)?.get("interval_minutes")
            ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() }
            ?.takeIf { it in SyncPreference.INTERVALS && it != preferredMinutes }
            ?.let { preferredMinutes = it; onPreferredInterval(it) }
        _heartbeats.value = hb
        hb
    }

    // ------------------------------------------------------------------------------------------- foreground loop

    private suspend fun runForeground() = coroutineScope {
        launch { for (s in syncs) if (ready()) runCatching { engine.syncNow() } }
        if (ready()) {
            heartbeat()
            requestSync() // startup and resume: sync at once
        }
        while (isActive && foreground) {
            updateEvents(this)
            val now = time.now()
            val adaptive = schedule.policy(now) != null
            val lastHb = lastHeartbeat ?: now
            val nextHeartbeat = when {
                !ready() -> null
                heartbeatWanted -> lastHb.plus(HEARTBEAT_SPACING)
                // Also after the policy expired (a missed heartbeat): ask again at the default interval.
                adaptive || schedule.heartbeat?.capabilities?.adaptive == true -> lastHb.plusSeconds(schedule.heartbeatSeconds(now))
                else -> null // usual schedule: heartbeats only at resume (and when asked)
            }
            val lastSync = engine.status.value.lastSynced ?: now
            val nextSync = if (ready() && (adaptive || schedule.boosted(now))) lastSync.plusSeconds(schedule.syncIntervalSeconds(now)) else null
            val expiry = schedule.heartbeat?.policy?.expiresAt?.minusMillis(schedule.offsetMillis)?.takeIf { adaptive }
            val due = listOfNotNull(nextHeartbeat, nextSync, expiry).minOrNull()
            val wait = due?.let { Duration.between(now, it).toMillis().coerceIn(MIN_WAIT_MILLIS, MAX_WAIT_MILLIS) } ?: MAX_WAIT_MILLIS
            withTimeoutOrNull(wait) { wake.receive() }
            if (!foreground) break
            val t = time.now()
            if (nextHeartbeat != null && !t.isBefore(nextHeartbeat)) {
                heartbeatWanted = false
                if (heartbeat()?.changesPending == true) requestSync()
            }
            val syncDue = engine.status.value.lastSynced ?: t
            if (ready() && (schedule.policy(t) != null || schedule.boosted(t)) &&
                !t.isBefore(syncDue.plusSeconds(schedule.syncIntervalSeconds(t)))) requestSync()
        }
    }

    // ------------------------------------------------------------------------------------------- event stream

    private fun updateEvents(parent: CoroutineScope) {
        val wanted = foreground && ready() && schedule.eventsWanted(time.now())
        val running = eventsJob?.isActive == true
        if (wanted && !running) eventsJob = parent.launch { runEvents() }
        if (!wanted && running) { eventsJob?.cancel(); eventsJob = null }
    }

    private class Revoked : RuntimeException()

    /** Connects while the policy wants the stream; reconnects with backoff and jitter, pulling once per connection. */
    private suspend fun runEvents() = coroutineScope {
        var attempt = 0
        while (isActive && foreground && ready() && schedule.eventsWanted(time.now())) {
            val tenant = session.state.value.tenantId ?: break
            var connected = false
            val end = try {
                events.connect(tenant) { event ->
                    when (event.type) {
                        "ready" -> { connected = true; attempt = 0; requestSync() } // nothing missed is replayed: pull once
                        "changes" -> requestSync()
                        "policy" -> requestHeartbeat()
                        "revoked" -> { engine.revoked(); throw Revoked() }
                    }
                }
            } catch (e: Revoked) {
                restart()
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                StreamEnd.Failed
            }
            val retry = when (end) {
                is StreamEnd.Refused -> when {
                    end.code == "SYNC_EVENTS_LIMIT" || end.status == 429 -> {
                        // Too many streams: the heartbeat's changes_pending covers it until the limit window passes.
                        schedule.eventsRefusedUntil = time.now().plusSeconds((end.retryAfterSeconds ?: 60).coerceIn(60, 900))
                        null
                    }
                    end.code == "SYNC_EVENTS_UNAVAILABLE" || end.status == 404 -> {
                        schedule.eventsRefusedUntil = time.now().plus(UNSUPPORTED_RECHECK) // heartbeat only
                        null
                    }
                    end.status == 401 || end.code == "TENANT_NOT_FOUND" -> null // the next sync reports it
                    else -> Backoff.delayMillis(++attempt, random, retryHintMillis)
                }
                is StreamEnd.Closed -> Backoff.delayMillis(if (connected) 0 else ++attempt, random, end.retryMillis ?: retryHintMillis)
                StreamEnd.Failed -> Backoff.delayMillis(++attempt, random, retryHintMillis)
            } ?: break
            delay(retry)
        }
    }

    companion object {
        val HEARTBEAT_SPACING: Duration = Duration.ofSeconds(10)
        val UNSUPPORTED_RECHECK: Duration = Duration.ofHours(1)
        const val MIN_WAIT_MILLIS = 1_000L
        const val MAX_WAIT_MILLIS = 15 * 60_000L
    }
}
