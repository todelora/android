package com.alondra1.app.features.spaces

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Label
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material.icons.outlined.Spa
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alondra1.app.R
import com.alondra1.app.data.local.SpaceConfigEntity
import com.alondra1.app.data.local.TaskEntity
import com.alondra1.app.design.AppHeader
import com.alondra1.app.design.CardMeta
import com.alondra1.app.design.LocalExtra
import com.alondra1.app.design.MenuAction
import com.alondra1.app.design.Radius
import com.alondra1.app.design.SectionLabel
import com.alondra1.app.design.Space
import com.alondra1.app.design.TaskCard
import com.alondra1.app.domain.SpaceDashboard
import com.alondra1.app.domain.SpaceItemType
import com.alondra1.app.domain.SpaceItemView
import com.alondra1.app.domain.SpaceRules
import com.alondra1.app.domain.SpaceTemplate
import com.alondra1.app.domain.SpaceTemplates
import com.alondra1.app.domain.TaskRules
import com.alondra1.app.ui.Format
import com.alondra1.app.ui.LocalSnackbar
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale

// ------------------------------------------------------------------------------------------- identity

/** Each Space's icon; a Private Space (BL-094) shows a lock, whatever its template. */
fun spaceIcon(config: SpaceConfigEntity): ImageVector = if (SpaceTemplates.isPrivate(config)) Icons.Outlined.Lock else spaceIcon(config.template)

/** Each Space's own icon. */
fun spaceIcon(template: String): ImageVector = when (template) {
    "my_life" -> Icons.Outlined.Spa
    "my_year" -> Icons.Outlined.Event
    "goals" -> Icons.Outlined.Flag
    "home" -> Icons.Outlined.Home
    "health" -> Icons.Outlined.FavoriteBorder
    "family" -> Icons.Outlined.Groups
    "todelora" -> Icons.Outlined.Lock
    else -> Icons.Outlined.Dashboard
}

/** Each Space's accent, from the approved palette (graphics only; text keeps the text colors). */
@Composable
fun spaceAccent(template: String): Color {
    val extra = LocalExtra.current
    return when (template) {
        "my_life" -> extra.star
        "my_year" -> extra.event
        "goals" -> extra.progress
        "home" -> MaterialTheme.colorScheme.primary
        "health" -> extra.task
        "family" -> extra.event
        else -> MaterialTheme.colorScheme.primary
    }
}

@Composable
fun templateName(template: String): String = stringResource(when (template) {
    "my_life" -> R.string.space_name_my_life; "my_year" -> R.string.space_name_my_year; "goals" -> R.string.space_name_goals
    "home" -> R.string.space_name_home; "health" -> R.string.space_name_health; "family" -> R.string.space_name_family
    "todelora" -> R.string.space_name_todelora; else -> R.string.space_name_other
})

@Composable
fun spaceName(config: SpaceConfigEntity): String = config.name ?: templateName(config.template)

@Composable
private fun templateAbout(template: String): String = stringResource(when (template) {
    "my_life" -> R.string.space_about_my_life; "my_year" -> R.string.space_about_my_year; "goals" -> R.string.space_about_goals
    "home" -> R.string.space_about_home; "health" -> R.string.space_about_health; "family" -> R.string.space_about_family
    "todelora" -> R.string.space_about_todelora; else -> R.string.space_about_private
})

@Composable
private fun templatePoster(template: String): String = stringResource(when (template) {
    "my_life" -> R.string.space_poster_my_life; "my_year" -> R.string.space_poster_my_year; "goals" -> R.string.space_poster_goals
    "home" -> R.string.space_poster_home; "health" -> R.string.space_poster_health; else -> R.string.space_poster_family
})

/** The localized name of a category key of the catalogue (custom_<name> shows its name). */
@Composable
fun categoryName(key: String): String {
    val res = when (key) {
        "wishes" -> R.string.space_category_wishes; "experiences" -> R.string.space_category_experiences; "hobbies" -> R.string.space_category_hobbies
        "books" -> R.string.space_category_books; "entertainment" -> R.string.space_category_entertainment; "rest" -> R.string.space_category_rest
        "personal" -> R.string.space_category_personal; "financial" -> R.string.space_category_financial; "learning" -> R.string.space_category_learning
        "fitness" -> R.string.space_category_fitness; "cleaning" -> R.string.space_category_cleaning; "maintenance" -> R.string.space_category_maintenance
        "repairs" -> R.string.space_category_repairs; "shopping" -> R.string.space_category_shopping; "bills" -> R.string.space_category_bills
        "appointments" -> R.string.space_category_appointments; "routines" -> R.string.space_category_routines
        "preventive_checks" -> R.string.space_category_preventive_checks; "shared_chores" -> R.string.space_category_shared_chores
        "children" -> R.string.space_category_children; "celebrations" -> R.string.space_category_celebrations
        "personal_wishes" -> R.string.space_category_personal_wishes; "travel" -> R.string.space_category_travel
        "health" -> R.string.space_category_health; "family" -> R.string.space_category_family; "career" -> R.string.space_category_career
        "home_finance" -> R.string.space_category_home_finance
        "product_development" -> R.string.space_category_product_development; "production_readiness" -> R.string.space_category_production_readiness
        "marketing_research" -> R.string.space_category_marketing_research; "commercial_readiness" -> R.string.space_category_commercial_readiness
        "security_infrastructure" -> R.string.space_category_security_infrastructure
        else -> null
    }
    return res?.let { stringResource(it) } ?: key.removePrefix("custom_").replace('_', ' ').replaceFirstChar { it.titlecase(Locale.getDefault()) }
}

