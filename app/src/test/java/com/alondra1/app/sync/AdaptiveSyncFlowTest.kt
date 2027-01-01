package com.alondra1.app.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alondra1.app.AppContainer
import com.alondra1.app.TestSupport
import com.alondra1.app.auth.ApiClient
import com.alondra1.app.auth.SessionStore
import com.alondra1.app.core.SystemTimeSource
import com.alondra1.app.data.notifications.RecordingReminderScheduler
import com.alondra1.app.data.sync.AdaptiveSync
import com.alondra1.app.data.sync.OutboxRecorder
import com.alondra1.app.data.sync.SyncEngine
import com.alondra1.app.data.sync.SyncPreference
import com.alondra1.app.data.sync.SyncPreferencesStore
import com.alondra1.app.data.sync.SyncState
import com.alondra1.app.data.sync.WireMapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Adaptive sync end to end against a scripted server speaking the BL-098 contract (heartbeat, event stream, push with
 * conflict_policy auto, sync.preferences), and against an older server that knows none of it.
 */
@RunWith(AndroidJUnit4::class)
class AdaptiveSyncFlowTest {
    private val server = MockWebServer()
    private val tenant = "01a209c9-4fe9-7666-a5f5-145014a54198"
    private val pushes = Collections.synchronizedList(mutableListOf<JsonObject>())
    private val heartbeats = Collections.synchronizedList(mutableListOf<JsonObject>())
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val settingsPuts = Collections.synchronizedList(mutableListOf<Pair<String?, JsonObject>>())
    @Volatile private var pushResponder: (JsonObject) -> MockResponse = { appliedAll(it) }
    @Volatile private var heartbeatResponder: (JsonObject) -> MockResponse = { json(heartbeatBody()) }
    private val streams = Collections.synchronizedList(mutableListOf<() -> MockResponse>())
    @Volatile private var settingsResponder: (RecordedRequest) -> MockResponse = { json("""{"namespace":"sync.preferences","version":0,"data":{}}""") }
    private val legacyRequests = AtomicInteger()
    private lateinit var session: SessionStore
    private lateinit var engine: SyncEngine
    private lateinit var adaptive: AdaptiveSync
    private lateinit var c: AppContainer
    private lateinit var api: ApiClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun heartbeatBody(state: String = "single_device", min: Int = 0, max: Int = 0, channel: String = "none", events: Boolean = false,
                              autoResolve: Boolean = true, adaptiveOn: Boolean = true, offsetSeconds: Long = 0, pending: Boolean = false): String {
        val now = Instant.now().plusSeconds(offsetSeconds)
        return """{"server_time":"$now","capabilities":{"adaptive":$adaptiveOn,"auto_resolve":$autoResolve,"events":$events},
            "preference":{"mode":"adaptive","interval_minutes":15},
            "policy":{"mode":"adaptive","state":"$state","sync_interval_seconds":900,"heartbeat_interval_seconds":300,"lease_seconds":720,
              "upload_debounce_min_ms":$min,"upload_debounce_max_ms":$max,"channel":"$channel","conflict_interval_seconds":30,
              "conflict_boost_seconds":600,"expires_at":"${now.plusSeconds(300)}"},"foreground_devices":1,"changes_pending":$pending}"""
    }

    private fun appliedAll(req: JsonObject): MockResponse {
        val results = req["mutations"]!!.jsonArray.map { m ->
            val o = m.jsonObject
            val type = o["resource_type"]!!.jsonPrimitive.content
            val record = when (o["action"]!!.jsonPrimitive.content) {
                "create" -> ""","record":{"id":"${o["resource_id"]!!.jsonPrimitive.content}","version":1,"schema_version":1,"updated_at":"2026-12-31T10:00:00Z","$type":${o["resource"]}}"""
                else -> ""
            }
            """{"mutation_id":"${o["mutation_id"]!!.jsonPrimitive.content}","status":"applied"$record}"""
        }
        return json("""{"results":[${results.joinToString(",")}]}""")
    }

    private fun taskJson(id: String, title: String, notes: String = "", important: Boolean = false) =
        """{"id":"$id","listId":"d","title":"$title","notes":"$notes","completed":false,"important":$important,"position":1,"createdUtc":"2026-11-01T00:00:00Z","modifiedUtc":"2026-11-01T00:00:00Z"}"""

    private fun taskRecord(id: String, version: Int, title: String, notes: String = "", important: Boolean = false) =
        """{"id":"$id","version":$version,"schema_version":1,"updated_at":"2026-12-31T10:00:00Z","task":${taskJson(id, title, notes, important)}}"""

