package com.alondra1.app.auth

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.alondra1.app.R
import java.text.NumberFormat

/**
 * Settings → Account & Cloud: how much of the Free plan's hosted data is used (backend PLAN-LIM-01: 10,000 tasks and
 * 50,000,000 bytes per owner in the personal space), from `GET /v1/me/entitlements` `limits` and `usage`. Shown only
 * when the server reports a limit (Free); a paid plan (limits null) shows nothing here. Each meter is one accessible
 * element: its label, the value, and the progress as a range.
 */
@Composable
fun HostedUsageSection(plan: Entitlements) {
    if (!plan.hasHostedLimits) return
    val context = LocalContext.current
    val numbers = NumberFormat.getIntegerInstance()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("hostedUsage")) {
        Text(stringResource(R.string.cloud_usage_title), style = MaterialTheme.typography.titleSmall)
        plan.limitTasks?.let { limit ->
            val used = plan.usedTasks ?: 0
            UsageMeter(stringResource(R.string.cloud_usage_tasks_label),
                stringResource(R.string.cloud_usage_tasks_value, numbers.format(used), numbers.format(limit)), used, limit, "usageTasks")
        }
        plan.limitBytes?.let { limit ->
            val used = plan.usedBytes ?: 0
            UsageMeter(stringResource(R.string.cloud_usage_storage_label),
                stringResource(R.string.cloud_usage_storage_value, Formatter.formatShortFileSize(context, used), Formatter.formatShortFileSize(context, limit)),
                used, limit, "usageStorage")
        }
        Text(stringResource(R.string.cloud_usage_note), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
    }
}

/** The share of a limit that is used, 0..1 (a space over its limit, e.g. after a plan ended, shows full). */
fun usageFraction(used: Long, limit: Long): Float = if (limit <= 0) 0f else (used.toDouble() / limit).coerceIn(0.0, 1.0).toFloat()

@Composable
private fun UsageMeter(label: String, value: String, used: Long, limit: Long, tag: String) {
    val fraction = usageFraction(used, limit)
    val status = when {
        used >= limit -> stringResource(R.string.cloud_usage_full)
        fraction >= 0.9f -> stringResource(R.string.cloud_usage_near)
        else -> null
    }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).testTag(tag).clearAndSetSemantics {
        contentDescription = label
        stateDescription = listOfNotNull(value, status).joinToString(" ")
        progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
    }) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LinearProgressIndicator(
            progress = { fraction },
            color = if (used >= limit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
        status?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                color = if (used >= limit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp))
        }
    }
}
