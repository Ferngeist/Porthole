@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

import android.text.format.DateUtils
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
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

/** Keeps an endless line within the width Compose can lay out; Copy still takes all of it. */
private const val MAX_LINE_CHARS = 2000

/**
 * A run or saved command. Running ones preview their last lines; a tap shows more of their output.
 * A [standalone] card sits outside the job lists: it starts open and always names its state.
 */
@Composable
internal fun JobCard(
    row: WorkspaceJobs.Row,
    timing: String,
    onStop: () -> Unit,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.large,
    color: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    standalone: Boolean = false,
) {
    var expanded by rememberSaveable { mutableStateOf(standalone) }
    val output = remember(row.output) { row.output.trimEnd() }
    val showOutput = output.isNotEmpty() && (expanded || !row.status.state.terminal)
    val toggle =
        if (output.isEmpty()) {
            Modifier
        } else {
            Modifier.clickable(onClickLabel = if (expanded) "Hide output" else "Show output") { expanded = !expanded }
        }
    val resize =
        if (standalone) {
            Modifier
        } else {
            Modifier.animateContentSize(MaterialTheme.motionScheme.fastSpatialSpec())
        }
    Surface(
        modifier = modifier.fillMaxWidth().testTag("job-${row.jobId}"),
        shape = shape,
        color = color,
    ) {
        Column(
            modifier = toggle.then(resize).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            JobHeading(row, expanded, expandable = output.isNotEmpty())
            row.status.reason?.let { JobDetail(it) }
            if (showOutput) JobOutput(output, expanded)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                JobStatus(row, timing, standalone)
                JobActions(row, copyable = showOutput, onCopy = onCopy, onStop = onStop)
            }
        }
    }
}

/** Under a "Finished" heading a success shows only its timing; screen readers hear both. */
@Composable
private fun JobStatus(
    row: WorkspaceJobs.Row,
    timing: String,
    standalone: Boolean,
) {
    val state = jobStateLabel(row)
    val succeeded = row.status.exitCode == 0 && !row.keepRunning
    if (succeeded && !standalone && timing.isNotEmpty()) {
        JobDetail(timing, Modifier.semantics { contentDescription = "$state, $timing" })
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            state,
            modifier =
                Modifier
                    .testTag("job-${row.jobId}-state")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMediumEmphasized,
            color = jobStateColor(row.status),
        )
        if (timing.isNotEmpty()) JobDetail(timing)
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
private fun JobDetail(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text,
        modifier = modifier,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Output as the command laid it out: lines never wrap, the well scrolls sideways instead. */
@Composable
private fun JobOutput(
    output: String,
    expanded: Boolean,
) {
    val lines = output.lines().takeLast(if (expanded) Int.MAX_VALUE else PREVIEW_LINES)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
    ) {
        Text(
            lines.joinToString("\n") { it.take(MAX_LINE_CHARS) },
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            softWrap = false,
        )
    }
}

/** Copy goes wherever output shows; Stop only where there is something to stop. */
@Composable
private fun JobActions(
    row: WorkspaceJobs.Row,
    copyable: Boolean,
    onCopy: () -> Unit,
    onStop: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (copyable) {
            TextButton(
                onClick = onCopy,
                shapes = ButtonDefaults.shapes(),
                modifier =
                    Modifier
                        .testTag("job-${row.jobId}-copy")
                        .semantics { contentDescription = "Copy output of ${commandText(row.command)}" },
            ) {
                Text("Copy")
            }
        }
        JobStopButton(row, onStop)
    }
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
        shapes = ButtonDefaults.shapes(),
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
        ended != null -> "${elapsed(ended - started)} · ${ago(ended, now)}"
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
        DateUtils
            .getRelativeTimeSpanString(
                time,
                now,
                DateUtils.MINUTE_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE,
            ).toString()
    }
