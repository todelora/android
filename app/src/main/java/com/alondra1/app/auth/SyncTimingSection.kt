package com.alondra1.app.auth

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alondra1.app.data.sync.SyncPreference
import com.alondra1.app.data.sync.SyncPreferencesStore
import kotlinx.coroutines.launch

/**
 * Settings → Account & Cloud → Sync timing (adaptive sync, BL-098). Shown only when the server offers the
 * `sync.preferences` setting; an older server keeps today's timing and this section stays hidden.
 */
@Composable
fun SyncTimingSection(cloud: com.alondra1.app.AppContainer.Cloud) {
    val store = remember(cloud) { SyncPreferencesStore(cloud.api, cloud.session) }
    val scope = rememberCoroutineScope()
    var stored by remember { mutableStateOf<SyncPreferencesStore.Stored?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val session by cloud.session.state.collectAsStateWithLifecycle()
    LaunchedEffect(session.tenantId) {
        stored = runCatching { store.load() }.getOrNull()
    }
    val current = stored ?: return

    fun choose(next: SyncPreference) {
        if (next == current.preference || saving) return
        saving = true
        error = null
        scope.launch {
            try {
                stored = store.save(next, current.version)
                cloud.adaptive?.requestHeartbeat() // the new policy applies at once, not at the next heartbeat
            } catch (e: ApiException) {
                error = if (e.isNetwork) "Not saved: no connection." else "Not saved. Try again."
            } finally {
                saving = false
            }
        }
    }

    val pref = current.preference
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("syncTiming")) {
        Text("Sync timing", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Column(Modifier.selectableGroup()) {
            ModeRow("Adaptive", "Saves battery. Faster when you use two devices.", pref.mode == SyncPreference.Mode.ADAPTIVE, !saving, "syncModeAdaptive") {
                choose(pref.copy(mode = SyncPreference.Mode.ADAPTIVE))
            }
            ModeRow("Real-time", "Changes appear in seconds. Uses more battery.", pref.mode == SyncPreference.Mode.REALTIME, !saving, "syncModeRealtime") {
                choose(pref.copy(mode = SyncPreference.Mode.REALTIME))
            }
        }
        if (pref.mode == SyncPreference.Mode.ADAPTIVE) {
            Text("Sync every", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
            Row(Modifier.selectableGroup().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                SyncPreference.INTERVALS.forEach { minutes ->
                    val label = if (minutes == 60) "1 h" else "$minutes min"
                    FilterChip(
                        selected = pref.intervalMinutes == minutes,
                        onClick = { choose(pref.copy(intervalMinutes = minutes)) },
                        enabled = !saving,
                        label = { Text(label) },
                        modifier = Modifier.padding(end = 8.dp).testTag("syncInterval$minutes")
                            .semantics { contentDescription = if (minutes == 60) "Every hour" else "Every $minutes minutes" },
                    )
                }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
    }
}

@Composable
private fun ModeRow(title: String, detail: String, selected: Boolean, enabled: Boolean, tag: String, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 8.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.padding(start = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
