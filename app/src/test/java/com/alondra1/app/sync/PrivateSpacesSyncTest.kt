package com.alondra1.app.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alondra1.app.AppContainer
import com.alondra1.app.TestSupport
import com.alondra1.app.auth.ApiClient
import com.alondra1.app.auth.SessionStore
import com.alondra1.app.core.FixedTimeSource
import com.alondra1.app.data.notifications.RecordingReminderScheduler
import com.alondra1.app.data.sync.OutboxRecorder
import com.alondra1.app.data.sync.PRIVATE_SPACE_ISSUE
import com.alondra1.app.data.sync.SyncEngine
import com.alondra1.app.data.sync.SyncState
import com.alondra1.app.data.sync.WireMapper
import com.alondra1.app.domain.SpaceTemplates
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
 * Private Spaces through sync (BL-094, backend ADR 0011, runbook private-spaces §2): the claim after bootstrap of the
 * space, its quiet refusals, the provisioned `space_config` of kind private arriving through the change feed, patches
 * that keep template, kind and tag, and never a create. A scripted server speaks the contract (contract/openapi.yaml).
 */
@RunWith(AndroidJUnit4::class)
class PrivateSpacesSyncTest {
    private val server = MockWebServer()
    private val pushes = Collections.synchronizedList(mutableListOf<JsonObject>())
    private val claims = Collections.synchronizedList(mutableListOf<RecordedRequest>())
    private val order = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var bootstrapItems = "[]"
    @Volatile private var changes = "[]"
    /** The next answers of the claim: status code and body. */
    @Volatile private var claimAnswer: Pair<Int, String> = 200 to """{"private_spaces":[],"conflicts":0}"""
    /** Changes the feed gives once the claim provisioned the Space. */
    @Volatile private var afterClaim: String? = null
    @Volatile private var override: (JsonObject) -> String? = { null }
    private lateinit var session: SessionStore
    private lateinit var engine: SyncEngine
    private lateinit var c: AppContainer
    private val tenant = "01a209c9-4fe9-7666-a5f5-145014a54198"
    private val spaceId = "spp_0123456789abcdef0123456789abcdef"

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun respond(req: JsonObject): MockResponse {
        val results = req["mutations"]!!.jsonArray.map { m ->
            val o = m.jsonObject
            override(o) ?: run {
                val type = o["resource_type"]!!.jsonPrimitive.content
                val record = when (o["action"]!!.jsonPrimitive.content) {
                    "create" -> ""","record":{"id":"${o["resource_id"]!!.jsonPrimitive.content}","version":1,"schema_version":1,"updated_at":"2026-12-31T10:00:00Z","$type":${o["resource"]}}"""
                    "patch" -> ""","record":{"id":"${o["resource_id"]!!.jsonPrimitive.content}","version":${o["base_version"]!!.jsonPrimitive.content.toLong() + 1},"schema_version":1,"updated_at":"2026-12-31T10:00:00Z","$type":${o["changes"]}}"""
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
                    path.startsWith("/v1/sync/bootstrap") -> { order += "bootstrap"; json("""{"items":$bootstrapItems,"cursor":"c1"}""") }
                    path.startsWith("/v1/sync/push") -> {
                        val body = WireMapper.json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        pushes += body
                        respond(body)
                    }
                    path.startsWith("/v1/sync/changes") -> { order += "changes"; json("""{"changes":$changes,"cursor":"c2","has_more":false}""").also { changes = "[]" } }
                    path == "/v1/private-spaces/claim" && request.method == "POST" -> {
                        order += "claim"
                        claims += request
                        afterClaim?.let { changes = it; afterClaim = null }
                        json(claimAnswer.second, claimAnswer.first)
                    }
                    else -> json("""{"error":{"code":"NOT_FOUND","message":"no"}}""", 404)
                }
            }
        }
        server.start()
        val time = FixedTimeSource(TestSupport.clockAt("2026-12-31T10:00:00"))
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

    private val defaultList = """{"resource_type":"list","action":"upsert","resource_id":"d","record":{"id":"d","version":1,"schema_version":1,"updated_at":"2026-12-20T00:00:00Z","list":{"id":"d","name":"Tasks","isDefault":true,"position":0,"createdUtc":"2026-12-01T00:00:00Z"}}}"""

    private fun tag(id: String, name: String, seq: Int) =
        """{"sequence":$seq,"resource_type":"tag","action":"upsert","resource_id":"$id","record":{"id":"$id","version":1,"schema_version":1,"updated_at":"2026-12-31T10:00:00Z","tag":{"id":"$id","name":"$name","color":null,"createdUtc":"2026-12-31T10:00:00Z","modifiedUtc":"2026-12-31T10:00:00Z"}}}"""

    private fun privateConfig(id: String = spaceId, version: Int = 1, kind: String = "private") =
        """{"id":"$id","version":$version,"schema_version":1,"updated_at":"2026-12-31T10:00:00Z","space_config":{"id":"$id","template":"todelora","kind":"$kind","name":"Todelora","tagId":"t-todelora","categories":[],"state":"active","pinned":true,"position":1,"showProgress":false,"createdUtc":"2026-12-31T10:00:00Z","modifiedUtc":"2026-12-31T10:00:00Z"}}"""

    private fun provisioned(seq: Int = 10) =
        """[${tag("t-todelora", "Todelora", seq)},{"sequence":${seq + 1},"resource_type":"space_config","action":"upsert","resource_id":"$spaceId","record":${privateConfig()}}]"""

    private fun claimed(new: Boolean, tenantId: String = tenant) =
        """{"private_spaces":[{"assignment_id":"01234567-89ab-cdef-0123-456789abcdef","template":"todelora","display_name":"Todelora","tenant_id":"$tenantId","space_config_id":"$spaceId","claimed_at":"2026-12-31T10:00:00Z","new":$new}],"conflicts":0}"""

    private fun sent() = pushes.flatMap { it["mutations"]!!.jsonArray }.map { it.jsonObject }
    private fun JsonObject.type() = this["resource_type"]!!.jsonPrimitive.content

    @Test fun theClaimRunsAfterBootstrapAndTheProvisionedSpaceArrivesInTheSameSync() = runBlocking<Unit> {
        bootstrapItems = "[$defaultList]"
        claimAnswer = 200 to claimed(new = true)
        afterClaim = provisioned()
        val status = engine.enable(tenant)
        assertEquals(SyncState.SYNCED, status.state)
        assertEquals(1, claims.size)
        assertEquals("in the synced space", tenant, claims.single().getHeader("X-Tenant-ID"))
        assertEquals("Bearer token", claims.single().getHeader("Authorization"))
        assertEquals("no address or anything else in the request", 0L, claims.single().bodySize)
        assertTrue("after the space's data is here", order.indexOf("claim") > order.indexOf("bootstrap") && order.indexOf("claim") > order.indexOf("changes"))
        assertEquals("pulled again for the new Space", "changes", order.last())

        val config = c.spaces.config(spaceId)!!
        assertTrue(SpaceTemplates.isPrivate(config))
        assertEquals("Todelora", config.name)
        assertEquals("t-todelora", config.tagId)
        assertTrue("pinned by default", config.pinned)
        assertFalse("never sent back as a create", sent().any { it.type() == "space_config" })

        // Once per launch: the next sync does not claim again.
        engine.syncNow()
        assertEquals(1, claims.size)
    }

    @Test fun aClaimWithNothingNewDoesNotPullAgain() = runBlocking<Unit> {
        bootstrapItems = "[$defaultList]"
        engine.enable(tenant)
        assertEquals(1, claims.size)
        assertEquals("claim", order.last())
    }

    @Test fun entitlementRequiredAndForbiddenAreQuiet() = runBlocking<Unit> {
        bootstrapItems = "[$defaultList]"
        claimAnswer = 403 to """{"error":{"code":"ENTITLEMENT_REQUIRED","message":"Sync needs a plan."}}"""
        assertEquals(SyncState.SYNCED, engine.enable(tenant).state)
        assertTrue(c.db.sync().observeIssues().first().isEmpty())
        engine.syncNow()
        assertEquals("not again in this launch", 1, claims.size)
    }

    @Test fun aClaimOutsideThePersonalSpaceLeavesOneSyncIssueAndNoError() = runBlocking<Unit> {
        bootstrapItems = "[$defaultList]"
        claimAnswer = 409 to """{"error":{"code":"PERSONAL_SPACE_REQUIRED","message":"Claim in your personal space."}}"""
        assertEquals(SyncState.SYNCED, engine.enable(tenant).state)
        val issues = c.db.sync().observeIssues().first()
        assertEquals(1, issues.size)
        assertEquals(PRIVATE_SPACE_ISSUE, issues.single().entityType)
        assertFalse("no address in it", issues.single().message.contains("@"))
    }

    @Test fun aServerErrorIsRetriedAtTheNextSyncWithoutFailingThisOne() = runBlocking<Unit> {
        bootstrapItems = "[$defaultList]"
        claimAnswer = 503 to """{"error":{"code":"UNAVAILABLE","message":"busy"}}"""
        assertEquals(SyncState.SYNCED, engine.enable(tenant).state)
        claimAnswer = 200 to claimed(new = true)
        afterClaim = provisioned()
        engine.syncNow()
        assertEquals(2, claims.size)
        assertNotNull(c.spaces.config(spaceId))
    }

    @Test fun ownerChangesArePatchesThatKeepTemplateKindAndTagAndACloudDeleteIsFinal() = runBlocking<Unit> {
        bootstrapItems = "[$defaultList]"
        claimAnswer = 200 to claimed(new = true)
        afterClaim = provisioned()
        engine.enable(tenant)
        pushes.clear()
        c.spaces.rename(spaceId, "Launch")
        c.spaces.setPinned(spaceId, false)
        engine.syncNow()
        val patch = sent().single()
        assertEquals("space_config", patch.type())
        assertEquals("patch", patch["action"]!!.jsonPrimitive.content)
        val changes = patch["changes"]!!.jsonObject
        assertEquals("Launch", changes["name"]!!.jsonPrimitive.content)
        assertEquals("todelora", changes["template"]!!.jsonPrimitive.content)
        assertEquals("private", changes["kind"]!!.jsonPrimitive.content)
        assertEquals("t-todelora", changes["tagId"]!!.jsonPrimitive.content)

        // Deleted on another device while archived here: it is gone, never re-sent as a create.
        pushes.clear()
        override = { m ->
            if (m.type() == "space_config") """{"mutation_id":"${m["mutation_id"]!!.jsonPrimitive.content}","status":"conflict","code":"VERSION_CONFLICT","current_deleted":true}"""
            else null
        }
        c.spaces.archive(spaceId)
        engine.syncNow()
        assertNotNull(c.db.spaces().config(spaceId)!!.deletedUtc)
        override = { null }
        pushes.clear()
        engine.syncNow()
        assertFalse(sent().any { it.type() == "space_config" })
        assertTrue(c.db.sync().outbox().isEmpty())
    }

    @Test fun aBadPrivateRecordIsIgnoredAndALocalPrivateRowIsNeverSentAsACreate() = runBlocking<Unit> {
        val bad = "spp_NOT-HEX"
        bootstrapItems = "[$defaultList,{\"resource_type\":\"space_config\",\"action\":\"upsert\",\"resource_id\":\"$bad\",\"record\":${privateConfig(id = bad)}}," +
            "{\"resource_type\":\"space_config\",\"action\":\"upsert\",\"resource_id\":\"$spaceId\",\"record\":${privateConfig(kind = "free")}}]"
        engine.enable(tenant)
        assertNull("not the provisioned id shape", c.db.spaces().config(bad))
        assertNull("an spp_ id is private, whatever its kind says", c.db.spaces().config(spaceId))

        // A private row that never came from the cloud (it can't, but if it did) stays here.
        c.db.spaces().putConfig(WireMapper.spaceConfigFrom(WireMapper.json.parseToJsonElement(privateConfig()).jsonObject["space_config"]!!.jsonObject, 1)
            .copy(serverVersion = null, remoteJson = null))
        engine.enqueue(com.alondra1.app.data.sync.EntityType.SPACE_CONFIG, spaceId)
        pushes.clear()
        engine.syncNow()
        assertFalse(sent().any { it.type() == "space_config" && it["action"]!!.jsonPrimitive.content == "create" })
    }
}
