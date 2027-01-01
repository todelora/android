package com.alondra1.app.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alondra1.app.AppContainer
import com.alondra1.app.TestSupport
import com.alondra1.app.auth.AccountRepository
import com.alondra1.app.auth.ApiClient
import com.alondra1.app.auth.SessionStore
import com.alondra1.app.core.FixedTimeSource
import com.alondra1.app.data.notifications.RecordingReminderScheduler
import com.alondra1.app.data.sync.AutoSync
import com.alondra1.app.data.sync.OTHER_ACCOUNT
import com.alondra1.app.data.sync.OutboxRecorder
import com.alondra1.app.data.sync.SyncEngine
import com.alondra1.app.data.sync.SyncState
import com.alondra1.app.data.sync.WireMapper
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
import java.util.Collections

/**
 * Cloud Sync on by default after an email sign-in (owner decision 2027-01-01, strategy D-047; replaces the opt-in of
 * AL1-SPEC-0011 §9.3 MIG-03): the personal space is found or created, tasks made without an account are merged into it
 * without a question and exactly once, the first sync claims Private Spaces, a plan without Cloud Sync keeps everything
 * local until it changes, and another account never receives this phone's data (MIG-09). Scripted server.
 */
@RunWith(AndroidJUnit4::class)
class AutoSyncTest {
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val pushes = Collections.synchronizedList(mutableListOf<JsonObject>())
    private val tenant = "01a209c9-4fe9-7666-a5f5-145014a54198"
    /** The account's spaces (GET /v1/tenants); POST /v1/tenants creates the personal one. */
    @Volatile private var tenants = "[]"
    @Volatile private var createdType: String? = null
    @Volatile private var planSync = true
    @Volatile private var pushStatus = 200
    private var now = 1_000_000L
    private val configured = Collections.synchronizedList(mutableListOf<Boolean>())
    private lateinit var session: SessionStore
    private lateinit var engine: SyncEngine
    private lateinit var auto: AutoSync
    private lateinit var c: AppContainer

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun applied(req: JsonObject) = json("""{"results":[${req["mutations"]!!.jsonArray.joinToString(",") { m ->
        val o = m.jsonObject
        val type = o["resource_type"]!!.jsonPrimitive.content
        val record = if (o["action"]!!.jsonPrimitive.content == "create")
            ""","record":{"id":"${o["resource_id"]!!.jsonPrimitive.content}","version":1,"schema_version":1,"updated_at":"2027-01-01T10:00:00Z","$type":${o["resource"]}}""" else ""
        """{"mutation_id":"${o["mutation_id"]!!.jsonPrimitive.content}","status":"applied"$record}"""
    }}]}""")

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requests += request.method + " " + path
                return when {
                    path == "/v1/tenants" && request.method == "GET" -> json("""{"tenants":$tenants}""")
                    path == "/v1/tenants" && request.method == "POST" -> {
                        createdType = WireMapper.json.parseToJsonElement(request.body.readUtf8()).jsonObject["type"]?.jsonPrimitive?.content
                        tenants = """[{"id":"$tenant","type":"personal","name":"Personal","role":"owner"}]"""
                        json("""{"id":"$tenant","type":"personal","name":"Personal"}""", 201)
                    }
                    path.startsWith("/v1/me/entitlements") -> json(if (planSync)
                        """{"plan":"free","plan_name":"Free","entitlement_state":"inactive","features":{"sync":true,"sync_write":true}}"""
                        else """{"plan":"free","plan_name":"Free","entitlement_state":"inactive","features":{"sync":false,"sync_write":false}}""")
                    path.startsWith("/v1/task-files/limits") -> json("""{"max_file_bytes":1048576,"max_per_task":4,"quota_bytes":0,"space_used_bytes":0,"attachments":"available"}""")
                    path.startsWith("/v1/sync/bootstrap") -> json("""{"items":[],"cursor":"c1"}""")
                    path.startsWith("/v1/sync/push") -> {
                        val body = WireMapper.json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        if (pushStatus != 200) return json("""{"error":{"code":"ENTITLEMENT_REQUIRED","message":"plan","entitlement_state":"inactive"}}""", pushStatus)
                        pushes += body
                        applied(body)
                    }
                    path.startsWith("/v1/sync/changes") -> json("""{"changes":[],"cursor":"c2","has_more":false}""")
                    path == "/v1/private-spaces/claim" -> json("""{"private_spaces":[],"conflicts":0}""")
                    else -> json("""{"error":{"code":"NOT_FOUND","message":"no"}}""", 404)
                }
            }
        }
        server.start()
        val time = FixedTimeSource(TestSupport.clockAt("2027-01-01T10:00:00"))
        val db = TestSupport.memoryDb()
        session = SessionStore.inMemory(TestSupport.context(), "session-${System.nanoTime()}")
        val api = ApiClient(server.url("/").toString(), session)
        engine = SyncEngine(db, api, session, time, RecordingReminderScheduler(), null)
        c = AppContainer(db, time, RecordingReminderScheduler(), TestSupport.settings(), OutboxRecorder(session, { engine }, {}))
        auto = AutoSync(AccountRepository(api, session), session, engine, { configured += it }, clock = { now })
    }

    @After fun tearDown() {
        server.shutdown()
        com.alondra1.app.data.repository.TaskFiles.access.value = com.alondra1.app.domain.AttachmentAccess.LOCAL
    }

    private fun signIn(user: String = "u1", email: String = "maya@example.com") = session.saveTokens(buildJsonObject {
        put("access_token", "token-$user"); put("refresh_token", "refresh-$user")
        put("user", buildJsonObject { put("id", user); put("email", email) })
    }, fresh = true)

    private fun created() = pushes.flatMap { it["mutations"]!!.jsonArray }.map { it.jsonObject }
        .filter { it["action"]!!.jsonPrimitive.content == "create" }.map { it["resource_id"]!!.jsonPrimitive.content }

    /** MIG-03 (new rule), MIG-01, MIG-04: guest tasks go to the account at sign-in, once, with a notice. */
    @Test fun signingInTurnsSyncOnAndMergesGuestTasksWithoutAQuestion() = runBlocking<Unit> {
        val ids = (0 until 3).map { c.todo.addTask("Guest task $it").id }
        assertEquals("a guest sends nothing", AutoSync.Outcome.NOT_SIGNED_IN, auto.ensure(force = true))
        assertEquals(0, server.requestCount)

        signIn()
        assertEquals(AutoSync.Outcome.STARTED, auto.ensure(force = true))

        assertEquals("the personal space is created, explicitly personal", "personal", createdType)
        assertTrue(session.state.value.syncEnabled)
        assertEquals(tenant, session.state.value.tenantId)
        assertEquals(SyncState.SYNCED, engine.status.value.state)
        ids.forEach { id -> assertEquals(1, created().count { it == id }) }
        ids.forEach { assertEquals(1L, c.db.tasks().get(it)!!.serverVersion) }
        assertEquals(0, c.db.sync().outbox().size)
        assertTrue("the first sync claims Private Spaces", requests.any { it == "POST /v1/private-spaces/claim" })
        assertEquals(listOf(true), configured)
        assertEquals("Cloud Sync is on. 3 tasks from this phone were synced to your account.", auto.notice.value)
        auto.noticeShown()
        assertNull(auto.notice.value)

        val before = created().size
        assertEquals(AutoSync.Outcome.ALREADY_ON, auto.ensure(force = true))
        engine.syncNow()
        assertEquals("no duplicates", before, created().size)
    }

    @Test fun anExistingPersonalSpaceIsUsedAndNotCreatedAgain() = runBlocking<Unit> {
        tenants = """[{"id":"$tenant","type":"personal","name":"Personal","role":"owner"}]"""
        signIn()
        assertEquals(AutoSync.Outcome.STARTED, auto.ensure(force = true))
        assertNull(createdType)
        assertEquals("Cloud Sync is on.", auto.notice.value)
    }

    /** Older servers: a plan without Cloud Sync keeps everything local, says so, and starts when the plan changes. */
    @Test fun aPlanWithoutSyncStaysLocalAndStartsWhenThePlanChanges() = runBlocking<Unit> {
        val task = c.todo.addTask("Guest task")
        planSync = false
        signIn()
        assertEquals(AutoSync.Outcome.PLAN_REQUIRED, auto.ensure(force = true))
        assertEquals(SyncState.PLAN_REQUIRED, engine.status.value.state)
        assertFalse(session.state.value.syncEnabled)
        assertTrue("nothing uploaded", requests.none { it.contains("/v1/sync/") })
        assertEquals(0, c.db.sync().outbox().size)

        planSync = true
        assertEquals("asked again only after a while", AutoSync.Outcome.NOT_YET, auto.ensure())
        now += AutoSync.RECHECK_MILLIS
        assertEquals(AutoSync.Outcome.STARTED, auto.ensure())
        assertEquals(1, created().count { it == task.id })
    }

    /** A server that refuses the first push for the plan keeps the merge queued and the data here. */
    @Test fun aRefusedFirstPushKeepsEverythingQueued() = runBlocking<Unit> {
        val task = c.todo.addTask("Guest task")
        pushStatus = 403
        signIn()
        auto.ensure(force = true)
        assertEquals(SyncState.PLAN_REQUIRED, engine.status.value.state)
        assertNotNull(c.db.tasks().get(task.id))
        assertTrue(c.db.sync().outbox().any { it.entityId == task.id })
        assertNull("no success notice", auto.notice.value)
        pushStatus = 200
        assertEquals(SyncState.SYNCED, engine.syncNow().state)
        assertEquals(1, created().count { it == task.id })
    }

    /** MIG-09: this phone's data, synced with one account, never goes to another account that signs in. */
    @Test fun anotherAccountDoesNotReceiveThisPhonesData() = runBlocking<Unit> {
        c.todo.addTask("Maya's task")
        signIn()
        assertEquals(AutoSync.Outcome.STARTED, auto.ensure(force = true))
        session.signedOut()
        assertFalse(session.state.value.syncEnabled)

        c.todo.addTask("Made while signed out")
        signIn("u2", "sam@example.com")
        val asked = server.requestCount
        assertEquals(AutoSync.Outcome.OTHER_ACCOUNT, auto.ensure(force = true))
        assertEquals(OTHER_ACCOUNT, engine.status.value.message)
        assertEquals("nothing asked of the second account's cloud", asked, server.requestCount)
        assertFalse(session.state.value.syncEnabled)
    }

    /** Turned off on purpose stays off until turned on again or a new sign-in; signing out keeps local data. */
    @Test fun turningSyncOffIsKeptAndANewSignInTurnsItOnAgain() = runBlocking<Unit> {
        signIn()
        auto.ensure(force = true)
        engine.pause()
        assertTrue(session.state.value.syncOff)
        assertEquals(AutoSync.Outcome.TURNED_OFF, auto.ensure(force = true))
        assertEquals(AutoSync.Outcome.STARTED, auto.turnOn())
        assertTrue(session.state.value.syncEnabled)

        engine.pause()
        val task = c.todo.addTask("Kept")
        session.signedOut()
        assertEquals(AutoSync.Outcome.NOT_SIGNED_IN, auto.ensure(force = true))
        assertNotNull(c.db.tasks().get(task.id))
        signIn()
        assertFalse("a new sign-in is on by default", session.state.value.syncOff)
        assertEquals(AutoSync.Outcome.STARTED, auto.ensure(force = true))
        assertEquals(1, created().count { it == task.id })
    }
}
