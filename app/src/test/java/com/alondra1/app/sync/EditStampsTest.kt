package com.alondra1.app.sync

import com.alondra1.app.data.sync.AutoMutation
import com.alondra1.app.data.sync.EditStamps
import com.alondra1.app.data.sync.WireMapper
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** Edit-time stamping and outbox composition for automatic task conflict resolution (BL-098; pure). */
class EditStampsTest {
    private fun obj(s: String): JsonObject = WireMapper.json.parseToJsonElement(s).jsonObject

    private val base = obj("""{"id":"t","title":"Pack","notes":"","important":false,"modifiedUtc":"2026-12-31T09:00:00Z",
        "subtasks":[{"id":"s1","title":"Socks","completed":false},{"id":"s2","title":"Hat","completed":false}],"reminders":[],"attachments":[]}""")

    private fun with(vararg pairs: Pair<String, String>): JsonObject {
        val m = base.toMutableMap()
        pairs.forEach { (k, v) -> m[k] = WireMapper.json.parseToJsonElement(v) }
        return JsonObject(m)
    }

    @Test fun anEditStampsOnlyTheFieldsItChanged() {
        val edited = with("title" to "\"Pack bags\"")
        val s = EditStamps.next(null, base, edited, 1000)
        assertEquals(1000L, s.at)
        assertEquals(mapOf("title" to 1000L), s.fields)
        assertEquals(edited, s.snapshot)
    }

    @Test fun collectionItemsAreStampedByStableId() {
        val edited = with("subtasks" to """[{"id":"s1","title":"Socks","completed":true},{"id":"s3","title":"Map","completed":false}]""")
        assertEquals(setOf("subtasks/s1", "subtasks/s2", "subtasks/s3"), EditStamps.changedKeys(base, edited))
        assertEquals(setOf("subtasks/s1", "subtasks/s2", "subtasks/s3"), EditStamps.next(null, base, edited, 5).fields.keys)
    }

    @Test fun coalescedEditsKeepEachFieldsOriginalTime() {
        val first = with("title" to "\"Pack bags\"")
        val s1 = EditStamps.next(null, base, first, 1000)
        val second = JsonObject(first + ("important" to WireMapper.json.parseToJsonElement("true")))
        val s2 = EditStamps.next(s1, base, second, 2000)
        assertEquals(2000L, s2.at)
        assertEquals("the title keeps its own edit time", mapOf("title" to 1000L, "important" to 2000L), s2.fields)
        val third = JsonObject(second + ("title" to WireMapper.json.parseToJsonElement("\"Pack two bags\"")))
        assertEquals(mapOf("title" to 3000L, "important" to 2000L), EditStamps.next(s2, base, third, 3000).fields)
    }

    @Test fun reQueueingWithoutAnEditKeepsTheTimes() {
        val edited = with("title" to "\"Pack bags\"")
        val s1 = EditStamps.next(null, base, edited, 1000)
        assertEquals(s1, EditStamps.next(s1, base, edited, 9000))
    }

    @Test fun stampsSurviveTheOutboxRow() {
        val s = EditStamps.next(null, base, with("title" to "\"x\""), 1234)
        assertEquals(s, EditStamps.decode(s.encode()))
        assertNull(EditStamps.decode("not json"))
        assertNull(EditStamps.decode(null))
    }

    @Test fun anAutoPatchCarriesOnlyChangedFieldsAndWholeCollections() {
        val local = JsonObject(with("title" to "\"Pack bags\"", "subtasks" to """[{"id":"s1","title":"Socks","completed":true},{"id":"s2","title":"Hat","completed":false}]""")
            .filterKeys { it != "reminders" })
        val changes = AutoMutation.changes(base, local)
        assertEquals(setOf("title", "subtasks"), changes.keys.filter { changes[it] !is JsonNull }.toSet())
        assertEquals("a collection goes whole", 2, (changes["subtasks"] as kotlinx.serialization.json.JsonArray).size)
        assertFalse("an unchanged field is not sent", "important" in changes)
        assertFalse("an empty list that disappeared is no change", "reminders" in changes)
        assertEquals("a create sends everything", local, AutoMutation.changes(null, local))
    }

    @Test fun autoTimesUseTheStampsAndDateUntouchedItemsByTheServerCopy() {
        val local = with("title" to "\"Pack bags\"", "subtasks" to """[{"id":"s1","title":"Socks","completed":true},{"id":"s2","title":"Hat","completed":false}]""")
        val t1 = Instant.parse("2026-12-31T10:00:00Z").toEpochMilli()
        val t2 = Instant.parse("2026-12-31T10:05:00Z").toEpochMilli()
        val s1 = EditStamps.next(null, base, with("title" to "\"Pack bags\""), t1)
        val s2 = EditStamps.next(s1, base, local, t2)
        val changes = AutoMutation.changes(base, local)
        val times = AutoMutation.times(s2, base, local, changes, fallback = 0)
        assertEquals(Instant.ofEpochMilli(t2), times.editedAt)
        assertEquals(Instant.ofEpochMilli(t1), times.fieldEditedAt["title"])
        assertEquals(Instant.ofEpochMilli(t2), times.fieldEditedAt["subtasks/s1"])
        assertEquals("an item not edited here is as old as the server copy", Instant.parse("2026-12-31T09:00:00Z"), times.fieldEditedAt["subtasks/s2"])
        assertEquals("the same answer on every retry", times, AutoMutation.times(s2, base, local, changes, fallback = 0))
    }

    @Test fun anEntryFromBeforeStampsUsesTheTimeItWasQueued() {
        val local = with("title" to "\"Pack bags\"")
        val times = AutoMutation.times(null, base, local, AutoMutation.changes(base, local), fallback = 777)
        assertEquals(Instant.ofEpochMilli(777), times.editedAt)
        assertTrue(times.fieldEditedAt.isEmpty())
    }
}
