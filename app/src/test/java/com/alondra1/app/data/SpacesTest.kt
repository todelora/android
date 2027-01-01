package com.alondra1.app.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alondra1.app.TestSupport
import com.alondra1.app.data.local.SpaceItemEntity
import com.alondra1.app.data.sync.WireMapper
import com.alondra1.app.domain.SpaceException
import com.alondra1.app.domain.SpaceItemType
import com.alondra1.app.domain.SpaceRules
import com.alondra1.app.domain.SpaceTemplates
import com.alondra1.app.domain.TagException
import com.alondra1.app.domain.TagRules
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/** Todelora Spaces (BL-091, backend ADR 0010): templates, membership by tag, dashboards and the local rules. */
@RunWith(AndroidJUnit4::class)
class SpacesTest {
    private val c = TestSupport.container()
    private val today: LocalDate get() = c.time.today()

    private fun resource(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()

    @Test fun theBundledCatalogueIsTheContractFixtureWithTheSixFreeSpaces() {
        assertEquals("bundled unchanged", resource("space-templates-v1/space-templates-v1.json"), resource(SpaceTemplates.RESOURCE))
        assertEquals(setOf("my_life", "goals", "home", "health", "family", "my_year"), SpaceTemplates.bundled.map { it.id }.toSet())
        assertTrue(SpaceTemplates.bundled.all { it.kind == "free" })
        assertTrue(SpaceTemplates.byId("my_life")!!.pressureFree)
        assertTrue(SpaceTemplates.byId("health")!!.sensitive)
        assertEquals(listOf("routine"), SpaceTemplates.byId("health")!!.itemTypes)
    }

    @Test fun everyTemplateNameAndCategoryKeyIsLocalizable() {
        val context = TestSupport.context()
        for (t in SpaceTemplates.bundled) {
            for (name in listOf("space_name_${t.id}", "space_about_${t.id}", "space_poster_${t.id}") + t.categories.map { "space_category_$it" }) {
                @Suppress("DiscouragedApi")
                assertNotEquals("missing string $name", 0, context.resources.getIdentifier(name, "string", context.packageName))
            }
        }
    }

    @Test fun enablingCreatesTheTagAndTheDerivedConfiguration() = runBlocking<Unit> {
        val config = c.spaces.enable("home", "Home")
        assertEquals("sp_home", config.id)
        assertEquals("active", config.state)
        assertTrue(config.pinned)
        assertEquals("Home", c.db.tags().get(config.tagId)!!.name)
        // Enabling twice changes nothing.
        assertEquals(config, c.spaces.enable("home", "Home"))
        try { c.spaces.enable("travel", "Travel"); fail("premium candidates are not offered") } catch (_: SpaceException) {}
    }

    @Test fun aTagThatMapsAnotherSpaceIsNotReused() = runBlocking<Unit> {
        val home = c.spaces.enable("home", "Home")
        val family = c.spaces.enable("family", "Home")
        assertNotEquals(home.tagId, family.tagId)
        assertEquals("Home 2", c.db.tags().get(family.tagId)!!.name)
    }

    @Test fun aTaskInASpaceIsOneTaskWithALinkAndRemovingItKeepsTheTask() = runBlocking<Unit> {
        val home = c.spaces.enable("home", "Home")
        val task = c.spaces.addTask(home.id, "Service the boiler", dueDate = today, categoryKey = "maintenance", categoryLabel = "Maintenance")
        assertEquals(1, c.db.tasks().all().count { it.title == "Service the boiler" })
        val config = c.spaces.config(home.id)!!
        assertEquals(listOf("maintenance"), com.alondra1.app.domain.SpaceCategoryRef.parse(config.categoriesJson).map { it.key })
        val d = SpaceRules.dashboard(config, SpaceTemplates.byId("home"), c.db.tasks().all(), c.tags.links(), emptyList(), c.time.zonedNow())
        assertEquals("one task, counted once though it has two of the Space's tags", listOf(task.id), d.tasks.map { it.id })
        assertEquals(0 to 1, d.categories["maintenance"])
        // It is still a normal task: Planned shows it (due today).
        assertTrue(com.alondra1.app.domain.TaskRules.matches(com.alondra1.app.domain.SmartView.PLANNED, c.db.tasks().get(task.id)!!, c.time.zonedNow()))

        c.spaces.removeTask(home.id, task.id)
        val link = c.db.tags().link(TagRules.linkId(config.tagId, TagRules.TASK, task.id))!!
        assertTrue("unassigned, not deleted", link.removed)
        assertNull(link.deletedUtc)
        assertNotNull(c.db.tasks().get(task.id)!!.takeIf { it.deletedUtc == null })
        assertEquals(0, SpaceRules.dashboard(c.spaces.config(home.id)!!, SpaceTemplates.byId("home"), c.db.tasks().all(), c.tags.links(), emptyList(), c.time.zonedNow()).tasks.size)

        // Adding an existing task is a link again (same derived id), never a copy.
        c.spaces.addExisting(home.id, task.id)
        assertFalse(c.db.tags().link(link.id)!!.removed)
        assertEquals(1, c.db.tasks().all().size)
    }

    @Test fun pressureFreeSpacesHaveNoOverdueCountAndProgressIsOptIn() = runBlocking<Unit> {
        val life = c.spaces.enable("my_life", "My Life")
        val home = c.spaces.enable("home", "Home")
        c.spaces.addTask(life.id, "See the Northern Lights", dueDate = today.minusDays(3))
        c.spaces.addTask(home.id, "Clean windows", dueDate = today.minusDays(3))
        val done = c.spaces.addTask(home.id, "Replace filter")
        c.todo.setCompleted(done.id, true)
        fun dash(id: String) = runBlocking {
            val cfg = c.spaces.config(id)!!
            SpaceRules.dashboard(cfg, SpaceTemplates.byId(cfg.template), c.db.tasks().all(), c.tags.links(), emptyList(), c.time.zonedNow())
        }
        assertNull("My Life never counts overdue", dash(life.id).overdue)
        assertEquals(1, dash(home.id).overdue)
        assertNull("no progress unless asked for", dash(home.id).progress)
        c.spaces.setShowProgress(home.id, true)
        assertEquals(0.5f, dash(home.id).progress)
    }

    @Test fun itemsSkipTasksThisDeviceDoesNotHave() = runBlocking<Unit> {
        val goals = c.spaces.enable("goals", "Goals")
        val task = c.spaces.addTask(goals.id, "Run 5 km")
        c.todo.setCompleted(task.id, true)
        val now = c.time.now()
        c.db.spaces().putItem(SpaceItemEntity(id = "g1", spaceId = goals.id, itemType = SpaceItemType.GOAL, title = "Run 10 km",
            taskIdsJson = SpaceRules.encodeTaskIds(listOf(task.id, "deleted-elsewhere")), createdUtc = now, modifiedUtc = now))
        val view = SpaceRules.dashboard(c.spaces.config(goals.id)!!, SpaceTemplates.byId("goals"), c.db.tasks().all(), c.tags.links(),
            c.db.spaces().items(), c.time.zonedNow()).items.single()
        assertEquals(listOf(task.id), view.taskIds)
        assertTrue("all of its present tasks are done", view.achieved)
    }

    @Test fun theTemplateDecidesTheItemTypes() = runBlocking<Unit> {
        val health = c.spaces.enable("health", "Health")
        try { c.spaces.addItem(health.id, SpaceItemType.REFLECTION, "", body = "private"); fail("Health allows routines only") } catch (_: SpaceException) {}
        try { c.spaces.addItem(health.id, SpaceItemType.ROUTINE, "Walk"); fail("a routine marks one task") } catch (_: SpaceException) {}
        val walk = c.spaces.addTask(health.id, "Take a walk")
        assertEquals(SpaceItemType.ROUTINE, c.spaces.addItem(health.id, SpaceItemType.ROUTINE, "Walk", taskIds = listOf(walk.id)).itemType)
    }

    @Test fun aSpaceTagCannotBeDeletedButRenamed() = runBlocking<Unit> {
        val home = c.spaces.enable("home", "Home")
        try { c.tags.delete(home.tagId); fail("TAG_IN_USE, as in the cloud") } catch (e: TagException) { assertTrue(e.message!!.contains("Space")) }
        c.tags.rename(home.tagId, "Household")
        assertEquals("Household", c.db.tags().get(home.tagId)!!.name)
        c.spaces.archive(home.id)
        try { c.tags.delete(home.tagId); fail("an archived Space still uses its tag") } catch (_: TagException) {}
        c.spaces.delete(home.id)
        c.tags.delete(home.tagId)
        assertNotNull(c.db.tags().get(home.tagId)!!.deletedUtc)
    }

    @Test fun turningOffArchivesAndDeletingKeepsTasksAndTags() = runBlocking<Unit> {
        val year = c.spaces.enable("my_year", "My Year")
        val task = c.spaces.addTask(year.id, "Plan summer holidays")
        val plan = c.spaces.addItem(year.id, SpaceItemType.GOAL, "Visit Lisbon", year = 2026)
        c.spaces.archive(year.id)
        c.spaces.config(year.id)!!.let { assertEquals("archived", it.state); assertFalse(it.pinned) }
        assertNull("nothing deleted", c.db.spaces().item(plan.id)!!.deletedUtc)
        assertEquals("active", c.spaces.enable("my_year", "My Year").state)

        c.spaces.delete(year.id)
        assertNotNull(c.db.spaces().config(year.id)!!.deletedUtc)
        assertNotNull(c.db.spaces().item(plan.id)!!.deletedUtc)
        assertNull(c.db.tasks().get(task.id)!!.deletedUtc)
        assertNull(c.db.tags().get(year.tagId)!!.deletedUtc)
        // Enabling it again revives the same id with the same tag: the task is back in it.
        val again = c.spaces.enable("my_year", "My Year")
        assertEquals(year.id, again.id)
        assertEquals(year.tagId, again.tagId)
        assertNull(c.db.spaces().config(year.id)!!.deletedUtc)
        assertEquals(1, SpaceRules.members(again, c.db.tasks().all(), c.tags.links()).size)
    }

    @Test fun carryOverIsANewItemThatKeepsLastYearsAsHistory() = runBlocking<Unit> {
        val year = c.spaces.enable("my_year", "My Year")
        val open = c.spaces.addItem(year.id, SpaceItemType.GOAL, "Learn to swim", year = 2025)
        val achieved = c.spaces.addItem(year.id, SpaceItemType.GOAL, "Read 12 books", year = 2025)
        c.spaces.setAchieved(achieved.id, true)
        val d = SpaceRules.dashboard(c.spaces.config(year.id)!!, SpaceTemplates.byId("my_year"), c.db.tasks().all(), c.tags.links(), c.db.spaces().items(), c.time.zonedNow())
        assertEquals(listOf(open.id), SpaceRules.carryOverCandidates(d, 2025).map { it.item.id })
        // Nothing is carried until the person approves (the repository is called only from the approval dialog).
        assertEquals(2, c.db.spaces().items().size)

        val carried = c.spaces.carryOver(listOf(open.id), 2026).single()
        assertEquals(open.id, carried.carriedFromId)
        assertEquals(2026, carried.periodYear)
        assertEquals(2025, c.db.spaces().item(open.id)!!.periodYear)
        val after = SpaceRules.dashboard(c.spaces.config(year.id)!!, SpaceTemplates.byId("my_year"), c.db.tasks().all(), c.tags.links(), c.db.spaces().items(), c.time.zonedNow())
        assertTrue("carried once", SpaceRules.carryOverCandidates(after, 2025).isEmpty())
    }

    @Test fun dismissingThePosterIsRememberedOnce() = runBlocking<Unit> {
        val home = c.spaces.enable("home", "Home")
        assertNull(home.onboardingCompletedUtc)
        c.spaces.completeOnboarding(home.id)
        val first = c.spaces.config(home.id)!!.onboardingCompletedUtc
        assertEquals(c.time.now(), first)
        c.spaces.completeOnboarding(home.id)
        assertEquals(first, c.spaces.config(home.id)!!.onboardingCompletedUtc)
    }

    @Test fun healthTasksAreSensitive() = runBlocking<Unit> {
        val health = c.spaces.enable("health", "Health")
        val home = c.spaces.enable("home", "Home")
        val checkup = c.spaces.addTask(health.id, "Book dental checkup")
        val chore = c.spaces.addTask(home.id, "Clean windows")
        val configs = c.db.spaces().configs()
        assertTrue(SpaceRules.isSensitive(checkup.id, configs, c.tags.links()))
        assertFalse(SpaceRules.isSensitive(chore.id, configs, c.tags.links()))
    }

    @Test fun pinnedSpacesKeepTheirOrder() = runBlocking<Unit> {
        val home = c.spaces.enable("home", "Home")
        val goals = c.spaces.enable("goals", "Goals")
        fun order() = runBlocking { c.db.spaces().configs().filter { it.pinned }.sortedBy { it.position }.map { it.id } }
        assertEquals(listOf(home.id, goals.id), order())
        c.spaces.movePinned(goals.id, -1)
        assertEquals(listOf(goals.id, home.id), order())
        c.spaces.setPinned(goals.id, false)
        assertEquals(listOf(home.id), order())
    }

    /** What goes on the wire uses only the contract's fields, with its required fields and allowed values. */
    @Test fun wireObjectsFollowTheContractSchemas() = runBlocking<Unit> {
        val year = c.spaces.enable("my_year", "My Year")
        c.spaces.completeOnboarding(year.id)
        val task = c.spaces.addTask(year.id, "Plan summer", categoryKey = "travel", categoryLabel = "Travel")
        val goal = c.spaces.addItem(year.id, SpaceItemType.GOAL, "Visit Lisbon", year = 2026, month = 6, taskIds = listOf(task.id))
        val reflection = c.spaces.addItem(year.id, SpaceItemType.REFLECTION, "", body = "A good January", year = 2026, month = 1)
        check("schemas/space-configs-v1.schema.json", WireMapper.spaceConfig(c.spaces.config(year.id)!!))
        check("schemas/space-items-v1.schema.json", WireMapper.spaceItem(goal))
        check("schemas/space-items-v1.schema.json", WireMapper.spaceItem(reflection))
        // A server copy round-trips.
        val back = WireMapper.spaceItemFrom(WireMapper.spaceItem(goal), 3)
        assertEquals(goal.copy(serverVersion = 3, remoteJson = back.remoteJson), back)
    }

    private fun check(schemaName: String, o: JsonObject) {
        val schema = WireMapper.json.parseToJsonElement(resource(schemaName)).jsonObject
        val props = schema["properties"]!!.jsonObject
        (schema["required"] as JsonArray).map { it.jsonPrimitive.content }.forEach { assertTrue("$schemaName: $it required", it in o) }
        for ((key, value) in o) {
            val p = props[key]?.jsonObject ?: return fail("$schemaName: $key is not in the contract")
            (p["enum"] as? JsonArray)?.let { allowed -> assertTrue("$schemaName: $key = $value", value in allowed) }
            (p["pattern"] as? JsonPrimitive)?.contentOrNull?.let { assertTrue("$schemaName: $key = $value", Regex(it).containsMatchIn((value as JsonPrimitive).content)) }
            if (key == "categories") (value as JsonArray).forEach { cat ->
                assertEquals(setOf("key", "tagId"), cat.jsonObject.keys)
            }
            if (key == "source") assertTrue(value.jsonObject["kind"]!!.jsonPrimitive.content in listOf("manual", "email", "import", "assistant"))
            if (key == "period") assertTrue(value.jsonObject.keys.all { it in setOf("year", "quarter", "month") })
        }
    }
}
