@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private const val PREVIEW_LINES = 3
private const val NEARLY_FULL = 0.85f

/** What is running and how much of the memory workspaces share it holds. */
@Composable
internal fun JobsSummaryCard(usage: JobsUsage) {
    if (usage.workspaces.isEmpty()) {
        EmptyCard(
            title = usage.headline(),
            message = "Commands that you or a connected app run in a workspace appear here.",
        )
        return
    }
    val used = usage.memoryUsed()
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("jobs-summary"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                usage.headline(),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleLargeEmphasized,
            )
            if (used > 0 && usage.memoryPool > 0) MemoryMeter(used, usage.memoryPool)
            if (usage.workspaces.size > 1) {
                usage.workspaces.forEach { workspace ->
                    Text(
                        "${workspace.workspaceId} · ${workspace.statusText()}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun MemoryMeter(
    used: Long,
    pool: Long,
) {
    val share = (used.toFloat() / pool).coerceAtMost(1f)
    val nearlyFull = share >= NEARLY_FULL
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LinearProgressIndicator(
            progress = { share },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Workspace memory" },
            color = if (nearlyFull) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surface,
        )
        Text(
            "${memoryText(used)} of the ${memoryText(pool)} workspaces can use now",
            style = MaterialTheme.typography.bodyMedium,
        )
        if (nearlyFull) {
            Text(
                "Memory is nearly full. Stop a command, or one may be killed.",
                style = MaterialTheme.typography.bodyMediumEmphasized,
            )
        }
    }
}

/** One workspace's activity on its own screen; shown only while there is some. */
@Composable
internal fun WorkspaceUsageCard(
    usage: WorkspaceUsage,
    onOpenJobs: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("workspace-usage"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Active now", style = MaterialTheme.typography.titleMedium)
            Text(usage.statusText(), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onOpenJobs) { Text("View jobs") }
        }
    }
}

/** A run or saved command. Running ones preview their last lines; a tap shows all retained output. */
@Composable
internal fun JobCard(
    row: WorkspaceJobs.Row,
    timing: String,
    onStop: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val output = remember(row.output) { row.output.trimEnd() }
    val toggle =
        if (output.isEmpty()) {
            Modifier
        } else {
            Modifier.clickable(onClickLabel = if (expanded) "Hide output" else "Show output") { expanded = !expanded }
        }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("job-${row.jobId}"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(modifier = toggle.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            JobHeading(row, expanded, expandable = output.isNotEmpty())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    jobStateLabel(row),
                    modifier =
                        Modifier
                            .testTag("job-${row.jobId}-state")
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMediumEmphasized,
                    color = jobStateColor(row.status),
                )
                if (timing.isNotEmpty()) JobDetail(timing)
            }
            row.status.reason?.let { JobDetail(it) }
            JobOutput(output, expanded, preview = !row.status.state.terminal)
            JobStopButton(row, onStop)
        }
    }
}

@Composable
private fun JobHeading(
    row: WorkspaceJobs.Row,
    expanded: Boolean,
    expandable: Boolean,
) {
    val context = LocalContext.current
    val starter =
        remember(row.owner) {
            row.owner?.let { PackageIdentity.label(context.packageManager, it.packageName) } ?: "You"
        }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                commandText(row.command),
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )
            JobDetail("${row.workspaceName} · $starter")
        }
        if (expandable) {
            Icon(
                if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun JobDetail(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun JobOutput(
    output: String,
    expanded: Boolean,
    preview: Boolean,
) {
    if (output.isEmpty() || (!expanded && !preview)) return
    Text(
        if (expanded) output else output.lines().takeLast(PREVIEW_LINES).joinToString("\n"),
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        maxLines = if (expanded) Int.MAX_VALUE else PREVIEW_LINES,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun JobStopButton(
    row: WorkspaceJobs.Row,
    onStop: () -> Unit,
) {
    val state = row.status.state
    if (!row.keepRunning && (state.terminal || state == WorkspaceJobs.State.STOPPING)) return
    val label = if (state.terminal) "Stop restarting" else "Stop"
    FilledTonalButton(
        onClick = onStop,
        modifier =
            Modifier
                .testTag("job-${row.jobId}-stop")
                .semantics { contentDescription = "$label ${commandText(row.command)} in ${row.workspaceName}" },
    ) {
        Text(label)
    }
}

@Composable
private fun jobStateColor(status: WorkspaceJobs.Status): Color =
    when (status.state) {
        WorkspaceJobs.State.UNREACHABLE, WorkspaceJobs.State.FAILED -> MaterialTheme.colorScheme.error
        WorkspaceJobs.State.EXITED ->
            if (status.exitCode == 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
        WorkspaceJobs.State.STOPPED, WorkspaceJobs.State.INTERRUPTED -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.primary
    }

private fun jobStateLabel(row: WorkspaceJobs.Row): String =
    when {
        row.pending -> "Waiting to restart"
        row.keepRunning && row.status.state.terminal -> "${jobStateText(row.status)} · restarting soon"
        else -> jobStateText(row.status)
    }

private fun jobStateText(status: WorkspaceJobs.Status): String =
    when (status.state) {
        WorkspaceJobs.State.STARTING -> "Starting"
        WorkspaceJobs.State.RUNNING -> "Running"
        WorkspaceJobs.State.STOPPING -> "Stopping"
        WorkspaceJobs.State.UNREACHABLE -> "Not responding"
        WorkspaceJobs.State.EXITED ->
            if (status.exitCode == 0) "Finished" else "Exited with code ${status.exitCode ?: "unknown"}"
        WorkspaceJobs.State.STOPPED -> "Stopped"
        WorkspaceJobs.State.INTERRUPTED -> "Interrupted"
        WorkspaceJobs.State.FAILED -> "Couldn't start"
    }

/** How long a live run has been up, or how long a finished one took and when it ended. */
internal fun jobTiming(
    row: WorkspaceJobs.Row,
    now: Long,
): String {
    val started = row.startedAt ?: return ""
    val ended = row.endedAt
    return when {
        !row.status.state.terminal -> elapsed(now - started)
        ended != null -> "took ${elapsed(ended - started)} · ${ago(ended, now)}"
        else -> "started ${ago(started, now)}"
    }
}

private fun elapsed(ms: Long): String = DateUtils.formatElapsedTime(maxOf(0L, ms) / DateUtils.SECOND_IN_MILLIS)

private fun ago(
    time: Long,
    now: Long,
): String =
    if (now - time < DateUtils.MINUTE_IN_MILLIS) {
        "just now"
    } else {
        DateUtils.getRelativeTimeSpanString(time, now, DateUtils.MINUTE_IN_MILLIS).toString()
    }
