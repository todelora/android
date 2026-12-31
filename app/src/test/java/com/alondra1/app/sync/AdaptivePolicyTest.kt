package com.alondra1.app.sync

import com.alondra1.app.data.sync.AdaptiveSchedule
import com.alondra1.app.data.sync.Backoff
import com.alondra1.app.data.sync.Heartbeat
import com.alondra1.app.data.sync.SseParser
import com.alondra1.app.data.sync.SyncEvent
import com.alondra1.app.data.sync.SyncHint
import com.alondra1.app.data.sync.SyncPreference
import com.alondra1.app.data.sync.UploadPlan
import com.alondra1.app.data.sync.WireMapper
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.random.Random

/** Adaptive sync policy, conflict boost, reconnect backoff and the event-stream parser (BL-098; pure, no Android). */
class AdaptivePolicyTest {
    private val t0 = Instant.parse("2026-12-31T10:00:00Z")

    private fun heartbeat(state: String = "single_device", interval: Int = 900, hb: Int = 300, min: Int = 0, max: Int = 0, channel: String = "none",
                          adaptive: Boolean = true, events: Boolean = false, serverTime: Instant = t0, expires: Instant = t0.plusSeconds(300),
                          pending: Boolean? = null) = Heartbeat.parse(WireMapper.json.parseToJsonElement("""
        {"server_time":"$serverTime","capabilities":{"adaptive":$adaptive,"auto_resolve":true,"events":$events},
         "preference":{"mode":"adaptive","interval_minutes":15},
         "policy":{"mode":"adaptive","state":"$state","sync_interval_seconds":$interval,"heartbeat_interval_seconds":$hb,"lease_seconds":720,
                   "upload_debounce_min_ms":$min,"upload_debounce_max_ms":$max,"channel":"$channel","conflict_interval_seconds":30,
                   "conflict_boost_seconds":600,"expires_at":"$expires"},
         "foreground_devices":1${pending?.let { ""","changes_pending":$it""" } ?: ""}}""").jsonObject)!!

    private fun scheduleWith(hb: Heartbeat, at: Instant = t0) = AdaptiveSchedule().apply { accept(hb, at, at) }

    @Test fun heartbeatAnswerIsRead() {
        val hb = heartbeat(state = "multi_device", interval = 900, min = 2000, max = 4000, channel = "events", events = true, pending = true)
        assertTrue(hb.capabilities.adaptive && hb.capabilities.autoResolve && hb.capabilities.events)
        assertEquals("multi_device", hb.policy!!.state)
        assertEquals(2000L, hb.policy!!.debounceMinMs)
        assertEquals(true, hb.changesPending)
        assertNull("no cursor sent: nothing said", heartbeat().changesPending)
    }

    @Test fun singleDeviceBatchesUntilTheInterval() {
        val s = scheduleWith(heartbeat(interval = 900, hb = 300))
        assertEquals(UploadPlan.Batch, s.uploadPlan(t0, Random(1)))
        assertEquals(900L, s.syncIntervalSeconds(t0))
        assertEquals(300L, s.heartbeatSeconds(t0))
        assertFalse(s.eventsWanted(t0))
    }

    @Test fun multiDeviceDebouncesWithinTheRange() {
        val s = scheduleWith(heartbeat(state = "multi_device", min = 2000, max = 4000, channel = "events", events = true))
        repeat(200) {
            val plan = s.uploadPlan(t0, Random(it)) as UploadPlan.After
            assertTrue(plan.millis in 2000..4000)
        }
        assertTrue(s.eventsWanted(t0))
    }

    @Test fun thePolicyExpiresOnTheServersClock() {
        // The phone's clock is 2 minutes behind: the policy (server time) expires 2 minutes earlier on the phone's clock.
        val hb = heartbeat(serverTime = t0.plusSeconds(120), expires = t0.plusSeconds(420))
        val s = scheduleWith(hb, at = t0)
        assertEquals(120_000L, s.offsetMillis)
        assertTrue(s.policy(t0.plusSeconds(299)) != null)
        assertNull(s.policy(t0.plusSeconds(300)))
        assertEquals("expired: the usual schedule", UploadPlan.Legacy, s.uploadPlan(t0.plusSeconds(300), Random(1)))
        assertEquals(15 * 60L, s.syncIntervalSeconds(t0.plusSeconds(300)))
    }

