package com.alondra1.app.features.spaces

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alondra1.app.AppContainer
import com.alondra1.app.data.local.SpaceConfigEntity
import com.alondra1.app.data.local.SpaceItemEntity
import com.alondra1.app.data.local.TagLinkEntity
import com.alondra1.app.data.local.TaskEntity
import com.alondra1.app.data.repository.InvalidTitleException
import com.alondra1.app.domain.SpaceDashboard
import com.alondra1.app.domain.SpaceException
import com.alondra1.app.domain.SpaceRules
import com.alondra1.app.domain.SpaceTemplate
import com.alondra1.app.domain.SpaceTemplates
import com.alondra1.app.domain.TagException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZonedDateTime

data class SpacesUiState(
    val loading: Boolean = true,
    val configs: List<SpaceConfigEntity> = emptyList(),
    val items: List<SpaceItemEntity> = emptyList(),
    val tasks: List<TaskEntity> = emptyList(),
    val links: List<TagLinkEntity> = emptyList(),
    val now: ZonedDateTime = ZonedDateTime.now(),
) {
    val today: LocalDate get() = now.toLocalDate()
    val active: List<SpaceConfigEntity> get() = configs.filter { it.state == "active" && SpaceTemplates.forConfig(it) != null }
    /** Archived Private Spaces (BL-094): they are never in the catalogue, so they come back from here. */
    val archivedPrivate: List<SpaceConfigEntity> get() = configs.filter { it.state == "archived" && it.deletedUtc == null && SpaceTemplates.isPrivate(it) }
    /** Pinned first (by position), then the other active Spaces: Private Spaces, then catalogue order. */
    val ordered: List<SpaceConfigEntity> get() = active.sortedWith(compareBy({ !it.pinned }, { if (it.pinned) it.position else 0.0 },
        { SpaceTemplates.FREE_ORDER.indexOf(it.template) }))
    fun config(id: String) = configs.firstOrNull { it.id == id }
    fun dashboard(config: SpaceConfigEntity): SpaceDashboard =
        SpaceRules.dashboard(config, SpaceTemplates.forConfig(config), tasks, links, items, now)
}

/** The Spaces tab and every Space dashboard; all changes are local first and sync through the outbox. */
class SpacesViewModel(private val container: AppContainer) : ViewModel() {
    private val spaces = container.spaces
    private val _message = MutableStateFlow<String?>(null)
    /** A reason to show once (a refused change), then cleared by [messageShown]. */
    val message: StateFlow<String?> = _message

    val state: StateFlow<SpacesUiState> = combine(
        spaces.observeConfigs(), spaces.observeItems(), container.todo.observeTasks(), container.tags.observeLinks(),
    ) { configs, items, tasks, links ->
        SpacesUiState(false, configs, items, tasks.filter { it.deletedUtc == null }, links, container.time.zonedNow())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SpacesUiState())

    fun messageShown() { _message.value = null }

    private fun run(block: suspend () -> Unit) = viewModelScope.launch {
        try { block() } catch (e: SpaceException) { _message.value = e.message } catch (e: TagException) { _message.value = e.message }
        catch (_: InvalidTitleException) { _message.value = "Enter a title (up to 500 characters)." }
    }

    fun enable(template: SpaceTemplate, name: String, onDone: (String) -> Unit = {}) = run { onDone(spaces.enable(template.id, name).id) }
    fun archive(id: String) = run { spaces.archive(id) }
    fun restore(id: String) = run { spaces.restore(id) }
    fun rename(id: String, name: String) = run { spaces.rename(id, name) }
    /** The Space as a JSON document, for a file the person picked (null after a refusal, which is shown). */
    suspend fun export(id: String): String? = try { spaces.export(id) } catch (e: SpaceException) { _message.value = e.message; null }
    fun exported(ok: Boolean) { _message.value = if (ok) "Space exported." else "The file could not be written. Nothing was exported." }
    fun delete(id: String) = run { spaces.delete(id) }
    fun setPinned(id: String, pinned: Boolean) = run { spaces.setPinned(id, pinned) }
    fun move(id: String, delta: Int) = run { spaces.movePinned(id, delta) }
    fun setShowProgress(id: String, on: Boolean) = run { spaces.setShowProgress(id, on) }
    fun completeOnboarding(id: String) = run { spaces.completeOnboarding(id) }

    fun addTask(id: String, title: String, categoryKey: String?, categoryLabel: String?) = run {
        spaces.addTask(id, title, categoryKey = categoryKey, categoryLabel = categoryLabel)
    }
    fun addExisting(id: String, taskId: String) = run { spaces.addExisting(id, taskId) }
    fun removeTask(id: String, taskId: String) = run { spaces.removeTask(id, taskId) }
    fun toggleComplete(task: TaskEntity) = run { container.todo.setCompleted(task.id, !task.completed) }
    fun toggleImportant(task: TaskEntity) = run { container.todo.setImportant(task.id, !task.important) }

    fun addItem(id: String, type: String, title: String, body: String? = null, year: Int? = null, month: Int? = null, parentId: String? = null) = run {
        spaces.addItem(id, type, title, body = body, year = year, month = month, parentId = parentId)
    }
    fun setAchieved(itemId: String, achieved: Boolean) = run { spaces.setAchieved(itemId, achieved) }
    fun deleteItem(itemId: String) = run { spaces.deleteItem(itemId) }
    /** Only after the person approved exactly these items in the carry-over dialog. */
    fun carryOver(itemIds: List<String>, toYear: Int) = run { spaces.carryOver(itemIds, toYear) }
}
