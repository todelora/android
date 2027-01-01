package com.alondra1.app.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alondra1.app.AppContainer
import com.alondra1.app.TestSupport
import com.alondra1.app.auth.ApiClient
import com.alondra1.app.auth.SessionStore
import com.alondra1.app.core.FixedTimeSource
import com.alondra1.app.data.notifications.RecordingReminderScheduler
import com.alondra1.app.data.sync.OutboxRecorder
import com.alondra1.app.data.sync.SyncEngine
import com.alondra1.app.data.sync.SyncState
import com.alondra1.app.data.sync.WireMapper
import com.alondra1.app.domain.SpaceRules
import com.alondra1.app.domain.TagRules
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
import java.util.Collections

/**
 * Todelora Spaces through the existing sync (backend ADR 0010): unknown kinds are ignored with the cursor moving on,
 * space_config and space_item go up after their tags and tasks, ALREADY_EXISTS adopts the cloud's copy, TAG_IN_USE
 * keeps the tag. A scripted server speaks the contract (contract/openapi.yaml).
 */
@RunWith(AndroidJUnit4::class)
class SpacesSyncTest {
    private val server = MockWebServer()
    private val pushes = Collections.synchronizedList(mutableListOf<JsonObject>())
    @Volatile private var bootstrapItems = "[]"
    @Volatile private var changes = "[]"
    /** Per mutation: a result to send instead of "applied" (null: applied). */
    @Volatile private var override: (JsonObject) -> String? = { null }
    private lateinit var session: SessionStore
    private lateinit var engine: SyncEngine
    private lateinit var c: AppContainer
    private val tenant = "01a209c9-4fe9-7666-a5f5-145014a54198"

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun respond(req: JsonObject): MockResponse {
        val results = req["mutations"]!!.jsonArray.map { m ->
            val o = m.jsonObject
            override(o) ?: run {
                val type = o["resource_type"]!!.jsonPrimitive.content
                val record = when (o["action"]!!.jsonPrimitive.content) {
                    "create" -> ""","record":{"id":"${o["resource_id"]!!.jsonPrimitive.content}","version":1,"schema_version":1,"updated_at":"2026-11-23T10:00:00Z","$type":${o["resource"]}}"""
                    "patch" -> ""","record":{"id":"${o["resource_id"]!!.jsonPrimitive.content}","version":${o["base_version"]!!.jsonPrimitive.content.toLong() + 1},"schema_version":1,"updated_at":"2026-11-23T10:00:00Z","$type":${o["changes"]}}"""
                    else -> ""
                }
                """{"mutation_id":"${o["mutation_id"]!!.jsonPrimitive.content}","status":"applied"$record}"""
            }
        }
        return json("""{"results":[${results.joinToString(",")}]}""")
    }

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/v1/task-files/limits") -> json("""{"max_file_bytes":1048576,"max_per_task":4,"quota_bytes":0,"space_used_bytes":0,"attachments":"available"}""")
                    path.startsWith("/v1/sync/bootstrap") -> json("""{"items":$bootstrapItems,"cursor":"c1"}""")
                    path.startsWith("/v1/sync/push") -> {
                        val body = WireMapper.json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        pushes += body
                        respond(body)
                    }
                    path.startsWith("/v1/sync/changes") -> json("""{"changes":$changes,"cursor":"c2","has_more":false}""").also { changes = "[]" }
                    else -> json("""{"error":{"code":"NOT_FOUND","message":"no"}}""", 404)
                }
            }
        }
        server.start()
        val time = FixedTimeSource(TestSupport.clockAt("2026-11-23T10:00:00"))
        val db = TestSupport.memoryDb()
        session = SessionStore.inMemory(TestSupport.context(), "session-${System.nanoTime()}")
        engine = SyncEngine(db, ApiClient(server.url("/").toString(), session), session, time, RecordingReminderScheduler(), null)
        c = AppContainer(db, time, RecordingReminderScheduler(), TestSupport.settings(), OutboxRecorder(session, { engine }, {}))
        session.saveTokens(buildJsonObject {
            put("access_token", "token"); put("refresh_token", "refresh")
            put("user", buildJsonObject { put("id", "u1"); put("email", "maya@example.com") })
        })
    }

    @After fun tearDown() = server.shutdown()

    private val defaultList = """{"resource_type":"list","action":"upsert","resource_id":"d","record":{"id":"d","version":1,"schema_version":1,"updated_at":"2026-11-20T00:00:00Z","list":{"id":"d","name":"Tasks","isDefault":true,"position":0,"createdUtc":"2026-11-01T00:00:00Z"}}}"""

    private fun tag(id: String, name: String) =
        """{"resource_type":"tag","action":"upsert","resource_id":"$id","record":{"id":"$id","version":1,"schema_version":1,"updated_at":"2026-11-20T00:00:00Z","tag":{"id":"$id","name":"$name","color":null,"createdUtc":"2026-11-01T00:00:00Z","modifiedUtc":"2026-11-01T00:00:00Z"}}}"""

    private fun spaceConfigEnvelope(template: String, tagId: String, version: Int = 1, onboarded: Boolean = false) =
        """{"id":"sp_$template","version":$version,"schema_version":1,"updated_at":"2026-11-20T00:00:00Z","space_config":{"id":"sp_$template","template":"$template","kind":"free","tagId":"$tagId","categories":[],"state":"active","pinned":true,"position":1,"showProgress":false${if (onboarded) ""","onboardingCompletedUtc":"2026-11-20T00:00:00Z"""" else ""},"createdUtc":"2026-11-01T00:00:00Z","modifiedUtc":"2026-11-01T00:00:00Z"}}"""

    private fun sent() = pushes.flatMap { it["mutations"]!!.jsonArray }.map { it.jsonObject }
    private fun JsonObject.type() = this["resource_type"]!!.jsonPrimitive.content

    @Test fun unknownResourceTypesAreIgnoredAndTheCursorMovesOn() = runBlocking<Unit> {
        bootstrapItems = """[$defaultList,{"resource_type":"future_kind","action":"upsert","resource_id":"x","record":{"id":"x","version":1,"future_kind":{"id":"x"}}}]"""
        changes = """[{"sequence":5,"resource_type":"future_kind","action":"upsert","resource_id":"y","record":{"id":"y","version":1,"future_kind":{}}},""" +
            """{"sequence":6,"resource_type":"future_kind","action":"delete","resource_id":"y","version":2},""" +
            """{"sequence":7,"resource_type":"space_config","action":"upsert","resource_id":"sp_home","record":${spaceConfigEnvelope("home", "t-home")}}]"""
        val status = engine.enable(tenant)
        assertEquals(SyncState.SYNCED, status.state)
        assertEquals("the cursor moved past the unknown kinds", "c2", session.cursor())
        assertEquals("t-home", c.db.spaces().config("sp_home")!!.tagId)
    }

    @Test fun enablingASpaceSendsItsTagAndConfigurationInOnePushAfterTheTask() = runBlocking<Unit> {
        bootstrapItems = "[$defaultList]"
        engine.enable(tenant)
        pushes.clear()
        val home = c.spaces.enable("home", "Home")
        val task = c.spaces.addTask(home.id, "Service the boiler")
        engine.syncNow()
        assertEquals("one push", 1, pushes.size)
        val types = sent().map { it.type() }
        assertEquals(listOf("task", "tag", "tag_link", "space_config"), types)
        val config = sent().single { it.type() == "space_config" }
        assertEquals("create", config["action"]!!.jsonPrimitive.content)
        assertEquals("sp_home", config["resource_id"]!!.jsonPrimitive.content)
        assertEquals(home.tagId, config["resource"]!!.jsonObject["tagId"]!!.jsonPrimitive.content)
        assertEquals(TagRules.linkId(home.tagId, "task", task.id), sent().single { it.type() == "tag_link" }["resource_id"]!!.jsonPrimitive.content)
        assertEquals(0, c.db.sync().outbox().size)
        assertEquals(1L, c.db.spaces().config("sp_home")!!.serverVersion)

        // Dismissing the poster and archiving are patches of the same record.
        pushes.clear()
        c.spaces.completeOnboarding(home.id)
        c.spaces.archive(home.id)
        engine.syncNow()
        val patch = sent().single()
        assertEquals("patch", patch["action"]!!.jsonPrimitive.content)
        val changes = patch["changes"]!!.jsonObject
        assertEquals("archived", changes["state"]!!.jsonPrimitive.content)
        assertEquals("false", changes["pinned"]!!.jsonPrimitive.content)
        assertNotNull(changes["onboardingCompletedUtc"])
    }

    @Test fun theSameSpaceEnabledOnAnotherDeviceIsAdoptedAndTheTaskLinksMove() = runBlocking<Unit> {
        bootstrapItems = "[$defaultList,${tag("cloud-household", "Household")}]"
        engine.enable(tenant)
        val home = c.spaces.enable("home", "Home")
        val task = c.spaces.addTask(home.id, "Clean windows")
        override = { m ->
            if (m.type() == "space_config" && m["action"]!!.jsonPrimitive.content == "create")
                """{"mutation_id":"${m["mutation_id"]!!.jsonPrimitive.content}","status":"conflict","code":"ALREADY_EXISTS","current":${spaceConfigEnvelope("home", "cloud-household", 2, onboarded = true)}}"""
            else null
        }
        engine.syncNow()
        val config = c.db.spaces().config("sp_home")!!
        assertEquals("the cloud's copy", "cloud-household", config.tagId)
        assertEquals(2L, config.serverVersion)
        assertNotNull("its poster was already seen on the other device", config.onboardingCompletedUtc)
        val links = c.tags.links()
        assertTrue(links.any { it.tagId == "cloud-household" && it.objectRef == task.id })
        assertTrue("the old link is unassigned", links.none { it.tagId == home.tagId })
        assertEquals("the task is in the Space once", listOf(task.id), SpaceRules.members(config, c.db.tasks().all(), links).map { it.id })
        assertTrue("the moved link reached the cloud", sent().any { it.type() == "tag_link" &&
            (it["resource"] as? JsonObject)?.get("tagId")?.jsonPrimitive?.content == "cloud-household" })
        assertEquals(0, c.db.sync().observeIssues().first().size)
        assertEquals(1, c.db.tasks().all().size)
    }

    @Test fun spaceRecordsFromTheCloudAreStoredAndDeletedWithTheirItems() = runBlocking<Unit> {
        bootstrapItems = "[$defaultList,${tag("t-goals", "Goals")}]"
        changes = """[{"sequence":3,"resource_type":"space_config","action":"upsert","resource_id":"sp_goals","record":${spaceConfigEnvelope("goals", "t-goals")}},""" +
            """{"sequence":4,"resource_type":"space_item","action":"upsert","resource_id":"g1","record":{"id":"g1","version":1,"schema_version":1,"updated_at":"2026-11-20T00:00:00Z",""" +
            """"space_item":{"id":"g1","spaceId":"sp_goals","itemType":"goal","title":"Run 10 km","taskIds":["gone"],"source":{"kind":"manual"},"createdUtc":"2026-11-01T00:00:00Z","modifiedUtc":"2026-11-01T00:00:00Z"}}}]"""
        engine.enable(tenant)
        assertEquals("Run 10 km", c.db.spaces().item("g1")!!.title)
        changes = """[{"sequence":9,"resource_type":"space_config","action":"delete","resource_id":"sp_goals","version":2}]"""
        engine.syncNow()
        assertNotNull(c.db.spaces().config("sp_goals")!!.deletedUtc)
        assertNotNull(c.db.spaces().item("g1")!!.deletedUtc)
        assertNull("its tag stays", c.db.tags().get("t-goals")!!.deletedUtc)
    }

    @Test fun aTagTheCloudKeepsForASpaceComesBack() = runBlocking<Unit> {
        bootstrapItems = "[$defaultList]"
        engine.enable(tenant)
        val tag = c.tags.create("Garden")
        val task = c.todo.addTask("Water herbs")
        c.tags.setTag(TagRules.TASK, listOf(task.id), tag.id, true)
        engine.syncNow()
        override = { m ->
            if (m.type() == "tag" && m["action"]!!.jsonPrimitive.content == "delete")
                """{"mutation_id":"${m["mutation_id"]!!.jsonPrimitive.content}","status":"rejected","code":"TAG_IN_USE","message":"in use"}"""
            else null
        }
        c.tags.delete(tag.id)
        engine.syncNow()
        assertNull(c.db.tags().get(tag.id)!!.deletedUtc)
        assertTrue("its links are back", c.tags.links().any { it.tagId == tag.id && it.objectRef == task.id })
        assertEquals(1, c.db.sync().observeIssues().first().size)
        assertFalse(c.db.sync().outbox().any())
    }

    /** A Space enabled before Cloud Sync, with a tag name the cloud already has: it ends up on the cloud's tag, quietly. */
    @Test fun aSpaceEnabledBeforeSyncMovesToTheCloudsTagOfTheSameName() = runBlocking<Unit> {
        val home = c.spaces.enable("home", "Home")
        val task = c.spaces.addTask(home.id, "Clean windows")
        bootstrapItems = "[$defaultList,${tag("cloud-home", "Home")}]"
        override = { m ->
            val id = m["mutation_id"]!!.jsonPrimitive.content
            val resource = m["resource"] as? JsonObject
            when {
                m.type() == "tag" && m["action"]!!.jsonPrimitive.content == "create" -> """{"mutation_id":"$id","status":"rejected","code":"TAG_NAME_TAKEN","message":"taken"}"""
                (m.type() == "tag_link" || m.type() == "space_config") && resource?.get("tagId")?.jsonPrimitive?.content == home.tagId ->
                    """{"mutation_id":"$id","status":"rejected","code":"INVALID_REFERENCE","message":"gone"}"""
                else -> null
            }
        }
        engine.enable(tenant)
        val config = c.db.spaces().config("sp_home")!!
        assertEquals("cloud-home", config.tagId)
        assertEquals(1L, config.serverVersion)
        assertEquals(listOf(task.id), SpaceRules.members(config, c.db.tasks().all(), c.tags.links()).map { it.id })
        assertEquals("no sync issue", 0, c.db.sync().observeIssues().first().size)
    }
}
