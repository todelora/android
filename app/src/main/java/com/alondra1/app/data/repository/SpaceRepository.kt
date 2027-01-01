package com.alondra1.app.data.repository

import androidx.room.withTransaction
import com.alondra1.app.core.Ids
import com.alondra1.app.core.TimeSource
import com.alondra1.app.data.local.AppDatabase
import com.alondra1.app.data.local.SpaceConfigEntity
import com.alondra1.app.data.local.SpaceItemEntity
import com.alondra1.app.data.local.TaskEntity
import com.alondra1.app.data.sync.ChangeRecorder
import com.alondra1.app.data.sync.EntityType
import com.alondra1.app.data.sync.WireMapper
import com.alondra1.app.domain.SpaceCategoryRef
import com.alondra1.app.domain.SpaceException
import com.alondra1.app.domain.SpaceItemType
import com.alondra1.app.domain.SpaceRules
import com.alondra1.app.domain.SpaceTemplate
import com.alondra1.app.domain.SpaceTemplates
import com.alondra1.app.domain.TagRules
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate

/**
 * Todelora Spaces (BL-091, backend ADR 0010) on the one task engine. A Space is a configuration naming a mapping tag;
 * a task is in the Space when it has a live tag link to that tag, so adding a task to a Space is a task plus a tag link
 * and removing it unassigns the link (removed = true). Tasks are never copied: My Day, Planned, reminders, completion
 * and deletion act on the one canonical task. Nothing here creates, completes or reschedules tasks by itself.
 */
