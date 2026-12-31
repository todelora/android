package com.alondra1.app.domain

import com.alondra1.app.core.Ids
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.LocalDate

/**
 * Plan for me (FEATURES_EXTENSION Part A): the request for POST /v1/planning/generate, the editable preview and the
 * plain messages, the same as the Web and Windows. Nothing here touches the network or the database.
 */
object Planning {
    const val MAX_TOPIC = 2000

    data class Example(val label: String, val text: String)

    val EXAMPLES = listOf(
        Example("Plan my weekend", "Plan my weekend."),
        Example("What to cook", "What should I cook this week?"),
        Example("Organize my home", "Help me organize my home."),
        Example("Prepare for a trip", "Help me prepare for a trip."),
        Example("Plan a date", "Plan a nice date."),
        Example("Organize a party", "Help me organize a party."),
        Example("Learn something new", "Help me learn something new."),
        Example("Relax today", "Help me relax today."),
        Example("Surprise me", "Surprise me with a few varied, practical and low-cost things to do."),
    )

    enum class Period(val wire: String, val label: String) {
        AUTOMATIC("automatic", "Automatic"), TODAY("today", "Today"), TOMORROW("tomorrow", "Tomorrow"),
        WEEKEND("weekend", "This weekend"), THIS_WEEK("this_week", "This week"), NONE("none", "No deadline"),
    }

    enum class Detail(val wire: String, val label: String) { QUICK("quick", "Quick"), BALANCED("balanced", "Balanced"), DETAILED("detailed", "Detailed") }

    enum class Mode(val wire: String) { CREATE("create"), ALTERNATIVE("alternative"), REFINE("refine") }

    /** One editable row. [include] is the selection, never a completion state. */
    data class DraftTask(
        val key: String = Ids.newId(),
        val include: Boolean = true,
        val title: String,
        val description: String = "",
        val date: LocalDate? = null,
        val minutes: Int? = null,
        val important: Boolean = false,
        val subtasks: List<String> = emptyList(),
    )

    data class Draft(val title: String, val description: String, val tasks: List<DraftTask>) {
        val selected get() = tasks.filter { it.include && it.title.isNotBlank() }
    }

