package com.alondra1.app.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alondra1.app.AppContainer
import com.alondra1.app.TestSupport
import com.alondra1.app.auth.ApiClient
import com.alondra1.app.auth.Entitlements
import com.alondra1.app.auth.SessionStore
import com.alondra1.app.core.FixedTimeSource
import com.alondra1.app.data.notifications.RecordingReminderScheduler
import com.alondra1.app.data.sync.OutboxRecorder
import com.alondra1.app.data.sync.SyncEngine
import com.alondra1.app.data.sync.SyncState
import com.alondra1.app.data.sync.WireMapper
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections

/**
 * Free plan limits (backend PLAN-LIM-01, D-034, D-048): changes the cloud refuses with LIMIT_REACHED or
 * STORAGE_QUOTA_EXCEEDED stay on this device, are shown once under Sync issues with the server's message, and are not
 * sent again at every sync; they go up again when the entitlements show room or another plan.
 */
@RunWith(AndroidJUnit4::class)
class FreeLimitsSyncTest {
    private val server = MockWebServer()
    private val pushes = Collections.synchronizedList(mutableListOf<JsonObject>())
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    /** resource ids the scripted server refuses, with the code and message of the rejected result. */
    @Volatile private var refuse: Map<String, Pair<String, String>> = emptyMap()
    @Volatile private var pictureStatus = 201
    @Volatile private var limits = """{"hosted_tasks":10000,"cloud_bytes":50000000,"archive_bytes":null,"archive_messages":null,"members":null}"""
    @Volatile private var usedTasks = 10_000L
    @Volatile private var usedBytes = 1_234_567L
    private lateinit var session: SessionStore
    private lateinit var engine: SyncEngine
    private lateinit var c: AppContainer
    private val tenant = "01a209c9-4fe9-7666-a5f5-145014a54198"
    private val tasksMessage = "The Free plan keeps up to 10,000 tasks in the cloud. Tasks already there are not affected; delete some to add new ones."
    private val bytesMessage = "The Free plan includes 50 MB of cloud storage, and it is full. Nothing stored is affected; delete tasks, notes or pictures to make room."

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun answer(req: JsonObject): MockResponse {
        val results = req["mutations"]!!.jsonArray.map { m ->
            val o = m.jsonObject
            val id = o["resource_id"]!!.jsonPrimitive.content
            val type = o["resource_type"]!!.jsonPrimitive.content
            refuse[id]?.let { (code, message) ->
                return@map """{"mutation_id":"${o["mutation_id"]!!.jsonPrimitive.content}","status":"rejected","code":"$code","message":"$message"}"""
            }
            val record = if (o["action"]!!.jsonPrimitive.content == "create")
                ""","record":{"id":"$id","version":1,"schema_version":1,"updated_at":"2026-11-23T10:00:00Z","$type":${o["resource"]}}""" else ""
            """{"mutation_id":"${o["mutation_id"]!!.jsonPrimitive.content}","status":"applied"$record}"""
        }
        return json("""{"results":[${results.joinToString(",")}]}""")
    }

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requests += request.method + " " + path
                return when {
                    path.startsWith("/v1/me/entitlements") -> json("""{"plan":"free","plan_name":"Free","entitlement_state":"inactive",
                        "features":{"sync":true,"sync_write":true},"limits":$limits,
                        "usage":{"hosted_tasks":$usedTasks,"cloud_bytes":$usedBytes,"record_bytes":$usedBytes}}""")
                    path.startsWith("/v1/note-assets/") && request.method == "PUT" ->
                        if (pictureStatus == 201) json("""{"id":"x","mime_type":"image/png","bytes":1,"created_at":"2026-11-23T10:00:00Z"}""", 201)
                        else json("""{"error":{"code":"STORAGE_QUOTA_EXCEEDED","message":"$bytesMessage","limit":"hosted_bytes","limit_value":50000000,"plan":"free"}}""", pictureStatus)
                    path.startsWith("/v1/task-files/limits") -> json("""{"max_file_bytes":1048576,"max_per_task":4,"attachments":"available"}""")
                    path.startsWith("/v1/sync/bootstrap") -> json("""{"items":[],"cursor":"c1"}""")
                    path.startsWith("/v1/sync/push") -> {
                        val body = WireMapper.json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        pushes += body
                        answer(body)
                    }
                    path.startsWith("/v1/sync/changes") -> json("""{"changes":[],"cursor":"c2","has_more":false}""")
                    else -> json("""{"error":{"code":"NOT_FOUND","message":"no"}}""", 404)
                }
            }
        }
        server.start()
        val time = FixedTimeSource(TestSupport.clockAt("2026-11-23T10:00:00"))
        val db = TestSupport.memoryDb()
        session = SessionStore.inMemory(TestSupport.context(), "session-${System.nanoTime()}")
        val api = ApiClient(server.url("/").toString(), session)
        val recorder = OutboxRecorder(session, { engine }, {})
        c = AppContainer(db, time, RecordingReminderScheduler(), TestSupport.settings(), recorder)
        engine = SyncEngine(db, api, session, time, RecordingReminderScheduler(), null, assets = c.noteAssets)
        session.saveTokens(buildJsonObject {
            put("access_token", "token"); put("refresh_token", "refresh")
            put("user", buildJsonObject { put("id", "u1"); put("email", "maya@example.com") })
        })
    }

    @After fun tearDown() = server.shutdown()

    private fun sentIds() = pushes.flatMap { it["mutations"]!!.jsonArray }.map { it.jsonObject["resource_id"]!!.jsonPrimitive.content }

    @Test fun aTaskOverTheTaskLimitStaysHereAndIsSentAgainOnlyWhenThereIsRoom() = runBlocking<Unit> {
        val kept = c.todo.addTask("Over the limit")
        refuse = mapOf(kept.id to ("LIMIT_REACHED" to tasksMessage))
        val first = engine.enable(tenant)
        assertEquals(SyncState.SYNCED, first.state)
        assertTrue(first.message!!.contains("room in the cloud"))
        assertEquals("Over the limit", c.todo.getTask(kept.id)!!.title) // nothing deleted here
        val issue = c.db.sync().observeIssues().first().single()
        assertEquals("Over the limit", issue.title)
        assertTrue(issue.message, issue.message.startsWith("Not synced: $tasksMessage"))
        assertTrue(issue.message.contains("frees room"))
        assertEquals(1, c.db.sync().held().size)
        assertEquals(0, c.db.sync().outbox().size)

        // At the limit still: not sent again, and no second issue.
        val sentBefore = sentIds().count { it == kept.id }
        engine.syncNow(); engine.syncNow()
        assertEquals(sentBefore, sentIds().count { it == kept.id })
        assertEquals(1, c.db.sync().observeIssues().first().size)

        // A task was deleted elsewhere: there is room, so it goes up once, is applied and no longer held.
        usedTasks = 9_999
        refuse = emptyMap()
        engine.syncNow()
        assertEquals(sentBefore + 1, sentIds().count { it == kept.id })
        assertTrue(c.db.sync().held().isEmpty())
        assertEquals(1L, c.todo.getTask(kept.id)!!.serverVersion)
    }

    @Test fun anotherPlanWithoutLimitsReleasesHeldChanges() = runBlocking<Unit> {
        val kept = c.todo.addTask("Later")
        refuse = mapOf(kept.id to ("LIMIT_REACHED" to tasksMessage))
        engine.enable(tenant)
        assertEquals(1, c.db.sync().held().size)
        limits = """{"hosted_tasks":null,"cloud_bytes":null,"archive_bytes":null,"archive_messages":null,"members":null}"""
        refuse = emptyMap()
        engine.syncNow()
        assertTrue(c.db.sync().held().isEmpty())
        assertEquals(1L, c.todo.getTask(kept.id)!!.serverVersion)
    }

    @Test fun aPictureWithoutRoomKeepsItsNoteHereWithoutARetryLoop() = runBlocking<Unit> {
        val png = android.util.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC", android.util.Base64.DEFAULT)
        val asset = c.noteAssets.add(png)
        c.notes.saveContent("n1", "Trip", """{"schemaVersion":1,"type":"doc","content":[{"type":"paragraph","content":[{"type":"text","text":"x"}]}]}""", "x", listOf(asset.sha256))
        pictureStatus = 507
        val status = engine.enable(tenant)
        assertEquals("507 is not the cloud being busy: the run completes", SyncState.SYNCED, status.state)
        assertFalse("the note is not sent without its picture", "n1" in sentIds())
        val issue = c.db.sync().observeIssues().first().single()
        assertTrue(issue.message, issue.message.startsWith("A picture in this note was not uploaded: $bytesMessage"))
        assertEquals("Trip", c.notes.getNote("n1")!!.title)

        val uploads = requests.count { it.startsWith("PUT /v1/note-assets/") }
        engine.syncNow(); engine.syncNow()
        assertEquals("no retry while the storage is still full", uploads, requests.count { it.startsWith("PUT /v1/note-assets/") })

        usedBytes -= 100_000
        pictureStatus = 201
        engine.syncNow()
        assertTrue("n1" in sentIds())
        assertTrue(c.db.sync().held().isEmpty())
    }

    @Test fun aTechnicalCapIsNotCalledAPlanLimit() = runBlocking<Unit> {
        limits = """{"hosted_tasks":null,"cloud_bytes":null,"archive_bytes":null,"archive_messages":null,"members":null}"""
        val list = c.todo.createList("Five hundred and one")
        refuse = mapOf(list.id to ("LIMIT_REACHED" to "You can have at most 500 lists."))
        engine.enable(tenant)
        val issue = c.db.sync().observeIssues().first().single()
        assertEquals("Not synced: You can have at most 500 lists. It is still on this device.", issue.message)
        // Held like a plan limit: sent again only when usage goes down, not at every sync.
        val sent = sentIds().count { it == list.id }
        engine.syncNow()
        assertEquals(sent, sentIds().count { it == list.id })
    }

    @Test fun entitlementsCarryTheFreeLimitsAndUsage() {
        val free = Entitlements.from(WireMapper.json.parseToJsonElement("""{"plan":"free","limits":{"hosted_tasks":10000,"cloud_bytes":50000000,"members":null},
            "usage":{"hosted_tasks":12,"cloud_bytes":3456,"record_bytes":3000}}""").jsonObject)
        assertEquals(10_000L, free.limitTasks); assertEquals(50_000_000L, free.limitBytes)
        assertEquals(12L, free.usedTasks); assertEquals(3456L, free.usedBytes)
        assertTrue(free.hasHostedLimits)
        val paid = Entitlements.from(WireMapper.json.parseToJsonElement("""{"plan":"personal","limits":{"hosted_tasks":null,"cloud_bytes":null},"usage":{"hosted_tasks":12}}""").jsonObject)
        assertNull(paid.limitTasks); assertNull(paid.limitBytes)
        assertFalse(paid.hasHostedLimits)
        assertFalse(Entitlements.from(JsonObject(emptyMap())).hasHostedLimits) // an older server
    }
}
