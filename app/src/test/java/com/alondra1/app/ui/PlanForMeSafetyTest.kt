package com.alondra1.app.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alondra1.app.AppContainer
import com.alondra1.app.TestApp
import com.alondra1.app.TestSupport
import com.alondra1.app.auth.AccountRepository
import com.alondra1.app.auth.ApiClient
import com.alondra1.app.auth.SessionStore
import com.alondra1.app.data.repository.PlanningException
import com.alondra1.app.data.repository.PlanningRepository
import com.alondra1.app.data.sync.SyncEngine
import com.alondra1.app.domain.Planning
import com.alondra1.app.features.planning.PlanForMeSheet
import com.alondra1.app.data.notifications.RecordingReminderScheduler
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * BL-090 / AL1-SPEC-0020 MAGIC-SAFE-06 on Android: the Plan for me safety answers of POST /v1/planning/generate show
 * fixed, neutral words (never the rule, the category or the text), keep the user's text, are announced by TalkBack,
 * are never retried automatically, and honour Retry-After.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestApp::class, qualifiers = "w411dp-h891dp")
class PlanForMeSafetyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val server = MockWebServer()
    private val generates = AtomicInteger()
    @Volatile private var answer: MockResponse = MockResponse().setResponseCode(500)
    private lateinit var session: SessionStore
    private lateinit var api: ApiClient

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path.orEmpty()) {
                "/v1/planning/quota" -> MockResponse().setBody("""{"enabled":true,"quota":{"plan":"personal","limit":100,"entitled":true}}""")
                "/v1/planning/generate" -> { generates.incrementAndGet(); answer }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        session = SessionStore.inMemory(TestSupport.context(), "plan-safety-${System.nanoTime()}")
        session.saveTokens(buildJsonObject {
            put("access_token", "token"); put("refresh_token", "refresh")
            put("user", buildJsonObject { put("id", "me"); put("email", "ana@example.com") })
        })
        session.setSync("t1", false)
        api = ApiClient(server.url("/").toString(), session)
    }

    @After fun tearDown() { server.shutdown() }

    private fun refusal(status: Int, code: String, retryAfter: Long? = null) = MockResponse().setResponseCode(status).apply {
        retryAfter?.let { setHeader("Retry-After", it.toString()) }
        // The server's own message is not shown: the client keeps its fixed, neutral words.
        setBody("""{"error":{"code":"$code","message":"server text","request_id":"r1"}}""")
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun open() {
        val c = TestSupport.container()
        val engine = SyncEngine(c.db, api, session, c.time, RecordingReminderScheduler(), null)
        val container = AppContainer(c.db, c.time, c.reminders, c.settings, cloud = AppContainer.Cloud(session, api, AccountRepository(api, session), engine) {})
        rule.setContent { MaterialTheme { PlanForMeSheet(container, onDismiss = {}, onSaved = {}, onUsage = {}) } }
        rule.waitUntil(5_000) { idle(50); rule.onAllNodes(hasTestTag("planTopic")).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Asks for a plan and waits for the answer with [tag]; returns its text. */
    private fun ask(tag: String = "planError"): String {
        rule.onNodeWithTag("planTopic").performTextInput("A synthetic topic")
        // A click in the bottom sheet goes through its semantics action under Robolectric (as in AppFlowsTest).
        rule.onNodeWithTag("createPlan").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitUntil(5_000) { idle(50); rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
        val node = rule.onNodeWithTag(tag).fetchSemanticsNode()
        assertEquals("TalkBack announces the answer", LiveRegionMode.Polite, node.config[SemanticsProperties.LiveRegion])
        return node.config[SemanticsProperties.Text].joinToString(" ") { it.text }
    }

    private fun assertTextKept() = rule.onNode(hasTestTag("planTopic") and hasText("A synthetic topic")).assertExists()

    private fun assertNeutral(text: String) {
        assertFalse("never the server's raw text", text.contains("server text"))
        listOf("violen", "sexual", "self-harm", "hate", "weapon", "fraud", "polic", "categor", "moderat").forEach {
            assertFalse("never names the rule or the category: $it", text.lowercase().contains(it))
        }
    }

    @Test fun contentNotAllowedKeepsTheTextAndSuggestsADifferentTopic() {
        answer = refusal(422, "CONTENT_NOT_ALLOWED")
        open()
        val text = ask()
        assertEquals(Planning.SAFETY_TOPIC, text)
        assertNeutral(text)
        assertTextKept()
        rule.onNodeWithTag("createPlan").assertIsEnabled()
        idle(5_000)
        assertEquals(1, generates.get())
    }

    @Test fun outputNotAllowedShowsNoPlanAndIsNotRetriedAutomatically() {
        answer = refusal(422, "OUTPUT_NOT_ALLOWED")
        open()
        val text = ask()
        assertTrue(text.contains("no tasks were created"))
        assertNeutral(text)
        assertTextKept()
        rule.onNodeWithTag("planCount").assertDoesNotExist()
        idle(10_000)
        assertEquals("never retried automatically", 1, generates.get())
    }

    @Test fun supportSuggestedShowsASupportiveMessageAndNoPlan() {
        answer = refusal(422, "SUPPORT_SUGGESTED")
        open()
        val text = ask("planSupport")
        assertEquals(Planning.SUPPORT_MESSAGE, text)
        assertTrue(text.contains("crisis line"))
        assertNeutral(text)
        rule.onNodeWithTag("planError").assertDoesNotExist()
        rule.onNodeWithTag("planCount").assertDoesNotExist()
        assertTextKept()
    }

    @Test fun safetyUnavailableWaitsForRetryAfter() {
        answer = refusal(503, "SAFETY_UNAVAILABLE", retryAfter = 120)
        open()
        val text = ask()
        assertEquals("Plan for me is unavailable right now. Your lists are still available. Try again in 2 minutes.", text)
        rule.onNodeWithTag("createPlan").assertIsNotEnabled()
        rule.mainClock.advanceTimeBy(121_000)
        rule.waitUntil(5_000) { idle(100); rule.mainClock.advanceTimeBy(1_000); runCatching { rule.onNodeWithTag("createPlan").assertIsEnabled() }.isSuccess }
        assertEquals("never retried automatically", 1, generates.get())
    }

    @Test fun safetyCooldownPausesOnlyPlanForMe() {
        answer = refusal(429, "SAFETY_COOLDOWN", retryAfter = 3 * 3600L)
        open()
        val text = ask()
        assertEquals("Plan for me is paused for a while on this account. Your tasks and lists are not affected. Try again in about 3 hours.", text)
        assertNeutral(text)
        assertTextKept()
        rule.onNodeWithTag("createPlan").assertIsNotEnabled()
        assertEquals(1, generates.get())
    }

    @Test fun retryAfterComesFromTheHeaderOrTheEnvelope() = runBlocking<Unit> {
        val repo = PlanningRepository(api, session, AccountRepository(api, session))
        fun code(): PlanningException = try { runBlocking { repo.generate(buildJsonObject { }) }; error("no failure") } catch (e: PlanningException) { e }
        answer = refusal(429, "SAFETY_COOLDOWN", retryAfter = 900)
        assertEquals(900L, code().retryAfterSeconds)
        answer = MockResponse().setResponseCode(503).setBody("""{"error":{"code":"SAFETY_UNAVAILABLE","message":"x","retry_after_seconds":30}}""")
        code().let { assertEquals("SAFETY_UNAVAILABLE", it.code); assertEquals(30L, it.retryAfterSeconds) }
        answer = refusal(422, "CONTENT_NOT_ALLOWED")
        assertEquals(null, code().retryAfterSeconds)
    }
}