    /** The server's PlanPreview (contract/openapi.yaml) as an editable draft. */
    fun draftOf(plan: JsonObject): Draft = Draft(
        title = plan.str("title"),
        description = plan.str("description"),
        tasks = (plan["tasks"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { t ->
            DraftTask(
                title = t.str("title"), description = t.str("description"),
                date = t["suggestedDate"]?.jsonPrimitive?.contentOrNull?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
                minutes = t["estimatedMinutes"]?.jsonPrimitive?.intOrNull,
                important = t["priority"]?.jsonPrimitive?.contentOrNull == "high",
                subtasks = (t["subtasks"] as? JsonArray).orEmpty().mapNotNull { s -> (s as? JsonObject)?.str("title")?.takeIf(String::isNotBlank) },
            )
        },
    )

    /** The edited draft in the server's shape (sent with "Adjust my plan" and "Try another plan"). */
    fun planOf(draft: Draft): JsonObject = buildJsonObject {
        put("title", draft.title.trim().ifEmpty { "Plan" })
        put("description", draft.description.trim())
        put("tasks", buildJsonArray {
            draft.tasks.filter { it.title.isNotBlank() }.forEach { t ->
                add(buildJsonObject {
                    put("title", t.title.trim())
                    put("description", t.description.trim())
                    put("suggestedDate", t.date?.let { JsonPrimitive(it.toString()) } ?: JsonNull)
                    put("estimatedMinutes", t.minutes?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("priority", if (t.important) "high" else "normal")
                    put("subtasks", buildJsonArray { t.subtasks.filter(String::isNotBlank).forEach { s -> add(buildJsonObject { put("title", s.trim()) }) } })
                })
            }
        })
    }

    /** A request with a fresh idempotency key (each intentional request gets its own). */
    fun requestBody(
        topic: String, period: Period, detail: Detail, mode: Mode, locale: String, timeZone: String,
        instruction: String? = null, previous: Draft? = null, requestId: String = Ids.newId(),
    ): JsonObject = buildJsonObject {
        put("requestId", requestId)
        put("topic", topic.trim())
        put("locale", locale)
        put("timeZone", timeZone)
        put("timePeriod", period.wire)
        put("detail", detail.wire)
        put("mode", mode.wire)
        put("platform", "android")
        if (mode == Mode.REFINE) put("instruction", instruction.orEmpty().trim())
        if (mode != Mode.CREATE && previous != null) put("previousPlan", planOf(previous))
    }

    /** Plain messages for the server's planning errors (the server's own message is used when it is specific). */
    fun errorMessage(code: String?, fallback: String?): String = when (code) {
        "NETWORK" -> "You're offline. Plan for me needs a connection; your text is kept."
        "FEATURE_DISABLED" -> "Plan for me is unavailable right now. Your lists are still available."
        "RATE_LIMITED", "ATTEMPT_LIMIT" -> fallback?.takeIf(String::isNotBlank) ?: "You've made several plans recently. Try again in a minute."
        "CONCURRENCY_LIMIT" -> "A plan is already being made. Wait for it to finish."
        "SERVICE_BUSY", "BUDGET_EXHAUSTED" -> "Planning is temporarily unavailable. Your lists are still available."
        "PROVIDER_TIMEOUT" -> "Planning took too long. Try again; your text is kept."
        "PROVIDER_UNAVAILABLE", "INVALID_PROVIDER_OUTPUT" -> "The plan could not be made this time. Try again; your text is kept."
        "ACCOUNT_SUSPENDED" -> "Plan for me is turned off for this account. Your lists are still available."
        "PLAN_REQUIRED" -> GATE_PLAN_BODY
        // BL-090 safety answers: fixed, neutral words that never name the rule, the category or the text.
        "CONTENT_NOT_ALLOWED" -> SAFETY_TOPIC
        "OUTPUT_NOT_ALLOWED" -> "Plan for me couldn't make a suitable plan for this. Try a different topic; no tasks were created."
        "SUPPORT_SUGGESTED" -> SUPPORT_MESSAGE
        "SAFETY_UNAVAILABLE" -> "Plan for me is unavailable right now. Your lists are still available."
        "SAFETY_COOLDOWN" -> "Plan for me is paused for a while on this account. Your tasks and lists are not affected."
        else -> fallback?.takeIf(String::isNotBlank) ?: "The plan could not be made. Try again."
    }

    const val SAFETY_TOPIC = "Plan for me can help with everyday tasks. Try a different topic."
    const val SUPPORT_MESSAGE = "It sounds like you may be going through something hard. You don't have to face it alone: " +
        "please reach out to someone you trust or a local crisis line. If you are in immediate danger, call your local emergency number."

    /** Codes after which Plan for me waits for Retry-After before it can be asked again (never retried automatically). */
    private val WAIT_CODES = setOf("SAFETY_UNAVAILABLE", "SAFETY_COOLDOWN")

    /** Seconds to wait before Plan for me can be asked again; null when the code needs no wait. */
    fun waitSeconds(code: String?, retryAfterSeconds: Long?): Long? =
        if (code in WAIT_CODES) (retryAfterSeconds?.takeIf { it > 0 } ?: 60L).coerceAtMost(7 * 24 * 3600L) else null

    /** "Try again in …" for a wait of [seconds]. */
    fun waitText(seconds: Long): String {
        val minutes = (seconds + 59) / 60
        val hours = (seconds + 3599) / 3600
        return when {
            minutes <= 1 -> "Try again in a minute."
            minutes < 60 -> "Try again in $minutes minutes."
            hours == 1L -> "Try again in about an hour."
            hours < 48 -> "Try again in about $hours hours."
            else -> "Try again in about ${(hours + 23) / 24} days."
        }
    }

    /** A request about self-harm or crisis: a supportive message, not an error, and no plan. */
    fun isSupport(code: String?) = code == "SUPPORT_SUGGESTED"

    /** A safety answer is shown in neutral colours, not as an error. */
    fun isSafety(code: String?) = code in setOf("CONTENT_NOT_ALLOWED", "OUTPUT_NOT_ALLOWED", "SUPPORT_SUGGESTED", "SAFETY_UNAVAILABLE", "SAFETY_COOLDOWN")

    // The inline unlock banner (analytics spec §8.2): the same words on every client.
    const val GATE_ACCOUNT_TITLE = "Unlock Magic with a Todelora account"
    const val GATE_ACCOUNT_BODY = "Create an account or sign in, then choose a plan to use AI-powered productivity features. " +
        "Your existing local tasks, notes and other data stay on your device unless you choose to synchronize them."
    const val GATE_PLAN_TITLE = "Plan for me is part of Personal and Friends & Family"
    const val GATE_PLAN_BODY = "Your plan doesn't include AI features. Your tasks and lists are not affected. " +
        "Payments are not open yet; plans can't be bought in the app."

    /** quota.entitled from GET /v1/planning/quota (or /usage): false only when the server says the plan has no Plan for me. */
    fun entitled(response: JsonObject): Boolean =
        (response["quota"] as? JsonObject)?.get("entitled")?.jsonPrimitive?.booleanOrNull != false

    /** The lines of Settings → Usage & limits from GET /v1/planning/usage. Counts only, never costs. */
    fun usageLines(u: JsonObject, formatDate: (String) -> String): List<String> {
        if (u["available"]?.jsonPrimitive?.booleanOrNull != true) return listOf("Plan for me is unavailable right now.")
        val q = u["quota"]?.jsonObject ?: return emptyList()
        if (!entitled(u)) return listOf("Plan for me is part of Personal and Friends & Family, which are not available yet.")
        fun n(o: JsonObject?, k: String) = o?.get(k)?.jsonPrimitive?.intOrNull ?: 0
        val who = if (q.str("scope") == "tenant") "this space" else "you"
        val remaining = n(q, "remaining")
        val lines = mutableListOf(
            "${n(q, "used")} of ${n(q, "limit")} plans used this month by $who",
            "$remaining ${if (remaining == 1) "plan" else "plans"} left · resets ${formatDate(q.str("resets_at"))}",
        )
        val own = u["own"] as? JsonObject
        if (own != null && q.str("scope") == "tenant") lines += "${n(own, "own_successful_plans_this_month")} made by you"
        val limits = u["limits"] as? JsonObject
        if (n(limits, "per_minute") > 0) lines += "Up to ${n(limits, "per_minute")} requests a minute, ${n(limits, "per_hour")} an hour and ${n(limits, "per_utc_day")} a day"
        return lines
    }

    private fun JsonObject.str(key: String) = this[key]?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull } ?: ""
}
