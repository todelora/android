package com.alondra1.app.data.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant

/**
 * The original local edit times of one queued task change (BL-098 automatic conflict resolution), kept in the outbox
 * row next to it. [at] is the latest edit, [fields] the time each field (`title`) or collection item (`subtasks/<id>`)
 * last changed here, [snapshot] the task as it was at that edit, so the next edit can tell what it changed.
 *
 * Times are this device's clock corrected by the heartbeat's server offset, taken once when the edit is recorded:
 * a retry or a later edit of other fields never moves them (strategy ADAPTIVE_SYNC "preserve original edit timestamps
 * on retries and outbox composition").
 */
data class EditStamps(val at: Long, val fields: Map<String, Long>, val snapshot: JsonObject?) {
    fun encode(): String = buildJsonObject {
        put("at", at)
        put("f", buildJsonObject { fields.toSortedMap().forEach { (k, v) -> put(k, v) } })
        snapshot?.let { put("s", it) }
    }.toString()

    companion object {
        /** Task collections merged per item id by the server. */
        val COLLECTIONS = setOf("subtasks", "reminders", "attachments")
        /** The server accepts at most this many field_edited_at entries. */
        const val MAX_KEYS = 1000

        fun decode(raw: String?): EditStamps? {
            if (raw.isNullOrBlank()) return null
            val o = runCatching { WireMapper.json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
            val at = (o["at"] as? JsonPrimitive)?.longOrNull ?: return null
            val f = (o["f"] as? JsonObject).orEmpty().mapNotNull { (k, v) -> (v as? JsonPrimitive)?.longOrNull?.let { k to it } }.toMap()
            return EditStamps(at, f, o["s"] as? JsonObject)
        }

        /**
         * Composes the stamps after an edit made at [now]: the keys that differ from the previous state (the last
         * stamped snapshot, else the server copy [base]) take [now]; every other key keeps its earlier time. With
         * nothing to compare against (a create), the edit time alone stands for all fields.
         */
        fun next(previous: EditStamps?, base: JsonObject?, current: JsonObject, now: Long): EditStamps {
            val before = previous?.snapshot ?: base
            val changed = if (before == null) emptySet() else changedKeys(before, current)
            return when {
                previous == null -> EditStamps(now, changed.associateWith { now }, current)
                changed.isEmpty() -> previous.copy(snapshot = current) // re-queued without an edit: times stay
                else -> EditStamps(now, previous.fields + changed.associateWith { now }, current)
            }
        }

        /** Top-level fields that differ, and per collection the item keys (`subtasks/<id>`) added, removed or changed. */
        fun changedKeys(before: JsonObject, after: JsonObject): Set<String> {
            val out = sortedSetOf<String>()
            for (key in before.keys + after.keys) {
                if (key in COLLECTIONS) out += changedItems(key, before[key], after[key])
                else if (!same(before[key], after[key])) out += key
            }
            return out
        }

        private fun changedItems(field: String, before: JsonElement?, after: JsonElement?): Set<String> {
            val b = items(before); val a = items(after)
            if (b == null || a == null) return if (same(before, after)) emptySet() else setOf(field)
            return (b.keys + a.keys).filter { !same(b[it], a[it]) }.map { "$field/$it" }.toSet()
        }

        /** Items by id; null when an item has no id (then the whole collection counts as one field). */
        private fun items(e: JsonElement?): Map<String, JsonElement>? {
            if (e == null || e is JsonNull) return emptyMap()
            val array = e as? JsonArray ?: return null
            val out = LinkedHashMap<String, JsonElement>()
            for (item in array) {
                val id = ((item as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull ?: return null
                out[id] = item
            }
            return out
        }

        /** Equal as task data: absent, null and an empty list are the same "nothing"; 1 and 1.0 are the same number. */
        fun same(x: JsonElement?, y: JsonElement?): Boolean {
            fun empty(e: JsonElement?) = e == null || e is JsonNull || (e is JsonArray && e.isEmpty())
            if (empty(x) && empty(y)) return true
            if (x is JsonPrimitive && y is JsonPrimitive && !x.isString && !y.isString) {
                val a = x.content.toDoubleOrNull(); val b = y.content.toDoubleOrNull()
                if (a != null && b != null) return a == b
            }
            return x == y
        }
    }
}

/** What an automatic-resolution task mutation carries besides its action. */
data class AutoTimes(val editedAt: Instant, val fieldEditedAt: Map<String, Instant>)

object AutoMutation {
    /**
     * The merge patch of an auto task patch: only the fields that differ from the server copy [base] (removed fields as
     * null); a changed collection goes whole, as the full array. Unchanged fields are left out, so a field this device
     * never touched cannot overwrite a newer edit made elsewhere.
     */
    fun changes(base: JsonObject?, local: JsonObject): JsonObject {
        if (base == null) return local
        val out = LinkedHashMap<String, JsonElement>()
        for (key in local.keys) if (!EditStamps.same(base[key], local[key])) out[key] = local[key]!!
        for (key in base.keys) if (key !in local && !EditStamps.same(base[key], null)) out[key] = JsonNull
        return JsonObject(out)
    }

    /**
     * Edit times for the patch [changes] (or a create when [base] is null). Sent keys take their stamped time; the
     * items of a sent collection that did not change here are dated by the server copy's own modification time, which
     * they cannot be newer than, so they never win over a concurrent edit of that item. [fallback] dates an entry queued
     * before stamps existed (the time it was queued).
     */
    fun times(stamps: EditStamps?, base: JsonObject?, local: JsonObject, changes: JsonObject, fallback: Long): AutoTimes {
        val at = Instant.ofEpochMilli(stamps?.at ?: fallback)
        val fields = sortedMapOf<String, Instant>()
        if (base != null && stamps != null) {
            val baseTime = (base["modifiedUtc"] as? JsonPrimitive)?.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() }
            for (key in changes.keys) {
                if (key in EditStamps.COLLECTIONS) {
                    val before = itemsById(base[key]); val after = itemsById(local[key])
                    for ((id, item) in after) {
                        val k = "$key/$id"
                        when {
                            stamps.fields[k] != null -> fields[k] = Instant.ofEpochMilli(stamps.fields[k]!!)
                            before[id] != null && EditStamps.same(before[id], item) && baseTime != null && baseTime.isBefore(at) -> fields[k] = baseTime
                        }
                    }
                    stamps.fields[key]?.let { fields[key] = Instant.ofEpochMilli(it) }
                } else stamps.fields[key]?.let { fields[key] = Instant.ofEpochMilli(it) }
            }
        }
        return AutoTimes(at, if (fields.size > EditStamps.MAX_KEYS) fields.entries.take(EditStamps.MAX_KEYS).associate { it.key to it.value } else fields)
    }

    private fun itemsById(e: JsonElement?): Map<String, JsonElement> = (e as? JsonArray).orEmpty().mapNotNull { item ->
        ((item as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull?.let { it to item }
    }.toMap()
}
