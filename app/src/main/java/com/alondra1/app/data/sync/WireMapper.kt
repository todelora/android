package com.alondra1.app.data.sync

import com.alondra1.app.data.local.EventEntity
import com.alondra1.app.data.local.NoteEntity
import com.alondra1.app.data.local.TaskEntity
import com.alondra1.app.data.local.TaskListEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Converts local records to the shared wire formats (contract/schemas: todo-v1, notes-v1, calendar-v1) and back.
 *
 * Outgoing objects start from the last server copy ([TaskEntity.remoteJson]) so fields this app does not edit
 * (unknown fields, unknown keys inside steps and attachments) are sent back unchanged instead of being erased.
 */
object WireMapper {
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private fun base(remoteJson: String?): MutableMap<String, JsonElement> =
        remoteJson?.let { runCatching { json.parseToJsonElement(it).jsonObject.toMutableMap() }.getOrNull() } ?: mutableMapOf()

    private fun MutableMap<String, JsonElement>.putOrRemove(key: String, value: String?) {
        if (value == null) remove(key) else this[key] = JsonPrimitive(value)
    }

    private fun utc(instant: Instant): String = DateTimeFormatter.ISO_INSTANT.format(instant)

    /** Seconds always included: the contract's local date-time pattern requires them. */
    private fun localDateTime(value: LocalDateTime) = value.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))
    private fun localTime(value: LocalTime) = value.format(DateTimeFormatter.ofPattern("HH:mm:ss"))

    fun reminderId(taskId: String) = (taskId + "-r").take(64)

    fun task(t: TaskEntity): JsonObject {
        val m = base(t.remoteJson)
        m["id"] = JsonPrimitive(t.id)
        m["listId"] = JsonPrimitive(t.listId)
        m["title"] = JsonPrimitive(t.title)
        m["notes"] = JsonPrimitive(t.notes)
        m["completed"] = JsonPrimitive(t.completed)
        m["important"] = JsonPrimitive(t.important)
        m["position"] = JsonPrimitive(t.position)
        m["createdUtc"] = JsonPrimitive(utc(t.createdUtc))
        m["modifiedUtc"] = JsonPrimitive(utc(t.modifiedUtc))
        m.putOrRemove("completedUtc", t.completedUtc?.let(::utc))
        m.putOrRemove("dueDate", t.dueDate?.toString())
        m.putOrRemove("dueTime", t.dueTime?.let(::localTime))
        m.putOrRemove("myDayDate", t.myDayDate?.toString())
        m.putOrRemove("startDate", t.startDate?.toString())
        val rule = t.recurrenceJson?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
        if (rule != null) m["recurrence"] = rule else m.remove("recurrence")
        m["subtasks"] = json.parseToJsonElement(t.stepsJson)
        // Reminder definitions only (id, at): delivery state is per device and never synced.
        m["reminders"] = buildJsonArray { (json.parseToJsonElement(t.remindersJson) as? JsonArray).orEmpty().forEach { add(stripReminderState(it)) } }
        // Metadata only; entries keep keys other clients wrote (Windows' relativePath). Bytes go to /v1/task-files.
        m["attachments"] = JsonArray(com.alondra1.app.domain.TaskAttachments.array(t.attachmentsJson))
        return JsonObject(m)
    }

    fun group(g: com.alondra1.app.data.local.ListGroupEntity): JsonObject {
        val m = base(g.remoteJson)
        m["id"] = JsonPrimitive(g.id)
        m["name"] = JsonPrimitive(g.name)
        m["position"] = JsonPrimitive(g.position)
        m.remove("collapsed") // device-local presentation preference
        return JsonObject(m)
    }

    fun groupFrom(o: JsonObject, version: Long, local: com.alondra1.app.data.local.ListGroupEntity?): com.alondra1.app.data.local.ListGroupEntity =
        com.alondra1.app.data.local.ListGroupEntity(
            id = o.str("id")!!, name = o.str("name").orEmpty().ifBlank { "Group" },
            position = (o["position"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
            collapsed = local?.collapsed ?: false,
            createdUtc = local?.createdUtc ?: Instant.now(), modifiedUtc = Instant.now(),
            serverVersion = version, remoteJson = o.toString(),
        )

    /** A completion record for append_completion (contract CompletionRecord). */
    fun completion(c: com.alondra1.app.data.local.CompletionRecordEntity): JsonObject = buildJsonObject {
        put("id", c.id); put("taskId", c.taskId); put("title", c.title); put("listId", c.listId)
        put("completedUtc", utc(c.completedUtc))
        c.occurrenceDate?.let { put("occurrenceDate", it.toString()) }
    }

    fun completionFrom(o: JsonObject): com.alondra1.app.data.local.CompletionRecordEntity? {
        val id = o.str("id") ?: return null
        return com.alondra1.app.data.local.CompletionRecordEntity(
            id = id, taskId = o.str("taskId") ?: return null, title = o.str("title").orEmpty(), listId = o.str("listId").orEmpty(),
            completedUtc = instant(o.str("completedUtc")) ?: return null, occurrenceDate = o.str("occurrenceDate")?.let(LocalDate::parse), sent = true,
        )
    }

    /** Reminder delivery state is per device and never synced. */
    private fun stripReminderState(e: JsonElement): JsonElement =
        JsonObject(e.jsonObject.filterKeys { it == "id" || it == "at" })

    fun list(l: TaskListEntity): JsonObject {
        val m = base(l.remoteJson)
        m["id"] = JsonPrimitive(l.id)
        m["name"] = JsonPrimitive(l.name)
        m["position"] = JsonPrimitive(l.position)
        m["isDefault"] = JsonPrimitive(l.isDefault)
        m["createdUtc"] = JsonPrimitive(utc(l.createdUtc))
        m.putOrRemove("color", l.color)
        m.putOrRemove("groupId", l.groupId)
        return JsonObject(m)
    }

    /** notes-v1 with the rich fields (doc, folder, favorite, archive/trash, pictures, links). */
    fun note(n: NoteEntity): JsonObject {
        val m = base(n.remoteJson)
        m["id"] = JsonPrimitive(n.id); m["title"] = JsonPrimitive(n.title); m["body"] = JsonPrimitive(n.body); m["pinned"] = JsonPrimitive(n.pinned)
        m["favorite"] = JsonPrimitive(n.favorite)
        val doc = n.docJson?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
        if (doc != null) m["doc"] = doc else m.remove("doc")
        m.putOrRemove("folderId", n.folderId)
        m.putOrRemove("archivedUtc", n.archivedUtc?.let(::utc))
        m.putOrRemove("trashedUtc", n.trashedUtc?.let(::utc))
        m["assets"] = json.parseToJsonElement(n.assetsJson)
        m["links"] = json.parseToJsonElement(n.linksJson)
        m["createdUtc"] = JsonPrimitive(utc(n.createdUtc)); m["modifiedUtc"] = JsonPrimitive(utc(n.modifiedUtc))
        return JsonObject(m)
    }

    fun folder(f: com.alondra1.app.data.local.NoteFolderEntity): JsonObject {
        val m = base(f.remoteJson)
        m["id"] = JsonPrimitive(f.id); m["name"] = JsonPrimitive(f.name); m["position"] = JsonPrimitive(f.position)
        m.putOrRemove("parentId", f.parentId)
        m["createdUtc"] = JsonPrimitive(utc(f.createdUtc)); m["modifiedUtc"] = JsonPrimitive(utc(f.modifiedUtc))
        return JsonObject(m)
    }

    fun folderFrom(o: JsonObject, version: Long): com.alondra1.app.data.local.NoteFolderEntity = com.alondra1.app.data.local.NoteFolderEntity(
        id = o.str("id")!!, parentId = o.str("parentId"), name = o.str("name").orEmpty().ifEmpty { "Folder" },
        position = (o["position"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
        createdUtc = instant(o.str("createdUtc")) ?: Instant.now(), modifiedUtc = instant(o.str("modifiedUtc")) ?: Instant.now(),
        serverVersion = version, remoteJson = o.toString(),
    )

    fun tag(t: com.alondra1.app.data.local.TagEntity): JsonObject {
        val m = base(t.remoteJson)
        m["id"] = JsonPrimitive(t.id); m["name"] = JsonPrimitive(t.name)
        m["color"] = t.color?.let(::JsonPrimitive) ?: JsonNull
        m["createdUtc"] = JsonPrimitive(utc(t.createdUtc)); m["modifiedUtc"] = JsonPrimitive(utc(t.modifiedUtc))
        return JsonObject(m)
    }

    fun tagFrom(o: JsonObject, version: Long): com.alondra1.app.data.local.TagEntity {
        val name = o.str("name").orEmpty().ifBlank { "Tag" }
        return com.alondra1.app.data.local.TagEntity(
            id = o.str("id")!!, name = name, nameKey = com.alondra1.app.domain.TagRules.nameKey(name),
            color = o.str("color")?.takeIf { it in com.alondra1.app.domain.TagRules.COLORS },
            createdUtc = instant(o.str("createdUtc")) ?: Instant.now(), modifiedUtc = instant(o.str("modifiedUtc")) ?: Instant.now(),
            serverVersion = version, remoteJson = o.toString(),
        )
    }

    fun tagLink(l: com.alondra1.app.data.local.TagLinkEntity): JsonObject {
        val m = base(l.remoteJson)
        m["id"] = JsonPrimitive(l.id); m["tagId"] = JsonPrimitive(l.tagId)
        m["objectType"] = JsonPrimitive(l.objectType); m["objectRef"] = JsonPrimitive(l.objectRef)
        m["removed"] = JsonPrimitive(l.removed)
        m["createdUtc"] = JsonPrimitive(utc(l.createdUtc)); m["modifiedUtc"] = JsonPrimitive(utc(l.modifiedUtc))
        return JsonObject(m)
    }

    fun tagLinkFrom(o: JsonObject, version: Long): com.alondra1.app.data.local.TagLinkEntity = com.alondra1.app.data.local.TagLinkEntity(
        id = o.str("id")!!, tagId = o.str("tagId").orEmpty(), objectType = o.str("objectType").orEmpty(), objectRef = o.str("objectRef").orEmpty(),
        removed = o.bool("removed"),
        createdUtc = instant(o.str("createdUtc")) ?: Instant.now(), modifiedUtc = instant(o.str("modifiedUtc")) ?: Instant.now(),
        serverVersion = version, remoteJson = o.toString(),
    )

    /** A Space configuration (contract space-configs-v1). `kind` is set by the server and kept from its copy. */
    fun spaceConfig(c: com.alondra1.app.data.local.SpaceConfigEntity): JsonObject {
        val m = base(c.remoteJson)
        m["id"] = JsonPrimitive(c.id)
        // A Private Space (BL-094) keeps the cloud's template, kind and mapping tag: this app never changes them.
        val private = com.alondra1.app.domain.SpaceTemplates.isPrivate(c)
        if (!private || m["template"] == null) m["template"] = JsonPrimitive(c.template)
        if (!private || m["tagId"] == null) m["tagId"] = JsonPrimitive(c.tagId)
        if (private) m["kind"] = JsonPrimitive(com.alondra1.app.domain.SpaceTemplates.KIND_PRIVATE)
        m.putOrRemove("name", c.name)
        m["categories"] = runCatching { json.parseToJsonElement(c.categoriesJson) as JsonArray }.getOrNull() ?: JsonArray(emptyList())
        m["state"] = JsonPrimitive(c.state); m["pinned"] = JsonPrimitive(c.pinned); m["position"] = JsonPrimitive(c.position)
        m["showProgress"] = JsonPrimitive(c.showProgress)
        m.putOrRemove("onboardingCompletedUtc", c.onboardingCompletedUtc?.let(::utc))
        m["createdUtc"] = JsonPrimitive(utc(c.createdUtc)); m["modifiedUtc"] = JsonPrimitive(utc(c.modifiedUtc))
        return JsonObject(m)
    }

    fun spaceConfigFrom(o: JsonObject, version: Long): com.alondra1.app.data.local.SpaceConfigEntity = com.alondra1.app.data.local.SpaceConfigEntity(
        id = o.str("id")!!, template = o.str("template").orEmpty(), kind = o.str("kind"), name = o.str("name"), tagId = o.str("tagId").orEmpty(),
        categoriesJson = (o["categories"] as? JsonArray)?.toString() ?: "[]",
        state = o.str("state") ?: "active", pinned = o.bool("pinned"), position = (o["position"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
        showProgress = o.bool("showProgress"), onboardingCompletedUtc = instant(o.str("onboardingCompletedUtc")),
        createdUtc = instant(o.str("createdUtc")) ?: Instant.now(), modifiedUtc = instant(o.str("modifiedUtc")) ?: Instant.now(),
        serverVersion = version, remoteJson = o.toString(),
    )

    /** A Space item (contract space-items-v1). Fields this app does not edit stay as the server sent them. */
    fun spaceItem(i: com.alondra1.app.data.local.SpaceItemEntity): JsonObject {
        val m = base(i.remoteJson)
        m["id"] = JsonPrimitive(i.id); m["spaceId"] = JsonPrimitive(i.spaceId); m["itemType"] = JsonPrimitive(i.itemType)
        m["title"] = JsonPrimitive(i.title)
        m.putOrRemove("body", i.body); m.putOrRemove("parentId", i.parentId); m.putOrRemove("categoryKey", i.categoryKey)
        m["taskIds"] = runCatching { json.parseToJsonElement(i.taskIdsJson) as JsonArray }.getOrNull() ?: JsonArray(emptyList())
        if (i.periodYear != null) m["period"] = buildJsonObject {
            put("year", i.periodYear); i.periodQuarter?.let { put("quarter", it) }; i.periodMonth?.let { put("month", it) }
        } else m.remove("period")
        m.putOrRemove("date", i.date); m.putOrRemove("achievedUtc", i.achievedUtc?.let(::utc)); m.putOrRemove("unit", i.unit)
        if (i.target != null) m["target"] = JsonPrimitive(i.target) else m.remove("target")
        if (i.value != null) m["value"] = JsonPrimitive(i.value) else m.remove("value")
        m["trackConsistency"] = JsonPrimitive(i.trackConsistency)
        m.putOrRemove("carriedFromId", i.carriedFromId)
        m["source"] = buildJsonObject { put("kind", i.sourceKind); i.sourceRef?.let { put("ref", it) } }
        m["createdUtc"] = JsonPrimitive(utc(i.createdUtc)); m["modifiedUtc"] = JsonPrimitive(utc(i.modifiedUtc))
        return JsonObject(m)
    }

    fun spaceItemFrom(o: JsonObject, version: Long): com.alondra1.app.data.local.SpaceItemEntity {
        val period = o["period"] as? JsonObject
        val source = o["source"] as? JsonObject
        return com.alondra1.app.data.local.SpaceItemEntity(
            id = o.str("id")!!, spaceId = o.str("spaceId").orEmpty(), itemType = o.str("itemType").orEmpty(), title = o.str("title").orEmpty(),
            body = o.str("body"), parentId = o.str("parentId"), taskIdsJson = (o["taskIds"] as? JsonArray)?.toString() ?: "[]",
            categoryKey = o.str("categoryKey"),
            periodYear = (period?.get("year") as? JsonPrimitive)?.intOrNull, periodQuarter = (period?.get("quarter") as? JsonPrimitive)?.intOrNull,
            periodMonth = (period?.get("month") as? JsonPrimitive)?.intOrNull,
            date = o.str("date"), achievedUtc = instant(o.str("achievedUtc")), unit = o.str("unit"),
            target = (o["target"] as? JsonPrimitive)?.doubleOrNull, value = (o["value"] as? JsonPrimitive)?.doubleOrNull,
            trackConsistency = o.bool("trackConsistency"), carriedFromId = o.str("carriedFromId"),
            sourceKind = source?.str("kind") ?: "manual", sourceRef = source?.str("ref"),
            createdUtc = instant(o.str("createdUtc")) ?: Instant.now(), modifiedUtc = instant(o.str("modifiedUtc")) ?: Instant.now(),
            serverVersion = version, remoteJson = o.toString(),
        )
    }

    fun event(e: EventEntity): JsonObject = buildJsonObject {
        put("id", e.id); put("title", e.title); put("description", e.description); put("allDay", e.allDay)
        if (e.allDay) {
            put("startDate", e.startDate.toString()); put("endDate", (e.endDate ?: e.startDate).toString())
        } else {
            put("startUtc", utc(e.startUtc!!)); put("endUtc", utc(e.endUtc ?: e.startUtc))
        }
        put("timeZone", e.timeZoneId)
        e.reminderMinutes?.let { put("reminderMinutes", it) }
        put("createdUtc", utc(e.createdUtc)); put("modifiedUtc", utc(e.modifiedUtc))
    }

    // ------------------------------------------------------------------------------------------------ incoming

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
    private fun instant(value: String?): Instant? = value?.let { runCatching { java.time.OffsetDateTime.parse(it).toInstant() }.getOrNull() }

    fun taskFrom(o: JsonObject, version: Long, local: TaskEntity?): TaskEntity {
        val now = Instant.now()
        return TaskEntity(
            id = o.str("id")!!,
            listId = o.str("listId")!!,
            title = o.str("title").orEmpty(),
            notes = o.str("notes").orEmpty(),
            completed = o.bool("completed"),
            important = o.bool("important"),
            position = (o["position"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
            createdUtc = instant(o.str("createdUtc")) ?: local?.createdUtc ?: now,
            modifiedUtc = instant(o.str("modifiedUtc")) ?: now,
            completedUtc = instant(o.str("completedUtc")),
            dueDate = o.str("dueDate")?.let(LocalDate::parse),
            dueTime = o.str("dueTime")?.let { LocalTime.parse(it) },
            myDayDate = o.str("myDayDate")?.let(LocalDate::parse),
            reminderAt = null,
            startDate = o.str("startDate")?.let(LocalDate::parse),
            recurrenceJson = (o["recurrence"] as? JsonObject)?.toString(),
            stepsJson = (o["subtasks"] as? JsonArray)?.toString() ?: "[]",
            remindersJson = (o["reminders"] as? JsonArray)?.let { a -> JsonArray(a.map(::stripReminderState)).toString() } ?: "[]",
            attachmentsJson = (o["attachments"] as? JsonArray)?.toString() ?: "[]",
            sourceNoteId = local?.sourceNoteId,
            deletedUtc = null,
            remoteJson = o.toString(),
            serverVersion = version,
        )
    }

    fun listFrom(o: JsonObject, version: Long, local: TaskListEntity?): TaskListEntity = TaskListEntity(
        id = o.str("id")!!,
        name = o.str("name").orEmpty().ifBlank { "List" },
        color = o.str("color"),
        position = (o["position"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
        isDefault = o.bool("isDefault"),
        groupId = o.str("groupId"),
        createdUtc = instant(o.str("createdUtc")) ?: local?.createdUtc ?: Instant.now(),
        modifiedUtc = Instant.now(),
        deletedUtc = null,
        remoteJson = o.toString(),
        serverVersion = version,
    )

    fun noteFrom(o: JsonObject, version: Long): NoteEntity = NoteEntity(
        id = o.str("id")!!, title = o.str("title").orEmpty(), body = o.str("body").orEmpty(), pinned = o.bool("pinned"),
        createdUtc = instant(o.str("createdUtc")) ?: Instant.now(), modifiedUtc = instant(o.str("modifiedUtc")) ?: Instant.now(),
        deletedUtc = null, serverVersion = version,
        docJson = (o["doc"] as? JsonObject)?.toString(), folderId = o.str("folderId"), favorite = o.bool("favorite"),
        archivedUtc = instant(o.str("archivedUtc")), trashedUtc = instant(o.str("trashedUtc")),
        assetsJson = (o["assets"] as? JsonArray)?.toString() ?: "[]", linksJson = (o["links"] as? JsonArray)?.toString() ?: "[]",
        remoteJson = o.toString(),
    )

    fun eventFrom(o: JsonObject, version: Long): EventEntity {
        val allDay = o.bool("allDay")
        return EventEntity(
            id = o.str("id")!!, title = o.str("title").orEmpty(), description = o.str("description").orEmpty(), allDay = allDay,
            startUtc = if (allDay) null else instant(o.str("startUtc")), endUtc = if (allDay) null else instant(o.str("endUtc")),
            startDate = if (allDay) o.str("startDate")?.let(LocalDate::parse) else null,
            endDate = if (allDay) o.str("endDate")?.let(LocalDate::parse) else null,
            timeZoneId = o.str("timeZone") ?: "UTC",
            reminderMinutes = (o["reminderMinutes"] as? JsonPrimitive)?.intOrNull,
            createdUtc = instant(o.str("createdUtc")) ?: Instant.now(), modifiedUtc = instant(o.str("modifiedUtc")) ?: Instant.now(),
            deletedUtc = null, serverVersion = version,
        )
    }

    fun isNull(e: JsonElement?) = e == null || e is JsonNull
}