class SpaceRepository(
    private val db: AppDatabase,
    private val time: TimeSource,
    private val changes: ChangeRecorder = ChangeRecorder.LocalOnly,
    private val tags: TagRepository,
    private val todo: TodoRepository,
) {
    private val spaces = db.spaces()

    fun observeConfigs(): Flow<List<SpaceConfigEntity>> = spaces.observeConfigs()
    fun observeItems(): Flow<List<SpaceItemEntity>> = spaces.observeItems()
    suspend fun configs(): List<SpaceConfigEntity> = spaces.configs()
    suspend fun config(id: String): SpaceConfigEntity? = spaces.config(id)?.takeIf { it.deletedUtc == null }

    private fun template(id: String): SpaceTemplate = SpaceTemplates.byId(id) ?: throw SpaceException("This Space is not available.")

    private suspend fun live(id: String): SpaceConfigEntity = config(id) ?: throw SpaceException("This Space no longer exists.")

    /**
     * A Space this device may change. A Private Space of a template this version does not know is read-only here
     * (OpenAPI PrivateSpaceConfig): it stays readable, synced and deletable.
     */
    private suspend fun writable(id: String): SpaceConfigEntity {
        val config = live(id)
        if (SpaceTemplates.forConfig(config)?.readOnly == true) throw SpaceException(READ_ONLY)
        return config
    }

    /** The template of a live Space (free or private). */
    private fun templateOf(config: SpaceConfigEntity): SpaceTemplate =
        SpaceTemplates.forConfig(config)?.takeIf { !it.readOnly } ?: throw SpaceException(READ_ONLY)

    /**
     * Enables a predefined Space: picks [tagId] or finds or creates a tag named [displayName], then creates the
     * configuration sp_<template>. The tag and the configuration go up in one push (tags before configurations). An
     * archived Space becomes active again; a deleted one is revived (its earlier items stay deleted).
     */
    suspend fun enable(templateId: String, displayName: String, tagId: String? = null): SpaceConfigEntity {
        val template = template(templateId)
        val id = template.configId
        val existing = spaces.config(id)
        val now = time.now()
        if (existing != null && existing.deletedUtc == null) {
            if (existing.state == STATE_ACTIVE) return existing
            val active = existing.copy(state = STATE_ACTIVE, pinned = true, position = nextPosition(), modifiedUtc = now)
            spaces.putConfig(active)
            changes.recorded(EntityType.SPACE_CONFIG, id)
            return active
        }
        val tag = tagId?.let { pick(it, id) } ?: existing?.tagId?.takeIf { usable(it, id) } ?: mappingTag(displayName, id)
        val config = existing?.copy(
            // Revived: the same id as the next version (the cloud revives a deleted configuration on create).
            tagId = tag, state = STATE_ACTIVE, pinned = true, position = nextPosition(), deletedUtc = null, modifiedUtc = now,
        ) ?: SpaceConfigEntity(id = id, template = template.id, kind = template.kind, tagId = tag, state = STATE_ACTIVE, pinned = true,
            position = nextPosition(), createdUtc = now, modifiedUtc = now)
        spaces.putConfig(config)
        changes.recorded(EntityType.SPACE_CONFIG, id)
        return config
    }

    private suspend fun usable(tagId: String, spaceId: String): Boolean =
        db.tags().get(tagId)?.deletedUtc == null && db.tags().get(tagId) != null && spaces.configs().none { it.id != spaceId && it.tagId == tagId }

    private suspend fun pick(tagId: String, spaceId: String): String {
        if (db.tags().get(tagId)?.deletedUtc != null || db.tags().get(tagId) == null) throw SpaceException("This tag no longer exists.")
        if (!usable(tagId, spaceId)) throw SpaceException("Another Space already uses this tag. Choose another tag.")
        return tagId
    }

    /** A tag with the Space's name; when another Space maps that tag, a numbered one ("Home 2"). */
    private suspend fun mappingTag(name: String, spaceId: String): String {
        for (n in 1..20) {
            val candidate = if (n == 1) name else "$name $n"
            val tag = tags.findOrCreate(candidate)
            if (usable(tag.id, spaceId)) return tag.id
        }
        throw SpaceException("Choose a tag for this Space.")
    }

    private suspend fun nextPosition(): Double = (spaces.configs().filter { it.pinned }.maxOfOrNull { it.position } ?: 0.0) + 1

    private suspend fun update(id: String, change: (SpaceConfigEntity) -> SpaceConfigEntity) {
        val current = writable(id)
        val next = change(current)
        if (next == current) return
        // A Private Space's template, kind and mapping tag never change (the cloud refuses it: 422 VALIDATION_FAILED).
        check(next.id == current.id && next.template == current.template && next.kind == current.kind && next.tagId == current.tagId ||
            !SpaceTemplates.isPrivate(current)) { "A Private Space's template, kind and tag cannot change." }
        spaces.putConfig(next.copy(modifiedUtc = time.now()))
        changes.recorded(EntityType.SPACE_CONFIG, id)
    }

    /** Disabling: archived and unpinned. Nothing is deleted; enabling it again brings everything back. */
    suspend fun archive(id: String) = update(id) { it.copy(state = STATE_ARCHIVED, pinned = false) }

    /**
     * Brings an archived Space back, pinned again. This is how an archived Private Space returns (it can't be enabled
     * from the catalogue: it is never in it).
     */
    suspend fun restore(id: String) {
        val config = spaces.config(id)?.takeIf { it.deletedUtc == null && it.state == STATE_ARCHIVED } ?: return
        val position = nextPosition()
        update(config.id) { it.copy(state = STATE_ACTIVE, pinned = true, position = position) }
    }

    suspend fun setPinned(id: String, pinned: Boolean) {
        val position = if (pinned) nextPosition() else null
        update(id) { it.copy(pinned = pinned, position = position ?: it.position) }
    }

    /** Moves a pinned Space up (-1) or down (+1) among the pinned ones. */
    suspend fun movePinned(id: String, delta: Int) {
        // A read-only Private Space keeps its place: only the Spaces this device may change swap positions.
        val pinned = spaces.configs().filter { it.pinned && it.state == STATE_ACTIVE && SpaceTemplates.forConfig(it)?.readOnly != true }.sortedBy { it.position }
        val from = pinned.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return
        val to = (from + delta).coerceIn(0, pinned.lastIndex)
        if (to == from) return
        val other = pinned[to]
        val mine = pinned[from]
        update(mine.id) { it.copy(position = other.position) }
        update(other.id) { it.copy(position = mine.position) }
    }

    suspend fun setShowProgress(id: String, on: Boolean) = update(id) { it.copy(showProgress = on) }

    suspend fun rename(id: String, name: String?) = update(id) { it.copy(name = name?.trim()?.take(64)?.ifEmpty { null }) }

    /** The first-open poster was dismissed: it is shown once per person (synced). */
    suspend fun completeOnboarding(id: String) = update(id) { if (it.onboardingCompletedUtc != null) it else it.copy(onboardingCompletedUtc = time.now()) }

    /**
     * Deletes the Space and its items. Its tags, tag links and tasks stay (the cloud deletes the items itself, so only
     * the configuration is sent).
     */
    suspend fun delete(id: String) {
        // Also for a read-only Private Space: deleting is always possible, and final (the cloud never reissues it).
        val current = spaces.config(id)?.takeIf { it.deletedUtc == null } ?: return
        val now = time.now()
        db.withTransaction {
            spaces.itemsOf(id).forEach { spaces.putItem(it.copy(deletedUtc = now, modifiedUtc = now)) }
            spaces.putConfig(current.copy(deletedUtc = now, pinned = false, modifiedUtc = now))
        }
        changes.recorded(EntityType.SPACE_CONFIG, id)
    }

    // ------------------------------------------------------------------------------------------- tasks

    /** A new task in the Space: the task plus a link to the Space's tag (and a category tag). Nothing is duplicated. */
    suspend fun addTask(spaceId: String, rawTitle: String, dueDate: LocalDate? = null, categoryKey: String? = null, categoryLabel: String? = null): TaskEntity {
        val config = writable(spaceId)
        val task = todo.addTask(rawTitle, dueDate = dueDate)
        tags.setTag(TagRules.TASK, listOf(task.id), config.tagId, true)
        if (categoryKey != null) setCategory(spaceId, task.id, categoryKey, categoryLabel ?: categoryKey)
        return task
    }

    /** An existing task joins the Space (one more link; the task stays where it is). */
    suspend fun addExisting(spaceId: String, taskId: String) {
        val config = writable(spaceId)
        db.tasks().get(taskId)?.takeIf { it.deletedUtc == null } ?: throw SpaceException("This task no longer exists.")
        tags.setTag(TagRules.TASK, listOf(taskId), config.tagId, true)
    }

    /** Takes the task out of the Space: its links to the Space's tags are unassigned; the task itself is untouched. */
    suspend fun removeTask(spaceId: String, taskId: String) {
        val config = writable(spaceId)
        val assigned = db.tags().assigned().filter { it.objectType == TagRules.TASK && it.objectRef == taskId }.map { it.tagId }.toSet()
        (listOf(config.tagId) + SpaceCategoryRef.parse(config.categoriesJson).map { it.tagId }).filter { it in assigned }
            .forEach { tags.setTag(TagRules.TASK, listOf(taskId), it, false) }
    }

    /** Puts the task in one category of the Space (creating the category's tag the first time it is used). */
    suspend fun setCategory(spaceId: String, taskId: String, key: String, label: String) {
        val config = writable(spaceId)
        val template = templateOf(config)
        if (key !in template.categories && !key.startsWith("custom_")) throw SpaceException("This Space has no such category.")
        val categories = SpaceCategoryRef.parse(config.categoriesJson)
        val tagId = categories.firstOrNull { it.key == key }?.tagId?.takeIf { db.tags().get(it)?.deletedUtc == null && db.tags().get(it) != null } ?: run {
            if (categories.size >= MAX_CATEGORIES) throw SpaceException("A Space can have at most $MAX_CATEGORIES categories.")
            val used = (categories.map { it.tagId } + config.tagId).toSet()
            var tag = tags.findOrCreate("${label}")
            var n = 2
            while (tag.id in used || spaces.configs().any { it.tagId == tag.id }) { tag = tags.findOrCreate("$label $n"); n++ }
            update(spaceId) { it.copy(categoriesJson = SpaceCategoryRef.encode(categories.filter { c -> c.key != key } + SpaceCategoryRef(key, tag.id))) }
            tag.id
        }
        // One category per task within this Space.
        val others = categories.filter { it.key != key }.map { it.tagId }.toSet()
        db.tags().assigned().filter { it.objectType == TagRules.TASK && it.objectRef == taskId && it.tagId in others }
            .forEach { tags.setTag(TagRules.TASK, listOf(taskId), it.tagId, false) }
        tags.setTag(TagRules.TASK, listOf(taskId), tagId, true)
        // A category is part of the Space: the task joins the Space too.
        tags.setTag(TagRules.TASK, listOf(taskId), config.tagId, true)
    }

    // ------------------------------------------------------------------------------------------- items

    /** A goal, milestone, routine, metric, measurement or reflection, if the Space's template allows that type. */
    suspend fun addItem(
        spaceId: String, itemType: String, title: String, body: String? = null, year: Int? = null, quarter: Int? = null, month: Int? = null,
        taskIds: List<String> = emptyList(), parentId: String? = null, categoryKey: String? = null, date: LocalDate? = null,
    ): SpaceItemEntity {
        val config = writable(spaceId)
        val template = templateOf(config)
        if (itemType !in template.itemTypes) throw SpaceException("This Space has no such entries.")
        val clean = title.trim()
        if (clean.isEmpty() && itemType != SpaceItemType.REFLECTION && itemType != SpaceItemType.MEASUREMENT) throw SpaceException("Enter a title.")
        if (clean.length > MAX_TITLE) throw SpaceException("Titles can be at most $MAX_TITLE characters.")
        if ((body?.length ?: 0) > MAX_BODY) throw SpaceException("Notes can be at most $MAX_BODY characters.")
        if (quarter != null && month != null) throw SpaceException("Choose a quarter or a month, not both.")
        val present = taskIds.filter { db.tasks().get(it)?.deletedUtc == null && db.tasks().get(it) != null }.distinct().take(MAX_TASKS)
        if (itemType == SpaceItemType.ROUTINE && present.size != 1) throw SpaceException("A routine marks one repeating task.")
        val now = time.now()
        val item = SpaceItemEntity(
            id = Ids.newId(), spaceId = spaceId, itemType = itemType, title = clean, body = body?.takeIf { itemType == SpaceItemType.REFLECTION },
            parentId = parentId, taskIdsJson = SpaceRules.encodeTaskIds(present), categoryKey = categoryKey,
            periodYear = year, periodQuarter = quarter?.takeIf { year != null }, periodMonth = month?.takeIf { year != null },
            date = date?.toString(), createdUtc = now, modifiedUtc = now,
        )
        spaces.putItem(item)
        changes.recorded(EntityType.SPACE_ITEM, item.id)
        return item
    }

    /** Marks a goal or milestone achieved (or not). The person decides; nothing is inferred. */
    suspend fun setAchieved(itemId: String, achieved: Boolean) {
        val item = spaces.item(itemId)?.takeIf { it.deletedUtc == null } ?: return
        if ((item.achievedUtc != null) == achieved) return
        val now = time.now()
        spaces.putItem(item.copy(achievedUtc = if (achieved) now else null, modifiedUtc = now))
        changes.recorded(EntityType.SPACE_ITEM, itemId)
    }

    /** Deletes the item, with its milestones or measurements (the cloud deletes those itself). */
    suspend fun deleteItem(itemId: String) {
        val item = spaces.item(itemId)?.takeIf { it.deletedUtc == null } ?: return
        val now = time.now()
        db.withTransaction {
            spaces.itemsOf(item.spaceId).filter { it.parentId == itemId }.forEach { spaces.putItem(it.copy(deletedUtc = now, modifiedUtc = now)) }
            spaces.putItem(item.copy(deletedUtc = now, modifiedUtc = now))
        }
        changes.recorded(EntityType.SPACE_ITEM, itemId)
    }

    /**
     * My Year carry-over, called only after the person approved the list: each item continues as a new item of
     * [toYear] with carriedFromId; the earlier item stays unchanged as history. Linked tasks are linked, not copied.
     */
    suspend fun carryOver(itemIds: List<String>, toYear: Int): List<SpaceItemEntity> {
        val now = time.now()
        val sources = itemIds.mapNotNull { spaces.item(it)?.takeIf { i -> i.deletedUtc == null } }
        val newIds = sources.associate { it.id to Ids.newId() }
        val created = db.withTransaction {
            sources.map { s ->
                val present = SpaceRules.taskIds(s).filter { db.tasks().get(it)?.deletedUtc == null && db.tasks().get(it) != null }
                SpaceItemEntity(
                    id = newIds.getValue(s.id), spaceId = s.spaceId, itemType = s.itemType, title = s.title, parentId = s.parentId?.let { newIds[it] ?: it },
                    taskIdsJson = SpaceRules.encodeTaskIds(present), categoryKey = s.categoryKey, periodYear = toYear,
                    periodQuarter = s.periodQuarter, periodMonth = s.periodMonth, carriedFromId = s.id, createdUtc = now, modifiedUtc = now,
                ).also { spaces.putItem(it) }
            }
        }
        // Goals before their milestones, so the cloud sees each parent first.
        created.sortedBy { if (it.itemType == SpaceItemType.GOAL) 0 else 1 }.forEach { changes.recorded(EntityType.SPACE_ITEM, it.id) }
        return created
    }

    // ------------------------------------------------------------------------------------------- export

    /**
     * The Space as a JSON document for its owner (BL-094: rename, archive, export and delete): its configuration, its
     * tasks (each once, as on the wire) and its entries. Written only to a file the person picks; never shared.
     */
    suspend fun export(id: String): String {
        val config = spaces.config(id)?.takeIf { it.deletedUtc == null } ?: throw SpaceException("This Space no longer exists.")
        val links = db.tags().assigned()
        val tasks = SpaceRules.members(config, db.tasks().all(), links).sortedBy { it.createdUtc }
        val items = spaces.itemsOf(id).sortedBy { it.createdUtc }
        return kotlinx.serialization.json.buildJsonObject {
            put("format", kotlinx.serialization.json.JsonPrimitive("todelora-space-export-v1"))
            put("exportedUtc", kotlinx.serialization.json.JsonPrimitive(time.now().toString()))
            put("space", WireMapper.spaceConfig(config))
            put("tasks", kotlinx.serialization.json.JsonArray(tasks.map { WireMapper.task(it) }))
            put("items", kotlinx.serialization.json.JsonArray(items.map { WireMapper.spaceItem(it) }))
        }.toString()
    }

    companion object {
        const val READ_ONLY = "This Space can't be changed on this device. Update Todelora to edit it."
        const val STATE_ACTIVE = "active"
        const val STATE_ARCHIVED = "archived"
        const val MAX_CATEGORIES = 20
        const val MAX_TITLE = 200
        const val MAX_BODY = 10_000
        const val MAX_TASKS = 50
    }
}