@Composable
private fun SpaceBadge(template: String, size: Int = 40, icon: ImageVector = spaceIcon(template)) {
    val accent = spaceAccent(template)
    Surface(shape = CircleShape, color = accent.copy(alpha = 0.16f), modifier = Modifier.size(size.dp)) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size((size * 0.55f).dp)) }
    }
}

// ------------------------------------------------------------------------------------------- the Spaces tab

/**
 * The Spaces tab (BL-091): the Spaces the person enabled (pinned first, in their order) and the free Spaces they can
 * enable. Only what they choose is there; each Space is a dashboard over their own tasks.
 */
@Composable
fun SpacesScreen(vm: SpacesViewModel, onOpen: (String) -> Unit, onSearch: () -> Unit, onSettings: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    Messages(vm)
    val enabled = state.ordered
    val available = SpaceTemplates.bundled.filter { t -> enabled.none { it.template == t.id } }
    Column(Modifier.fillMaxSize()) {
        AppHeader(title = stringResource(R.string.spaces_tab), icon = Icons.Outlined.Dashboard, onSearch = onSearch, onAccount = onSettings,
            subtitle = if (enabled.isEmpty()) "Choose only the Spaces you want" else null)
        if (state.loading) return@Column
        LazyColumn(Modifier.fillMaxSize().testTag("spacesList"), contentPadding = PaddingValues(start = Space.screen, end = Space.screen, bottom = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.s)) {
            if (enabled.isEmpty()) item {
                Text("Each Space is a dashboard over your tasks: nothing is copied, and tasks stay in My Day and Planned.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = Space.s))
            } else {
                item { SectionLabel("Your Spaces") }
                items(enabled, key = { it.id }) { config -> EnabledRow(config, state.dashboard(config)) { onOpen(config.id) } }
            }
            // An archived Private Space (BL-094) is never in the catalogue below: it comes back from here.
            if (state.archivedPrivate.isNotEmpty()) {
                item { SectionLabel("Archived") }
                items(state.archivedPrivate, key = { "archived-" + it.id }) { config -> ArchivedRow(config) { vm.restore(config.id) } }
            }
            if (available.isNotEmpty()) {
                item { SectionLabel(if (enabled.isEmpty()) "Free Spaces" else "Add a Space") }
                items(available, key = { "add-" + it.id }) { t ->
                    val name = templateName(t.id)
                    val archived = state.configs.any { it.template == t.id && it.state == "archived" }
                    AvailableRow(t, name, archived) { vm.enable(t, name) }
                }
            }
        }
    }
}

@Composable
private fun EnabledRow(config: SpaceConfigEntity, dashboard: SpaceDashboard, onClick: () -> Unit) {
    val name = spaceName(config)
    val summary = buildString {
        append(if (dashboard.open.isEmpty()) "Nothing open" else "${dashboard.open.size} open")
        dashboard.overdue?.takeIf { it > 0 }?.let { append(" · $it overdue") }
    }
    Surface(shape = Radius.control, color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button, onClick = onClick).testTag("space:${config.template}")) {
        Row(Modifier.padding(horizontal = Space.l, vertical = Space.m), verticalAlignment = Alignment.CenterVertically) {
            SpaceBadge(config.template, icon = spaceIcon(config))
            Spacer(Modifier.width(Space.l))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (SpaceTemplates.isPrivate(config)) "Private · $summary" else summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (config.pinned) Icon(Icons.Outlined.PushPin, contentDescription = "Pinned", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

/** An archived Private Space with its name and a way back. */
@Composable
private fun ArchivedRow(config: SpaceConfigEntity, onRestore: () -> Unit) {
    val name = spaceName(config)
    Surface(shape = Radius.control, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth().testTag("archived:${config.id}")) {
        Row(Modifier.padding(start = Space.l, end = Space.s, top = Space.m, bottom = Space.m), verticalAlignment = Alignment.CenterVertically) {
            SpaceBadge(config.template, icon = spaceIcon(config))
            Spacer(Modifier.width(Space.l))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Private · archived", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onRestore, modifier = Modifier.heightIn(min = Space.touch).testTag("restore:${config.id}")
                .semantics { contentDescription = "Restore $name" }) { Text("Restore") }
        }
    }
}

@Composable
private fun AvailableRow(template: SpaceTemplate, name: String, archived: Boolean, onEnable: () -> Unit) {
    Surface(shape = Radius.control, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth().testTag("available:${template.id}")) {
        Row(Modifier.padding(start = Space.l, end = Space.s, top = Space.m, bottom = Space.m), verticalAlignment = Alignment.CenterVertically) {
            SpaceBadge(template.id)
            Spacer(Modifier.width(Space.l))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium)
                Text(templateAbout(template.id), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onEnable, modifier = Modifier.heightIn(min = Space.touch).testTag("enable:${template.id}")
                .semantics { contentDescription = (if (archived) "Enable $name again" else "Enable $name") }) {
                Text(if (archived) "Enable again" else "Enable")
            }
        }
    }
}

@Composable
private fun Messages(vm: SpacesViewModel) {
    val message by vm.message.collectAsStateWithLifecycle()
    val snackbar = LocalSnackbar.current
    LaunchedEffect(message) { message?.let { snackbar.showSnackbar(it); vm.messageShown() } }
}

// ------------------------------------------------------------------------------------------- a Space

/**
 * One Space's dashboard: a compact header, a first-open poster the first time (dismissing it is remembered and synced),
 * the numbers that matter for this Space and its tasks. Progress shows only when the person turned it on; there are no
 * streaks, scores or advice, and My Life has no overdue counts.
 */
@Composable
fun SpaceDashboardScreen(vm: SpacesViewModel, spaceId: String, onBack: () -> Unit, onOpenTask: (String) -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    Messages(vm)
    if (state.loading) return
    val config = state.config(spaceId)?.takeIf { it.deletedUtc == null && it.state == "active" }
    if (config == null) {
        Column(Modifier.fillMaxSize()) {
            AppHeader(title = "Space", icon = Icons.Outlined.Dashboard, onBack = onBack)
            Text("This Space is not enabled. It may have been turned off or archived on another device.", modifier = Modifier.padding(Space.screen),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val template = SpaceTemplates.forConfig(config) ?: return
    // A Private Space (BL-094) has no first-open poster: its compact header is all there is.
    if (config.onboardingCompletedUtc == null && !template.private) {
        Poster(template) { vm.completeOnboarding(config.id) }
        return
    }
    val dashboard = remember(state) { state.dashboard(config) }
    val name = spaceName(config)
    var confirmDelete by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var addExisting by remember { mutableStateOf(false) }
    val export = rememberExport(vm, config.id, name)
    var newItem by remember { mutableStateOf<NewItem?>(null) }
    var carry by remember { mutableStateOf<Pair<Int, List<SpaceItemView>>?>(null) }
    var year by rememberSaveable { mutableStateOf(SpaceRules.currentYear(state.today)) }
    val pinned = state.ordered.filter { it.pinned }
    val menu = buildList {
        // A Private Space of a template this version does not know is read-only here: export and delete only.
        if (!template.readOnly) {
            add(MenuAction("Show progress", checked = config.showProgress) { vm.setShowProgress(config.id, !config.showProgress) })
            add(MenuAction(if (config.pinned) "Unpin from navigation" else "Pin to navigation") { vm.setPinned(config.id, !config.pinned) })
            if (config.pinned && pinned.firstOrNull()?.id != config.id) add(MenuAction("Move up") { vm.move(config.id, -1) })
            if (config.pinned && pinned.lastOrNull()?.id != config.id) add(MenuAction("Move down") { vm.move(config.id, 1) })
        }
        if (template.private) {
            // Owner controls of a Private Space: rename, archive, export, delete. Never a new one, never another template.
            if (!template.readOnly) add(MenuAction("Rename…") { renaming = true })
            add(MenuAction("Export…") { export() })
            if (!template.readOnly) add(MenuAction("Archive") { vm.archive(config.id); onBack() })
        } else add(MenuAction("Turn off this Space") { vm.archive(config.id); onBack() })
        add(MenuAction("Delete Space…", destructive = true) { confirmDelete = true })
    }

    Column(Modifier.fillMaxSize()) {
        AppHeader(title = name, icon = spaceIcon(config), onBack = onBack, menu = menu,
            subtitle = if (config.template == "my_year") null else if (template.readOnly) "Private · read-only on this device" else templateAbout(config.template))
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("spaceDashboard"),
            contentPadding = PaddingValues(start = Space.screen, end = Space.screen, bottom = Space.l), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            item { Summary(config, dashboard) }
            when (config.template) {
                "my_year" -> {
                    item { YearSelector(year) { year = it } }
                    item { MonthChart(SpaceRules.yearOverview(dashboard, year), spaceAccent(config.template)) }
                    val candidates = SpaceRules.carryOverCandidates(dashboard, year - 1)
                    if (candidates.isNotEmpty()) item {
                        CarryOverCard(candidates.size, year - 1) { carry = year to candidates }
                    }
                    itemsSection("Plans for $year", dashboard.items.filter { it.item.periodYear == year && it.item.itemType != SpaceItemType.REFLECTION },
                        vm, onAdd = { newItem = NewItem(SpaceItemType.GOAL, "New plan for $year", year = year) }, addLabel = "Add a plan")
                    reflections(dashboard.items.filter { it.item.itemType == SpaceItemType.REFLECTION && (it.item.periodYear == null || it.item.periodYear == year) },
                        vm, "Reflections") { newItem = NewItem(SpaceItemType.REFLECTION, "New reflection", year = year, month = state.today.monthValue.takeIf { year == state.today.year }) }
                }
                "goals" -> {
                    goals(dashboard, vm, onAddGoal = { newItem = NewItem(SpaceItemType.GOAL, "New goal") },
                        onAddMilestone = { goal -> newItem = NewItem(SpaceItemType.MILESTONE, "New milestone", parentId = goal) })
                }
                "family" -> itemsSection("Plans", dashboard.items.filter { it.item.itemType == SpaceItemType.MILESTONE }, vm,
                    onAdd = { newItem = NewItem(SpaceItemType.MILESTONE, "New plan") }, addLabel = "Add a plan")
                "my_life" -> reflections(dashboard.items.filter { it.item.itemType == SpaceItemType.REFLECTION }, vm, "Memories") {
                    newItem = NewItem(SpaceItemType.REFLECTION, "New memory")
                }
                else -> Unit
            }
            // Each task is listed once: coming up, then (Home, Health) the recurring ones, then the rest.
            val upcoming = if (config.template == "my_year") emptyList() else dashboard.upcoming
            if (upcoming.isNotEmpty()) {
                item { SectionLabel(upcomingLabel(config.template), trailing = upcoming.size.toString()) }
                items(upcoming, key = { "up-" + it.id }) { TaskRow(it, config, state.today, vm, onOpenTask, template.readOnly) }
            }
            val recurring = if (config.template == "home" || config.template == "health")
                dashboard.open.filter { it.recurrenceJson != null && it !in upcoming } else emptyList()
            if (recurring.isNotEmpty()) {
                item { SectionLabel(if (config.template == "home") "Recurring chores" else "Routines", trailing = recurring.size.toString()) }
                items(recurring, key = { "rec-" + it.id }) { TaskRow(it, config, state.today, vm, onOpenTask, template.readOnly) }
            }
            val rest = dashboard.open.filter { it !in upcoming && it !in recurring }
            if (dashboard.categories.isNotEmpty()) {
                item { SectionLabel("By category") }
                items(dashboard.categories.entries.toList(), key = { "cat-" + it.key }) { (key, counts) ->
                    CategoryBar(categoryName(key), counts.first, counts.second, config.showProgress, spaceAccent(config.template))
                }
            }
            if (rest.isNotEmpty() || dashboard.open.isEmpty()) item {
                SectionLabel(if (rest.size == dashboard.open.size) tasksLabel(config.template) else "More", trailing = rest.size.takeIf { it > 0 }?.toString())
            }
            if (dashboard.open.isEmpty()) item { EmptyTasks(config, template.readOnly) }
            items(rest, key = { "open-" + it.id }) { TaskRow(it, config, state.today, vm, onOpenTask, template.readOnly) }
            if (dashboard.done > 0) item {
                Text(doneLabel(config.template, dashboard.done), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = Space.s))
            }
            if (!template.readOnly) item {
                TextButton(onClick = { addExisting = true }, modifier = Modifier.heightIn(min = Space.touch).testTag("addExisting")) { Text("Add an existing task") }
            }
        }
        if (!template.readOnly) Composer(template) { title, key, label -> vm.addTask(config.id, title, key, label) }
    }

    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete $name?") },
        text = {
            Text(if (template.private) "Deleting a Private Space is final: it can't be restored or reissued. Your tasks and tags stay. To keep it, archive or export it instead."
                else "Its goals, plans and reflections are deleted. Your tasks and tags stay; to keep everything, turn the Space off instead.")
        },
        confirmButton = { TextButton(onClick = { confirmDelete = false; vm.delete(config.id); onBack() }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
    if (renaming) RenameDialog(name, onDismiss = { renaming = false }) { vm.rename(config.id, it); renaming = false }
    if (addExisting) ExistingTaskDialog(state.tasks, dashboard, state, config, onPick = { vm.addExisting(config.id, it); addExisting = false }) { addExisting = false }
    newItem?.let { draft -> NewItemDialog(draft, onDismiss = { newItem = null }) { title, body ->
        vm.addItem(config.id, draft.type, title, body, draft.year, draft.month, draft.parentId); newItem = null
    } }
    carry?.let { (toYear, candidates) -> CarryOverDialog(toYear, candidates, onDismiss = { carry = null }) { ids -> vm.carryOver(ids, toYear); carry = null } }
}

private data class NewItem(val type: String, val heading: String, val year: Int? = null, val month: Int? = null, val parentId: String? = null)

private fun upcomingLabel(template: String) = when (template) {
    "home" -> "Upcoming maintenance"; "health" -> "Upcoming appointments"; "family" -> "Coming up together"; "my_life" -> "Coming up for you"
    else -> "Coming up"
}

private fun tasksLabel(template: String) = when (template) {
    "my_life" -> "Wishes and plans"; "goals" -> "Next actions"; "family" -> "Shared tasks"; else -> "Tasks"
}

private fun doneLabel(template: String, done: Int) = when (template) {
    "my_life" -> if (done == 1) "1 wish fulfilled" else "$done wishes fulfilled"
    else -> if (done == 1) "1 task done" else "$done tasks done"
}

/** The numbers of the Space: open and done, overdue (never in pressure-free Spaces) and the optional progress. */
@Composable
private fun Summary(config: SpaceConfigEntity, d: SpaceDashboard) {
    Column(Modifier.fillMaxWidth().testTag("spaceSummary")) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s), modifier = Modifier.fillMaxWidth()) {
            Stat("Open", d.open.size, Modifier.weight(1f))
            Stat(if (config.template == "my_life") "Fulfilled" else "Done", d.done, Modifier.weight(1f))
            d.overdue?.let { Stat("Overdue", it, Modifier.weight(1f).testTag("overdueStat")) }
        }
        d.progress?.let { p ->
            val total = d.tasks.size
            Column(Modifier.fillMaxWidth().padding(top = Space.m).clearAndSetSemantics { contentDescription = "Progress: ${d.done} of $total done" }.testTag("spaceProgress")) {
                Text("${d.done} of $total done", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(Space.xs))
                LinearProgressIndicator(progress = { p }, color = spaceAccent(config.template), trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth().height(8.dp), drawStopIndicator = {})
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: Int, modifier: Modifier = Modifier) {
    Surface(shape = Radius.control, color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.clearAndSetSemantics { contentDescription = "$label: $value" }) {
        Column(Modifier.padding(horizontal = Space.m, vertical = Space.m)) {
            Text(value.toString(), style = MaterialTheme.typography.headlineSmall)
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A labelled bar: open count, or done of total when the Space shows progress. Read out as text, not color. */
@Composable
private fun CategoryBar(label: String, done: Int, total: Int, showProgress: Boolean, accent: Color) {
    val text = if (showProgress) "$done of $total done" else "${total - done} open"
    Column(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = "$label: $text" }.padding(vertical = Space.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (showProgress) {
            Spacer(Modifier.height(Space.xs))
            LinearProgressIndicator(progress = { if (total == 0) 0f else done.toFloat() / total }, color = accent,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth().height(6.dp), drawStopIndicator = {})
        }
    }
}

@Composable
private fun YearSelector(year: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = Space.s)) {
        IconButton(onClick = { onChange(year - 1) }, modifier = Modifier.testTag("previousYear")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Previous year") }
        Text(year.toString(), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f).semantics { heading() }.testTag("year"))
        IconButton(onClick = { onChange(year + 1) }, modifier = Modifier.testTag("nextYear")) { Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Next year") }
    }
}

/**
 * Twelve months as columns: the height is the number of the Space's tasks due that month, the filled part the done ones.
 * Each column says its numbers to screen readers; the month initials are drawn under it.
 */
@Composable
private fun MonthChart(months: List<com.alondra1.app.domain.YearMonth>, accent: Color) {
    val max = (months.maxOfOrNull { it.total + it.plans } ?: 0).coerceAtLeast(1)
    Surface(shape = Radius.card, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth().testTag("monthChart")) {
        Row(Modifier.padding(Space.m).height(120.dp), horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalAlignment = Alignment.Bottom) {
            months.forEach { m ->
                val name = Month.of(m.month).getDisplayName(TextStyle.FULL, Locale.getDefault())
                val said = "$name: ${m.done} of ${m.total} tasks done" + if (m.plans > 0) ", ${m.plans} plans" else ""
                Column(Modifier.weight(1f).fillMaxHeight().clearAndSetSemantics { contentDescription = said }, horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Bottom) {
                    val totalFraction = (m.total + m.plans).toFloat() / max
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.BottomCenter) {
                        if (totalFraction > 0f) Column(Modifier.fillMaxWidth().fillMaxHeight(totalFraction)) {
                            val open = (m.total - m.done + m.plans).toFloat()
                            val all = (m.total + m.plans).toFloat()
                            if (open > 0f) Box(Modifier.fillMaxWidth().weight(open).background(accent.copy(alpha = 0.35f), RoundedCornerShape(3.dp)))
                            if (m.done > 0) Box(Modifier.fillMaxWidth().weight(m.done.toFloat().coerceAtMost(all)).background(accent, RoundedCornerShape(3.dp)))
                        }
                    }
                    Spacer(Modifier.height(Space.xs))
                    Text(Month.of(m.month).getDisplayName(TextStyle.NARROW, Locale.getDefault()), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun CarryOverCard(count: Int, fromYear: Int, onReview: () -> Unit) {
    Surface(shape = Radius.control, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = Space.l, end = Space.s, top = Space.s, bottom = Space.s), verticalAlignment = Alignment.CenterVertically) {
            Text(if (count == 1) "1 unfinished plan from $fromYear" else "$count unfinished plans from $fromYear", style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f))
            TextButton(onClick = onReview, modifier = Modifier.heightIn(min = Space.touch).testTag("reviewCarryOver")) { Text("Review") }
        }
    }
}

/** Carry-over needs the person's approval of each plan; the earlier plans stay as they are, as history. */
@Composable
private fun CarryOverDialog(toYear: Int, candidates: List<SpaceItemView>, onDismiss: () -> Unit, onApprove: (List<String>) -> Unit) {
    val chosen = remember { mutableStateListOf<String>().apply { addAll(candidates.map { it.item.id }) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Carry over to $toYear?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("The plans you choose continue in $toYear. Last year's plans stay unchanged.", style = MaterialTheme.typography.bodyMedium)
                candidates.forEach { c ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = Space.touch)
                        .clickable(role = Role.Checkbox) { if (c.item.id in chosen) chosen.remove(c.item.id) else chosen.add(c.item.id) }) {
                        Checkbox(checked = c.item.id in chosen, onCheckedChange = null)
                        Spacer(Modifier.width(Space.s))
                        Text(c.item.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onApprove(chosen.toList()) }, enabled = chosen.isNotEmpty(), modifier = Modifier.testTag("approveCarryOver")) { Text("Carry over") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Not now") } },
    )
}

private fun androidx.compose.foundation.lazy.LazyListScope.itemsSection(title: String, list: List<SpaceItemView>, vm: SpacesViewModel, onAdd: () -> Unit, addLabel: String) {
    item { SectionLabel(title, trailing = list.size.takeIf { it > 0 }?.toString()) }
    items(list, key = { "item-" + it.item.id }) { ItemRow(it, vm) }
    item { TextButton(onClick = onAdd, modifier = Modifier.heightIn(min = Space.touch).testTag("add:$title")) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(Space.xs)); Text(addLabel) } }
}

private fun androidx.compose.foundation.lazy.LazyListScope.goals(d: SpaceDashboard, vm: SpacesViewModel, onAddGoal: () -> Unit, onAddMilestone: (String) -> Unit) {
    val goals = d.items.filter { it.item.itemType == SpaceItemType.GOAL }
    val milestones = d.items.filter { it.item.itemType == SpaceItemType.MILESTONE }
    item { SectionLabel("Goals", trailing = goals.size.takeIf { it > 0 }?.toString()) }
    goals.forEach { goal ->
        item(key = "goal-" + goal.item.id) { ItemRow(goal, vm) }
        val own = milestones.filter { it.item.parentId == goal.item.id }
        items(own, key = { "ms-" + it.item.id }) { Box(Modifier.padding(start = Space.screen)) { ItemRow(it, vm) } }
        item(key = "addms-" + goal.item.id) {
            TextButton(onClick = { onAddMilestone(goal.item.id) }, modifier = Modifier.padding(start = Space.screen).heightIn(min = Space.touch)) { Text("Add a milestone") }
        }
    }
    val loose = milestones.filter { m -> goals.none { it.item.id == m.item.parentId } }
    items(loose, key = { "ms-" + it.item.id }) { ItemRow(it, vm) }
    item { TextButton(onClick = onAddGoal, modifier = Modifier.heightIn(min = Space.touch).testTag("addGoal")) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(Space.xs)); Text("Add a goal") } }
}

private fun androidx.compose.foundation.lazy.LazyListScope.reflections(list: List<SpaceItemView>, vm: SpacesViewModel, title: String, onAdd: () -> Unit) {
    item { SectionLabel(title, trailing = list.size.takeIf { it > 0 }?.toString()) }
    items(list.sortedByDescending { it.item.createdUtc }, key = { "ref-" + it.item.id }) { r ->
        Surface(shape = Radius.control, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(start = Space.l, end = Space.xs, top = Space.s, bottom = Space.s), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    r.item.periodMonth?.let { Text(Month.of(it).getDisplayName(TextStyle.FULL, Locale.getDefault()), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Text(r.item.body?.ifBlank { null } ?: r.item.title, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = { vm.deleteItem(r.item.id) }) { Icon(Icons.Outlined.RemoveCircleOutline, contentDescription = "Delete $title entry") }
            }
        }
    }
    item { TextButton(onClick = onAdd, modifier = Modifier.heightIn(min = Space.touch).testTag("add:$title")) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(Space.xs)); Text("Add") } }
}

/** A goal, plan or milestone: achieved by the person's tap (or when all its linked tasks are done). */
@Composable
private fun ItemRow(view: SpaceItemView, vm: SpacesViewModel) {
    val item = view.item
    Surface(shape = Radius.control, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth().testTag("spaceItem:${item.title}")) {
        Row(Modifier.padding(end = Space.xs), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { vm.setAchieved(item.id, item.achievedUtc == null) }) {
                Icon(if (view.achieved) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                    contentDescription = if (view.achieved) "Achieved: ${item.title}" else "Mark achieved: ${item.title}",
                    tint = if (view.achieved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(Modifier.weight(1f).padding(vertical = Space.s)) {
                Text(item.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val parts = listOfNotNull(
                    item.periodMonth?.let { Month.of(it).getDisplayName(TextStyle.FULL, Locale.getDefault()) },
                    item.periodQuarter?.let { "Q$it" },
                    view.taskIds.takeIf { it.isNotEmpty() }?.let { "${view.done} of ${it.size} tasks done" },
                    item.carriedFromId?.let { "Carried over" },
                )
                if (parts.isNotEmpty()) Text(parts.joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { vm.deleteItem(item.id) }) { Icon(Icons.Outlined.RemoveCircleOutline, contentDescription = "Delete ${item.title}") }
        }
    }
}

@Composable
private fun TaskRow(task: TaskEntity, config: SpaceConfigEntity, today: java.time.LocalDate, vm: SpacesViewModel, onOpenTask: (String) -> Unit, readOnly: Boolean = false) {
    val pressureFree = SpaceTemplates.forConfig(config)?.pressureFree == true
    val meta = CardMeta(
        due = task.dueDate?.let { Format.relativeDate(it, today) },
        // Pressure-free Spaces never mark anything overdue.
        overdue = !pressureFree && task.dueDate?.isBefore(today) == true && !task.completed,
        repeats = task.recurrenceJson != null,
    )
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.weight(1f)) {
            TaskCard(task.title, task.completed, task.important, meta, onOpen = { onOpenTask(task.id) },
                onToggleComplete = { vm.toggleComplete(task) }, onToggleImportant = { vm.toggleImportant(task) },
                modifier = Modifier.testTag("spaceTask:${task.title}"))
        }
        if (!readOnly) IconButton(onClick = { vm.removeTask(config.id, task.id) }, modifier = Modifier.testTag("removeFromSpace:${task.title}")) {
            Icon(Icons.Outlined.RemoveCircleOutline, contentDescription = "Remove ${task.title} from this Space", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun EmptyTasks(config: SpaceConfigEntity, readOnly: Boolean) {
    Surface(shape = Radius.card, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth().testTag("spaceEmpty")) {
        Row(Modifier.padding(Space.card), verticalAlignment = Alignment.CenterVertically) {
            SpaceBadge(config.template, 36, spaceIcon(config))
            Spacer(Modifier.width(Space.m))
            Column {
                Text("Nothing here yet", style = MaterialTheme.typography.titleSmall)
                Text(if (readOnly) "Its tasks show here when they reach this device." else "Add a task below. With a date it also shows in Planned.", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Quick add into the Space: the task, its link to the Space and (optionally) a category, in one step. */
@Composable
private fun Composer(template: SpaceTemplate, onAdd: (String, String?, String?) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    val labels = template.categories.associateWith { categoryName(it) }
    fun submit() {
        if (text.isBlank()) return
        onAdd(text, category, category?.let { labels[it] })
        text = ""
    }
    // The scaffold already keeps the screen above the system bars; only the keyboard is added here (as in To-do).
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth().imePadding()) {
        Row(Modifier.padding(horizontal = Space.m, vertical = Space.s), verticalAlignment = Alignment.CenterVertically) {
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.testTag("spaceCategory")) {
                    Icon(Icons.Outlined.Label, contentDescription = category?.let { "Category: ${labels[it]}" } ?: "Choose a category",
                        tint = if (category != null) spaceAccent(template.id) else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("No category") }, onClick = { category = null; menu = false })
                    template.categories.forEach { key -> DropdownMenuItem(text = { Text(labels.getValue(key)) }, onClick = { category = key; menu = false }) }
                }
            }
            OutlinedTextField(value = text, onValueChange = { text = it.take(TaskRules.TITLE_MAX) }, singleLine = true,
                placeholder = { Text(category?.let { "Add to ${labels[it]}" } ?: "Add a task") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.weight(1f).testTag("spaceComposer"), shape = Radius.composer)
            IconButton(onClick = { submit() }, enabled = text.isNotBlank(), modifier = Modifier.testTag("spaceAdd")) { Icon(Icons.Filled.Add, contentDescription = "Add task") }
        }
    }
}

/** Existing tasks to add (not already in the Space). Tasks of a sensitive Space are never offered in another Space. */
@Composable
private fun ExistingTaskDialog(tasks: List<TaskEntity>, d: SpaceDashboard, state: SpacesUiState, config: SpaceConfigEntity, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val inSpace = d.tasks.map { it.id }.toSet()
    val sensitiveElsewhere = state.configs.filter { it.id != config.id }
    val choices = tasks.filter { !it.completed && it.id !in inSpace && !SpaceRules.isSensitive(it.id, sensitiveElsewhere, state.links) }
        .sortedByDescending { it.modifiedUtc }.take(100)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add an existing task") },
        text = {
            if (choices.isEmpty()) Text("All your open tasks are in this Space already.")
            else LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(choices, key = { it.id }) { t ->
                    Text(t.title, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().heightIn(min = Space.touch)
                        .clickable(role = Role.Button) { onPick(t.id) }.padding(vertical = Space.m).testTag("existing:${t.title}"))
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun NewItemDialog(draft: NewItem, onDismiss: () -> Unit, onSave: (String, String?) -> Unit) {
    var text by remember { mutableStateOf("") }
    val reflection = draft.type == SpaceItemType.REFLECTION
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(draft.heading) },
        text = {
            OutlinedTextField(value = text, onValueChange = { text = it.take(if (reflection) 10_000 else 200) }, singleLine = !reflection, minLines = if (reflection) 3 else 1,
                placeholder = { Text(if (reflection) "What do you want to remember?" else "Title") }, modifier = Modifier.fillMaxWidth().testTag("itemText"))
        },
        confirmButton = {
            TextButton(onClick = { if (reflection) onSave("", text.trim()) else onSave(text, null) }, enabled = text.isNotBlank(),
                modifier = Modifier.testTag("saveItem")) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * The first-open poster of a Space: its identity and one short slogan, shown once (dismissing it sets
 * onboardingCompletedUtc, which syncs, so another device does not show it again).
 */
@Composable
private fun Poster(template: SpaceTemplate, onStart: () -> Unit) {
    val accent = spaceAccent(template.id)
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize().testTag("spacePoster")) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)).verticalScroll(rememberScrollState()).padding(horizontal = Space.screen * 2),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Spacer(Modifier.height(Space.l))
            Surface(shape = CircleShape, color = accent.copy(alpha = 0.16f), modifier = Modifier.size(120.dp)) {
                Box(contentAlignment = Alignment.Center) { Icon(spaceIcon(template.id), contentDescription = null, tint = accent, modifier = Modifier.size(64.dp)) }
            }
            Spacer(Modifier.height(Space.l * 2))
            Text(templateName(template.id), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
            Spacer(Modifier.height(Space.m))
            Text(templatePoster(template.id), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(Space.l * 2))
            Button(onClick = onStart, modifier = Modifier.heightIn(min = Space.touch).testTag("posterStart")) { Text("Get started") }
            Spacer(Modifier.height(Space.l))
        }
    }
}

/** Renames a Private Space (1–64 characters; empty keeps the template's name). */
@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename Space") },
        text = {
            OutlinedTextField(value = text, onValueChange = { text = it.take(64) }, singleLine = true, label = { Text("Name") },
                modifier = Modifier.fillMaxWidth().testTag("spaceName"))
        },
        confirmButton = { TextButton(onClick = { onSave(text) }, enabled = text.isNotBlank(), modifier = Modifier.testTag("saveSpaceName")) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Export of a Space (BL-094): the person picks where the JSON file goes (system file picker), and only that file is
 * written. There is no share sheet: Private Space content never goes to other apps by itself.
 */
@Composable
private fun rememberExport(vm: SpacesViewModel, spaceId: String, name: String): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = vm.export(spaceId) ?: return@launch
            val ok = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null }.getOrDefault(false)
            }
            vm.exported(ok)
        }
    }
    val fileName = name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "Space" } + ".json"
    return { launcher.launch(fileName) }
}

/** A Space on the navigation rail (wide screens): pinned Spaces follow the four destinations, in their order. */
@Composable
fun PinnedSpaceLabel(config: SpaceConfigEntity) = Text(spaceName(config), maxLines = 1, overflow = TextOverflow.Ellipsis)
