package com.alondra1.app.domain

import com.alondra1.app.data.local.SpaceConfigEntity
import com.alondra1.app.data.local.SpaceItemEntity
import com.alondra1.app.data.local.TagLinkEntity
import com.alondra1.app.data.local.TaskEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.time.ZonedDateTime

/** A Space change that cannot be made, with a reason to show as it is. */
class SpaceException(message: String) : Exception(message)

/**
 * A predefined Todelora Space (BL-091, backend ADR 0010): the bundled catalogue is the contract fixture
 * space-templates-v1.json, copied unchanged into resources/spaces, so Spaces work offline. [pressureFree] (My Life)
 * means no overdue counters; [sensitive] (Health) keeps the Space's content out of notification previews and
 * suggestions (and there is no analytics of Space content at all).
 */
data class SpaceTemplate(
    val id: String,
    val kind: String,
    val categories: List<String>,
    val itemTypes: List<String>,
    val pressureFree: Boolean,
    val sensitive: Boolean,
    /** A Private Space template (BL-094, backend ADR 0011): owner-only, provisioned by the cloud, never enabled here. */
    val private: Boolean = false,
    /** A Private Space whose template this app does not know: shown with its name, synced and deletable, not edited. */
    val readOnly: Boolean = false,
) {
    val configId: String get() = SpaceTemplates.configId(id)
}

object SpaceTemplates {
    const val RESOURCE = "spaces/space-templates-v1.json"
    /** The six free Spaces, in the catalogue's display order. Premium candidates are not shown (nothing is gated). */
    val FREE_ORDER = listOf("my_life", "my_year", "goals", "home", "health", "family")

    fun configId(template: String) = "sp_$template"