    @Test fun adaptiveOffKeepsTheUsualSchedule() {
        val s = scheduleWith(heartbeat(adaptive = false, interval = 300))
        assertNull(s.policy(t0))
        assertEquals(UploadPlan.Legacy, s.uploadPlan(t0, Random(1)))
        assertEquals(15 * 60L, s.syncIntervalSeconds(t0))
        assertTrue("auto resolution is its own capability", s.autoResolve())
        s.forget()
        assertFalse(s.autoResolve())
    }

    @Test fun aConflictBoostIsBoundedAndEnds() {
        val s = scheduleWith(heartbeat(interval = 900, expires = t0.plusSeconds(3600)))
        s.boost(SyncHint(pullNow = true, intervalSeconds = 30, durationSeconds = 600), t0)
        assertEquals(30L, s.syncIntervalSeconds(t0.plusSeconds(1)))
        assertEquals(30L, s.syncIntervalSeconds(t0.plusSeconds(599)))
        assertEquals("then the preference again", 900L, s.syncIntervalSeconds(t0.plusSeconds(600)))
        // A hostile hint cannot make the phone spin or boost for ever.
        s.boost(SyncHint(pullNow = true, intervalSeconds = 0, durationSeconds = 10_000_000), t0)
        assertEquals(10L, s.syncIntervalSeconds(t0.plusSeconds(1)))
        assertEquals(900L, s.syncIntervalSeconds(t0.plusSeconds(3601)))
    }

    @Test fun aRefusedStreamWaitsForTheRefusalToPass() {
        val s = scheduleWith(heartbeat(state = "multi_device", min = 2000, max = 4000, channel = "events", events = true))
        s.eventsRefusedUntil = t0.plusSeconds(60)
        assertFalse(s.eventsWanted(t0.plusSeconds(59)))
        assertTrue(s.eventsWanted(t0.plusSeconds(60)))
        assertFalse("not available to this device", scheduleWith(heartbeat(channel = "events", events = false)).eventsWanted(t0))
    }

    @Test fun backoffGrowsWithJitterUpToTheCap() {
        val r = Random(42)
        for (attempt in 0..30) {
            val d = Backoff.delayMillis(attempt, r)
            val ceiling = minOf(Backoff.MAX_MILLIS, if (attempt >= 20) Backoff.MAX_MILLIS else Backoff.RETRY_HINT_MILLIS shl attempt)
            assertTrue("attempt $attempt: $d", d in ceiling / 2..ceiling)
        }
        assertTrue("first reconnect is about the 10 s hint", Backoff.delayMillis(0, Random(1)) in 5_000..10_000)
        val spread = (0 until 50).map { Backoff.delayMillis(3, Random(it)) }.toSet()
        assertTrue("devices do not reconnect in step", spread.size > 10)
    }

    @Test fun sseParserReadsEventsCommentsAndRetry() {
        val p = SseParser()
        val events = """
            retry: 10000
            : connected
            event: ready
            data: {}

            : keepalive

            event: changes
            data: {}

            data: hello

        """.trimIndent().lines().plus("").mapNotNull { p.line(it) }
        assertEquals(listOf(SyncEvent("ready", "{}"), SyncEvent("changes", "{}"), SyncEvent("message", "hello")), events)
        assertEquals(10_000L, p.retryMillis)
        assertEquals(2, p.comments)
        assertNull("CRLF lines are fine", SseParser().line("event: policy\r"))
    }

    @Test fun preferenceDefaultsAndUnknownValues() {
        assertEquals(SyncPreference(), SyncPreference.fromJson(null))
        assertEquals(SyncPreference(SyncPreference.Mode.REALTIME, 15),
            SyncPreference.fromJson(WireMapper.json.parseToJsonElement("""{"mode":"Realtime","intervalMinutes":7}""").jsonObject))
        assertEquals("""{"mode":"Adaptive","intervalMinutes":30}""", SyncPreference(intervalMinutes = 30).toJson().toString())
    }
}
