package com.alondra1.app.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alondra1.app.TestSupport
import com.alondra1.app.data.sync.WireMapper
import com.alondra1.app.domain.SmartView
import com.alondra1.app.domain.SpaceException
import com.alondra1.app.domain.SpaceRules
import com.alondra1.app.domain.SpaceTemplates
import com.alondra1.app.domain.TaskRules
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Private Spaces on this device (BL-094, backend ADR 0011, runbook private-spaces §2): a `space_config` of kind private
 * arrives from the cloud only; the owner may rename, archive, pin, reorder, export and delete it, never create one or
 * change its template, kind or tag. Its tasks stay ordinary tasks, and its content is kept out of previews and
 * suggestions like Health.
 */
@RunWith(AndroidJUnit4::class)
class PrivateSpacesTest {
    private val c = TestSupport.container()
    private val id = "spp_0123456789abcdef0123456789abcdef"

    private fun resource(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()
    private val contract by lazy { WireMapper.json.parseToJsonElement(resource("schemas/private-spaces.openapi.json")).jsonObject }

    /** The Space as the cloud provisions it (pinned, active), with its mapping tag. */
    private fun provision(template: String = "todelora", name: String? = "Todelora", configId: String = id): String = runBlocking {
        val tag = c.tags.create(name ?: "Private")
        val json = """{"id":"$configId","template":"$template","kind":"private",${name?.let { "\"name\":\"$it\"," } ?: ""}"tagId":"${tag.id}","categories":[],""" +
            """"state":"active","pinned":true,"position":1,"showProgress":false,"createdUtc":"2026-12-31T10:00:00Z","modifiedUtc":"2026-12-31T10:00:00Z"}"""
        c.db.spaces().putConfig(WireMapper.spaceConfigFrom(WireMapper.json.parseToJsonElement(json).jsonObject, 1))
        configId
    }

    @Test fun theApprovedPrivateTemplatesAreTheContractsAndNeverInTheCatalogue() {
        val schema = contract["PrivateSpaceConfig"]!!.jsonObject["properties"]!!.jsonObject
        val templates = schema["template"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(templates, SpaceTemplates.privateTemplates.map { it.id })
        val keys = schema["categories"]!!.jsonObject["items"]!!.jsonObject["properties"]!!.jsonObject["key"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(keys, SpaceTemplates.privateTemplates.single().categories)
        assertTrue(SpaceTemplates.privateTemplates.all { it.private && it.sensitive && it.kind == "private" })
        assertTrue("not offered for enabling", SpaceTemplates.bundled.none { it.id == "todelora" || it.kind == "private" })
        assertTrue(SpaceTemplates.isPrivateId(id))
        assertFalse(SpaceTemplates.isPrivateId("spp_TODELORA"))
        assertFalse(SpaceTemplates.isPrivateId("sp_todelora"))
    }

    @Test fun everyPrivateCategoryKeyIsLocalizable() {
        val context = TestSupport.context()
        for (name in listOf("space_name_todelora", "space_about_todelora") + SpaceTemplates.privateTemplates.single().categories.map { "space_category_$it" }) {
            @Suppress("DiscouragedApi")
            assertTrue("missing string $name", context.resources.getIdentifier(name, "string", context.packageName) != 0)
        }
    }

    @Test fun aPrivateSpaceCanNeverBeCreatedHere() = runBlocking<Unit> {
        try { c.spaces.enable("todelora", "Todelora"); fail("enabled a private template") } catch (_: SpaceException) {}
        assertTrue(c.db.spaces().configs().isEmpty())
    }

    @Test fun theOwnerMayRenameArchiveRestorePinReorderAndDeleteButNeverChangeTemplateKindOrTag() = runBlocking<Unit> {
        provision()
        val before = c.spaces.config(id)!!
        assertEquals("todelora", SpaceTemplates.forConfig(before)!!.id)
        assertTrue("pinned as provisioned", before.pinned)

        c.spaces.rename(id, "  Launch  ")
        assertEquals("Launch", c.spaces.config(id)!!.name)
        val home = c.spaces.enable("home", "Home")
        c.spaces.movePinned(home.id, -1)
        assertEquals(listOf(home.id, id), c.db.spaces().configs().filter { it.pinned }.sortedBy { it.position }.map { it.id })
        c.spaces.setPinned(id, false)
        assertFalse(c.spaces.config(id)!!.pinned)
        c.spaces.archive(id)
        assertEquals("archived", c.spaces.config(id)!!.state)
        c.spaces.restore(id)
        c.spaces.config(id)!!.let { assertEquals("active", it.state); assertTrue("pinned again", it.pinned) }
        c.spaces.setCategory(id, c.spaces.addTask(id, "Ship Android").id, "production_readiness", "Production readiness")

        val after = c.spaces.config(id)!!
        assertEquals(before.template, after.template)
        assertEquals(before.kind, after.kind)
        assertEquals(before.tagId, after.tagId)
        // On the wire, too: the cloud's template, kind and tag, whatever the local row says.
        val wire = WireMapper.spaceConfig(after.copy(template = "my_life", tagId = "other"))
        assertEquals("todelora", wire["template"]!!.jsonPrimitive.content)
        assertEquals("private", wire["kind"]!!.jsonPrimitive.content)
        assertEquals(before.tagId, wire["tagId"]!!.jsonPrimitive.content)
        checkContract(WireMapper.spaceConfig(after))

        c.spaces.delete(id)
        assertNull(c.spaces.config(id))
        assertNotNull(c.db.spaces().config(id)!!.deletedUtc)
    }

    @Test fun itsTasksAreOrdinaryTasksCountedOnceInMyDayAndPlanned() = runBlocking<Unit> {
        provision()
        val task = c.spaces.addTask(id, "Review the launch checklist", dueDate = c.time.today())
        c.spaces.setCategory(id, task.id, "product_development", "Product and development")
        c.todo.setMyDay(task.id, true)
        val tasks = c.db.tasks().all()
        assertEquals(1, tasks.size)
        val counts = TaskRules.counts(tasks, c.time.zonedNow())
        assertEquals(1, counts[SmartView.MY_DAY])
        assertEquals(1, counts[SmartView.PLANNED])
        val dashboard = SpaceRules.dashboard(c.spaces.config(id)!!, SpaceTemplates.forConfig(c.spaces.config(id)!!), tasks, c.tags.links(), emptyList(), c.time.zonedNow())
        assertEquals(listOf(task.id), dashboard.tasks.map { it.id })
        assertEquals(0 to 1, dashboard.categories["product_development"])
    }

    @Test fun itsContentStaysOutOfPreviewsAndSuggestionsLikeHealth() = runBlocking<Unit> {
        provision()
        val secret = c.spaces.addTask(id, "Draft the pricing memo")
        val plain = c.todo.addTask("Buy milk")
        val configs = c.db.spaces().configs()
        assertTrue(SpaceRules.isSensitive(secret.id, configs, c.tags.links()))
        assertFalse(SpaceRules.isSensitive(plain.id, configs, c.tags.links()))
        // A task with only the Space's category tag (removed from the Space itself) is still kept private.
        c.spaces.setCategory(id, secret.id, "marketing_research", "Marketing and customer research")
        val mapping = c.spaces.config(id)!!.tagId
        c.tags.setTag(com.alondra1.app.domain.TagRules.TASK, listOf(secret.id), mapping, false)
        assertTrue(SpaceRules.isSensitive(secret.id, c.db.spaces().configs(), c.tags.links()))
    }

    @Test fun anUnknownPrivateTemplateIsReadableAndDeletableButNotEdited() = runBlocking<Unit> {
        val other = "spp_ffffffffffffffffffffffffffffffff"
        provision(template = "future_template", name = "Later", configId = other)
        val config = c.spaces.config(other)!!
        val template = SpaceTemplates.forConfig(config)!!
        assertTrue(template.readOnly)
        assertTrue("its content is private too", template.sensitive)
        for (change in listOf<suspend () -> Unit>({ c.spaces.rename(other, "x") }, { c.spaces.archive(other) }, { c.spaces.addTask(other, "x") },
            { c.spaces.setPinned(other, false) })) {
            try { change(); fail("changed a read-only Space") } catch (e: SpaceException) { assertEquals(com.alondra1.app.data.repository.SpaceRepository.READ_ONLY, e.message) }
        }
        assertEquals(config, c.spaces.config(other))
        assertTrue(c.spaces.export(other).contains(other))
        c.spaces.delete(other)
        assertNull(c.spaces.config(other))
    }

    @Test fun anExportHoldsTheSpaceItsTasksAndNothingElse() = runBlocking<Unit> {
        provision()
        val task = c.spaces.addTask(id, "Rotate the signing key")
        c.todo.addTask("Water the plants")
        val doc = WireMapper.json.parseToJsonElement(c.spaces.export(id)).jsonObject
        assertEquals("todelora-space-export-v1", doc["format"]!!.jsonPrimitive.content)
        assertEquals(id, doc["space"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(listOf(task.id), doc["tasks"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(0, doc["items"]!!.jsonArray.size)
    }

    /** The PrivateSpaceConfig of the OpenAPI (mirrored): required fields, known fields only, enums and patterns. */
    private fun checkContract(o: JsonObject) {
        val schema = contract["PrivateSpaceConfig"]!!.jsonObject
        val props = schema["properties"]!!.jsonObject
        (schema["required"] as JsonArray).map { it.jsonPrimitive.content }.forEach { assertTrue("$it required", it in o) }
        for ((key, value) in o) {
            val p = props[key]?.jsonObject ?: return fail("$key is not in PrivateSpaceConfig")
            (p["enum"] as? JsonArray)?.let { allowed -> assertTrue("$key = $value", value in allowed) }
            (p["pattern"] as? JsonPrimitive)?.contentOrNull?.let { assertTrue("$key = $value", Regex(it).containsMatchIn((value as JsonPrimitive).content)) }
        }
    }
}