    fun parse(text: String): List<SpaceTemplate> =
        Json.parseToJsonElement(text).jsonObject["templates"]!!.jsonArray.map { e ->
            val o = e.jsonObject
            SpaceTemplate(
                id = o["id"]!!.str(),
                kind = o["kind"]?.str() ?: "free",
                categories = (o["categories"] as? JsonArray).orEmpty().map { it.str() },
                itemTypes = (o["itemTypes"] as? JsonArray).orEmpty().map { it.str() },
                pressureFree = (o["pressureFree"] as? JsonPrimitive)?.booleanOrNull ?: false,
                sensitive = (o["sensitive"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
        }

    /** The bundled catalogue: free templates only, in [FREE_ORDER]. */
    val bundled: List<SpaceTemplate> by lazy {
        val text = SpaceTemplates::class.java.classLoader!!.getResourceAsStream(RESOURCE)!!.use { it.readBytes().toString(Charsets.UTF_8) }
        parse(text).filter { it.kind == "free" }.sortedBy { FREE_ORDER.indexOf(it.id).let { i -> if (i < 0) Int.MAX_VALUE else i } }
    }

    fun byId(id: String): SpaceTemplate? = bundled.firstOrNull { it.id == id }

    const val KIND_PRIVATE = "private"
    private val PRIVATE_ID = Regex("^spp_[0-9a-f]{32}$")

    /**
     * The approved Private Space templates (backend `tasks.PrivateSpaceTemplates`, OpenAPI `PrivateSpaceConfig`). They are
     * not in the public catalogue and are never offered for enabling: a Private Space exists only because the cloud
     * provisioned it after an operator assignment was claimed. Private content is sensitive: it stays out of notification
     * previews and suggestions, like Health.
     */
    val privateTemplates: List<SpaceTemplate> = listOf(
        SpaceTemplate("todelora", KIND_PRIVATE,
            listOf("product_development", "production_readiness", "marketing_research", "commercial_readiness", "security_infrastructure"),
            itemTypes = emptyList(), pressureFree = false, sensitive = true, private = true),
    )

    /** A Private Space configuration (kind private; its id is spp_ + 32 hex digits). */
    fun isPrivate(config: SpaceConfigEntity): Boolean = config.kind == KIND_PRIVATE || config.id.startsWith("spp_")

    /** The id shape of a Private Space: 'spp_' + the assignment id as 32 hex digits. */
    fun isPrivateId(id: String): Boolean = PRIVATE_ID.matches(id)

    /**
     * The template a configuration is shown with: a free catalogue template, an approved private template, or (a
     * Private Space of a template this version does not know) a read-only one. Null: not shown (an unknown free kind).
     */
    fun forConfig(config: SpaceConfigEntity): SpaceTemplate? =
        if (isPrivate(config)) privateTemplates.firstOrNull { it.id == config.template }
            ?: SpaceTemplate(config.template, KIND_PRIVATE, emptyList(), emptyList(), pressureFree = false, sensitive = true, private = true, readOnly = true)
        else byId(config.template)

    /** English names for places without resources (sync issue titles). The UI uses the localized string resources. */
    fun englishName(template: String): String = when (template) {
        "my_life" -> "My Life"; "goals" -> "Goals"; "home" -> "Home"; "health" -> "Health"; "family" -> "Family"; "my_year" -> "My Year"
        "todelora" -> "Todelora"
        else -> "Space"
    }

    private fun kotlinx.serialization.json.JsonElement.str() = (this as JsonPrimitive).content
}

/** One category of a Space: the template's key (or custom_<name>) and its tag. */
data class SpaceCategoryRef(val key: String, val tagId: String) {
    companion object {
        fun parse(json: String): List<SpaceCategoryRef> = runCatching {
            Json.parseToJsonElement(json).jsonArray.mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val key = (o["key"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val tag = (o["tagId"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                SpaceCategoryRef(key, tag)
            }
        }.getOrDefault(emptyList())

        fun encode(categories: List<SpaceCategoryRef>): String =
            buildJsonArray { categories.forEach { c -> add(buildJsonObject { put("key", c.key); put("tagId", c.tagId) }) } }.toString()
    }
}

/** Item types of the contract (space-items-v1). */
object SpaceItemType {
    const val GOAL = "goal"
    const val MILESTONE = "milestone"
    const val ROUTINE = "routine"
    const val METRIC = "metric"
    const val MEASUREMENT = "measurement"
    const val REFLECTION = "reflection"
}

/** What a Space dashboard shows, computed from the canonical tasks (each task id counted once). */
data class SpaceDashboard(
    val tasks: List<TaskEntity>,
    val open: List<TaskEntity>,
    val done: Int,
    /** Null when the Space is pressure-free (My Life): no overdue counters at all. */
    val overdue: Int?,
    /** Null unless the Space shows progress (showProgress): done / all, as a fraction. */
    val progress: Float?,
    /** Open tasks due in the next 14 days, soonest first. */
    val upcoming: List<TaskEntity>,
    /** Per category key: (done, total) over the tasks with that category's tag, each task once per category. */
    val categories: Map<String, Pair<Int, Int>>,
    /** Items of the Space (goals, milestones, reflections …), with their task ids limited to tasks on this device. */
    val items: List<SpaceItemView>,
)

data class SpaceItemView(val item: SpaceItemEntity, val taskIds: List<String>, val done: Int) {
    val achieved: Boolean get() = item.achievedUtc != null || (taskIds.isNotEmpty() && done == taskIds.size)
}

/** One month of My Year: tasks due that month (each once) and items planned for it. */
data class YearMonth(val month: Int, val total: Int, val done: Int, val plans: Int)

object SpaceRules {
    /** Ids of the live tasks with a live (not removed) link to [tagId]. */
    fun memberIds(tagId: String, links: List<TagLinkEntity>): Set<String> =
        links.filter { it.tagId == tagId && !it.removed && it.deletedUtc == null && it.objectType == TagRules.TASK }.map { it.objectRef }.toSet()

    fun members(config: SpaceConfigEntity, tasks: List<TaskEntity>, links: List<TagLinkEntity>): List<TaskEntity> {
        val ids = memberIds(config.tagId, links)
        // distinctBy: one canonical task, whatever the number of links or categories.
        return tasks.filter { it.deletedUtc == null && it.id in ids }.distinctBy { it.id }
    }

    fun taskIds(item: SpaceItemEntity): List<String> = runCatching {
        Json.parseToJsonElement(item.taskIdsJson).jsonArray.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    }.getOrDefault(emptyList())

    fun encodeTaskIds(ids: List<String>): String = buildJsonArray { ids.distinct().forEach { add(JsonPrimitive(it)) } }.toString()

    fun dashboard(
        config: SpaceConfigEntity,
        template: SpaceTemplate?,
        tasks: List<TaskEntity>,
        links: List<TagLinkEntity>,
        items: List<SpaceItemEntity>,
        now: ZonedDateTime,
    ): SpaceDashboard {
        val members = members(config, tasks, links)
        val open = members.filter { !it.completed }
        val done = members.count { it.completed }
        val pressureFree = template?.pressureFree ?: false
        val today = now.toLocalDate()
        val upcoming = open.filter { t -> t.dueDate?.let { !it.isBefore(today) && !it.isAfter(today.plusDays(14)) } == true }
            .sortedWith(compareBy({ it.dueDate }, { it.dueTime }, { it.position }))
        val byId = tasks.filter { it.deletedUtc == null }.associateBy { it.id }
        val categories = SpaceCategoryRef.parse(config.categoriesJson).associate { c ->
            val ids = memberIds(c.tagId, links).filter { it in members.map(TaskEntity::id) }.toSet()
            val inCategory = ids.mapNotNull(byId::get)
            c.key to (inCategory.count { it.completed } to inCategory.size)
        }
        val views = items.filter { it.spaceId == config.id && it.deletedUtc == null }.map { item ->
            // Ids of tasks this device does not have (deleted since) are skipped, never shown or counted.
            val present = taskIds(item).filter { it in byId }
            SpaceItemView(item, present, present.count { byId[it]!!.completed })
        }
        return SpaceDashboard(
            tasks = members,
            open = TaskRules.sort(open, TaskSort.DUE_DATE),
            done = done,
            overdue = if (pressureFree) null else open.count { TaskRules.isOverdue(it, now) },
            progress = if (config.showProgress && members.isNotEmpty()) done.toFloat() / members.size else if (config.showProgress) 0f else null,
            upcoming = upcoming,
            categories = categories,
            items = views,
        )
    }

    /** My Year: the twelve months of [year], from the Space's tasks (by due date, each once) and its planned items. */
    fun yearOverview(dashboard: SpaceDashboard, year: Int): List<YearMonth> = (1..12).map { m ->
        val inMonth = dashboard.tasks.filter { it.dueDate?.let { d -> d.year == year && d.monthValue == m } == true }
        YearMonth(m, inMonth.size, inMonth.count { it.completed },
            dashboard.items.count { it.item.periodYear == year && it.item.periodMonth == m && it.item.itemType != SpaceItemType.REFLECTION })
    }

    /**
     * My Year carry-over candidates: last year's plans (goals and milestones with a period of [fromYear]) that are not
     * achieved and were not carried over yet. Nothing is carried without the person's approval.
     */
    fun carryOverCandidates(dashboard: SpaceDashboard, fromYear: Int): List<SpaceItemView> {
        val carried = dashboard.items.mapNotNull { it.item.carriedFromId }.toSet()
        return dashboard.items.filter {
            it.item.periodYear == fromYear && it.item.itemType != SpaceItemType.REFLECTION && !it.achieved && it.item.id !in carried
        }
    }

    /**
     * True when the task is in a sensitive Space (Health) or a Private Space (BL-094): its text stays out of notification
     * previews and suggestions. A Private Space's category tags count too, so a task tagged only by category is covered.
     */
    fun isSensitive(taskId: String, configs: List<SpaceConfigEntity>, links: List<TagLinkEntity>): Boolean {
        val sensitiveTags = configs.filter { it.deletedUtc == null && SpaceTemplates.forConfig(it)?.sensitive == true }.flatMap { c ->
            listOf(c.tagId) + if (SpaceTemplates.isPrivate(c)) SpaceCategoryRef.parse(c.categoriesJson).map { it.tagId } else emptyList()
        }.toSet()
        return links.any { it.objectType == TagRules.TASK && it.objectRef == taskId && it.tagId in sensitiveTags && !it.removed && it.deletedUtc == null }
    }

    /** The year a My Year dashboard opens on. */
    fun currentYear(today: LocalDate) = today.year
}