    private val bootstrap = """[{"resource_type":"list","action":"upsert","resource_id":"d","record":{"id":"d","version":1,"schema_version":1,"updated_at":"2026-11-20T00:00:00Z","list":{"id":"d","name":"Tasks","isDefault":true,"position":0,"createdUtc":"2026-11-01T00:00:00Z"}}},
        {"resource_type":"task","action":"upsert","resource_id":"t1","record":${taskRecord("t1", 3, "Pack")}}]"""

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requests += request.method + " " + path
                return when {
                    path.startsWith("/v1/task-files/limits") -> json("""{"attachments":"available"}""")
                    path.startsWith("/v1/sync/bootstrap") -> json("""{"items":$bootstrap,"cursor":"c1"}""")
                    path.startsWith("/v1/sync/changes") -> json("""{"changes":[],"cursor":"c2","has_more":false}""")
                    path.startsWith("/v1/sync/push") -> WireMapper.json.parseToJsonElement(request.body.readUtf8()).jsonObject.let { pushes += it; pushResponder(it) }
                    path.startsWith("/v1/sync/heartbeat") -> WireMapper.json.parseToJsonElement(request.body.readUtf8()).jsonObject.let { heartbeats += it; heartbeatResponder(it) }
                    path.startsWith("/v1/sync/events") -> synchronized(streams) { if (streams.isEmpty()) null else streams.removeAt(0) }?.invoke()
                        ?: json("""{"error":{"code":"SYNC_EVENTS_UNAVAILABLE","message":"no"}}""", 404)
                    path.startsWith("/v1/config/user/sync.preferences") -> {
                        if (request.method == "PUT") settingsPuts += request.getHeader("If-Match") to WireMapper.json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        settingsResponder(request)
                    }
                    else -> json("""{"error":{"code":"NOT_FOUND","message":"no"}}""", 404)
                }
            }
        }
        server.start()
        val time = SystemTimeSource()
        val db = TestSupport.memoryDb()
        session = SessionStore.inMemory(TestSupport.context(), "session-${System.nanoTime()}")
        api = ApiClient(server.url("/").toString(), session)
        engine = SyncEngine(db, api, session, time, RecordingReminderScheduler(), null)
        adaptive = AdaptiveSync(api, session, engine, time, scope, legacyRequestSync = { legacyRequests.incrementAndGet() }, retryHintMillis = 100)
        c = AppContainer(db, time, RecordingReminderScheduler(), TestSupport.settings(), OutboxRecorder(session, { engine }, { adaptive.localChange() }))
        session.saveTokens(buildJsonObject {
            put("access_token", "token"); put("refresh_token", "refresh")
            put("user", buildJsonObject { put("id", "u1"); put("email", "maya@example.com") })
        })
        runBlocking { engine.enable(tenant) }
        pushes.clear(); requests.clear()
    }

    @After fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private fun waitUntil(what: String, millis: Long = 10_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + millis
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out: $what; requests: $requests")
            Thread.sleep(20)
        }
    }

    private fun sent() = pushes.toList().flatMap { it["mutations"]!!.jsonArray }.map { it.jsonObject }

    @Test fun autoResolvedTaskEditsCarryStableEditTimesAndApplyTheServerCopy() = runBlocking<Unit> {
        heartbeatResponder = { json(heartbeatBody(offsetSeconds = 60)) }
        assertNotNull(adaptive.heartbeat())
        assertTrue(engine.autoResolve)
        assertEquals("the heartbeat carries the cursor", "c2", heartbeats.toList().last()["cursor"]!!.jsonPrimitive.content)

        val before = Instant.now()
        c.todo.getTask("t1")!!.let { c.todo.updateTask(it.copy(title = "Pack bags")) }
        Thread.sleep(5)
        c.todo.setImportant("t1", true)

        // First attempt is lost (503); the retry must carry the same mutation id and the same edit times.
        var calls = 0
        pushResponder = { req ->
            calls++
            val m = req["mutations"]!!.jsonArray.first().jsonObject
            if (calls == 1) json("""{"error":{"code":"UNAVAILABLE","message":"busy"}}""", 503)
            else json("""{"results":[{"mutation_id":"${m["mutation_id"]!!.jsonPrimitive.content}","status":"applied","resolution":"merged",
                "superseded_fields":[],"record":${taskRecord("t1", 5, "Pack bags", notes = "From Windows", important = true)}}],
                "sync_hint":{"pull_now":true,"interval_seconds":30,"duration_seconds":600}}""")
        }
        assertEquals(SyncState.ERROR_RETRYABLE, engine.syncNow().state)
        assertEquals(SyncState.SYNCED, engine.syncNow().state)

        val (first, retry) = sent()
        assertEquals(first["mutation_id"], retry["mutation_id"])
        assertEquals(first["edited_at"], retry["edited_at"])
        assertEquals(first["field_edited_at"], retry["field_edited_at"])
        assertEquals("auto", retry["conflict_policy"]!!.jsonPrimitive.content)
        val changes = retry["changes"]!!.jsonObject
        assertTrue("only what changed here: ${changes.keys}", changes.keys.all { it in setOf("title", "important", "modifiedUtc") })
        val fields = retry["field_edited_at"]!!.jsonObject
        val titleAt = Instant.parse(fields["title"]!!.jsonPrimitive.content)
        val importantAt = Instant.parse(fields["important"]!!.jsonPrimitive.content)
        assertTrue("composed per field", titleAt.isBefore(importantAt))
        assertEquals(importantAt, Instant.parse(retry["edited_at"]!!.jsonPrimitive.content))
        assertTrue("corrected by the server offset (+60 s)", titleAt.isAfter(before.plusSeconds(50)))

        val task = c.db.tasks().get("t1")!!
        assertEquals("From Windows", task.notes)
        assertEquals(5L, task.serverVersion)
        assertEquals("no conflict copy", 1, c.db.tasks().all().size)
        assertEquals("no prompt", 0, c.db.sync().observeIssues().first().size)
        assertEquals(0, c.db.sync().outbox().size)
        assertTrue("pulled after the push", requests.toList().any { it.startsWith("GET /v1/sync/changes") })
        assertTrue("sync interval boosted for a while", adaptive.schedule.boosted(Instant.now()))
        assertEquals(30L, adaptive.schedule.syncIntervalSeconds(Instant.now()))
    }

    @Test fun aTaskDeletedElsewhereIsDeletedHereWithoutACopy() = runBlocking<Unit> {
        adaptive.heartbeat()
        c.todo.getTask("t1")!!.let { c.todo.updateTask(it.copy(title = "Edited offline")) }
        pushResponder = { req ->
            val m = req["mutations"]!!.jsonArray.first().jsonObject
            json("""{"results":[{"mutation_id":"${m["mutation_id"]!!.jsonPrimitive.content}","status":"applied","resolution":"deleted","current_deleted":true}]}""")
        }
        assertEquals(SyncState.SYNCED, engine.syncNow().state)
        assertNotNull(c.db.tasks().get("t1")!!.deletedUtc)
        assertTrue("no conflict copy", c.db.tasks().all().none { it.title.contains("conflict copy") })
        assertEquals(0, c.db.sync().observeIssues().first().size)
        assertEquals(0, c.db.sync().outbox().size)
    }

    @Test fun anOlderServerKeepsTodaysScheduleAndVersionConflicts() = runBlocking<Unit> {
        heartbeatResponder = { json("""{"error":{"code":"NOT_FOUND","message":"no"}}""", 404) }
        assertNull(adaptive.heartbeat())
        assertFalse(engine.autoResolve)
        assertNull("asked again only after a while", adaptive.heartbeat().also { assertEquals(1, heartbeats.size) })
        c.todo.getTask("t1")!!.let { c.todo.updateTask(it.copy(title = "Edited on the phone")) }
        assertEquals("no policy: the usual WorkManager debounce", 1, legacyRequests.get())
        pushResponder = { req ->
            val m = req["mutations"]!!.jsonArray.first().jsonObject
            pushResponder = { appliedAll(it) }
            json("""{"results":[{"mutation_id":"${m["mutation_id"]!!.jsonPrimitive.content}","status":"conflict","code":"VERSION_CONFLICT",
                "current":${taskRecord("t1", 4, "Edited on Windows")}}]}""")
        }
        engine.syncNow()
        val first = sent().first()
        assertNull(first["conflict_policy"])
        assertNull(first["edited_at"])
        assertTrue("the whole object, as before", "notes" in first["changes"]!!.jsonObject)
        assertEquals("Edited on Windows", c.db.tasks().get("t1")!!.title)
        assertTrue(c.db.tasks().all().any { it.title == "Edited on the phone (conflict copy)" })
    }

    @Test fun uploadsFollowThePolicy() = runBlocking<Unit> {
        heartbeatResponder = { json(heartbeatBody(state = "multi_device", min = 100, max = 200)) }
        adaptive.onForeground()
        waitUntil("first heartbeat and sync") { heartbeats.isNotEmpty() && requests.toList().any { it.startsWith("GET /v1/sync/changes") } }
        c.todo.getTask("t1")!!.let { c.todo.updateTask(it.copy(title = "Debounced")) }
        waitUntil("debounced upload") { pushes.isNotEmpty() }
        assertEquals("handled in the app, not by WorkManager", 0, legacyRequests.get())

        // One foreground device: batched until the interval.
        heartbeatResponder = { json(heartbeatBody()) }
        Thread.sleep(AdaptiveSync.HEARTBEAT_SPACING.toMillis()) // the client spaces heartbeats
        adaptive.requestHeartbeat()
        waitUntil("second heartbeat") { heartbeats.size >= 2 }
        Thread.sleep(200)
        pushes.clear()
        c.todo.setImportant("t1", true)
        Thread.sleep(500)
        assertTrue("batched", pushes.isEmpty())
        assertEquals(0, legacyRequests.get())

        adaptive.onBackground()
        waitUntil("background heartbeat") { heartbeats.toList().any { it["state"]?.jsonPrimitive?.content == "background" } }
        waitUntil("the queued change is handed to WorkManager") { legacyRequests.get() == 1 }
    }

    private fun stream(vararg events: String) = {
        MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
            .setBody(": hello\n\n" + events.joinToString("") { "event: $it\ndata: {}\n\n" })
    }

    @Test fun theEventStreamPullsAndBacksOffAndStopsAtTheLimit() = runBlocking<Unit> {
        heartbeatResponder = { json(heartbeatBody(state = "multi_device", min = 2000, max = 4000, channel = "events", events = true)) }
        streams += stream("ready", "changes")
        streams += stream("ready", "policy")
        streams += { json("""{"error":{"code":"SYNC_EVENTS_LIMIT","message":"too many"}}""", 429).setHeader("Retry-After", "60") }
        adaptive.onForeground()
        waitUntil("three connections") { requests.toList().count { it.startsWith("GET /v1/sync/events") } == 3 }
        waitUntil("refused: heartbeat only") { adaptive.schedule.eventsRefusedUntil != null }
        waitUntil("policy event asks for a heartbeat", 15_000) { heartbeats.size >= 2 }
        assertTrue("pulled after connecting", requests.toList().count { it.startsWith("GET /v1/sync/changes") } >= 2)
        Thread.sleep(500)
        assertEquals("no reconnect loop after the limit", 3, requests.toList().count { it.startsWith("GET /v1/sync/events") })
        adaptive.onBackground()
    }

    @Test fun revokedAccessStopsSyncLikeTenantNotFound() = runBlocking<Unit> {
        heartbeatResponder = { json(heartbeatBody(state = "multi_device", min = 2000, max = 4000, channel = "events", events = true)) }
        streams += stream("ready", "revoked")
        adaptive.onForeground()
        waitUntil("revoked") { engine.status.value.state == SyncState.ERROR_PERMANENT }
        assertFalse(session.state.value.syncEnabled)
        Thread.sleep(300)
        assertEquals("a sync asked for before the revocation does not hide it", SyncState.ERROR_PERMANENT, engine.status.value.state)
        assertEquals(1, requests.toList().count { it.startsWith("GET /v1/sync/events") })
        adaptive.onBackground()
    }

    @Test fun thePreferenceIsSavedWithIfMatchAndSurvivesAConcurrentSave() = runBlocking<Unit> {
        val store = SyncPreferencesStore(api, session)
        val loaded = store.load()!!
        assertEquals(SyncPreference(), loaded.preference)
        var puts = 0
        settingsResponder = { req ->
            if (req.method != "PUT") json("""{"namespace":"sync.preferences","version":2,"data":{"mode":"Adaptive","intervalMinutes":60}}""")
            else if (++puts == 1) json("""{"error":{"code":"VERSION_CONFLICT","message":"changed","current":{"namespace":"sync.preferences","version":2,"data":{"intervalMinutes":60}}}}""", 409)
            else json("""{"namespace":"sync.preferences","version":3,"data":{"mode":"Realtime","intervalMinutes":15}}""")
        }
        val saved = store.save(SyncPreference(SyncPreference.Mode.REALTIME, 15), loaded.version)
        assertEquals(listOf("\"0\"", "\"2\""), settingsPuts.toList().map { it.first })
        assertEquals("""{"mode":"Realtime","intervalMinutes":15}""", settingsPuts.toList().last().second["data"].toString())
        assertEquals(3L, saved.version)
        assertEquals(SyncPreference.Mode.REALTIME, saved.preference.mode)

        settingsResponder = { json("""{"error":{"code":"VALIDATION_FAILED","message":"unknown namespace"}}""", 422) }
        assertNull("an older server: the setting is hidden", store.load())
    }
}
