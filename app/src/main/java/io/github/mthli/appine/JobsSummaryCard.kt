@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp

private const val NEARLY_FULL = 0.85f

/** What is running and how much of the memory workspaces share it holds. */
@Composable
internal fun JobsSummaryCard(
    usage: JobsUsage,
    hasHistory: Boolean,
) {
    if (usage.workspaces.isEmpty()) {
        EmptyCard(
            title = usage.headline(),
            message = "Commands run by you or a connected app appear here.".takeUnless { hasHistory },
        )
        return
    }
    val share = usage.memoryShare()
    val nearlyFull = share >= NEARLY_FULL
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("jobs-summary"),
        shape = MaterialTheme.shapes.extraLarge,
        color = if (nearlyFull) colors.errorContainer else colors.primaryContainer,
        contentColor = if (nearlyFull) colors.onErrorContainer else colors.onPrimaryContainer,
    ) {
        Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SummaryHeadline(usage.headline(), prominent = share == 0f)
            if (share > 0f) MemoryMeter(usage.memoryOfPool(), share)
            if (nearlyFull) MemoryWarning()
            if (usage.workspaces.size > 1) WorkspaceBreakdown(usage.workspaces)
        }
    }
}

/** Leads the card itself until there is a memory figure to do so. */
@Composable
private fun SummaryHeadline(
    text: String,
    prominent: Boolean,
) {
    val type = MaterialTheme.typography
    Text(
        text,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = if (prominent) type.headlineMediumEmphasized else type.titleMediumEmphasized,
    )
}

@Composable
private fun MemoryMeter(
    text: String,
    share: Float,
) {
    val figure = MaterialTheme.typography.displayMediumEmphasized.toSpanStyle()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            buildAnnotatedString {
                withStyle(figure) { append(text.substringBefore(' ')) }
                append(' ')
                append(text.substringAfter(' '))
            },
            // Each line takes its own height, so a wrapped unit at large font sizes stays close to the figure.
            style = MaterialTheme.typography.titleLarge.copy(lineHeight = TextUnit.Unspecified),
        )
        LinearProgressIndicator(
            progress = { share },
            modifier = Modifier.fillMaxWidth().height(12.dp).semantics { contentDescription = "Workspace memory" },
            color = LocalContentColor.current,
            trackColor = MaterialTheme.colorScheme.surface,
        )
    }
}

@Composable
private fun MemoryWarning() {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.Warning, contentDescription = null)
        Text("Memory nearly full. Commands may be killed.", style = MaterialTheme.typography.bodyMediumEmphasized)
    }
}

@Composable
private fun WorkspaceBreakdown(workspaces: List<WorkspaceUsage>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        workspaces.forEach { workspace ->
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(workspace.workspaceId, style = MaterialTheme.typography.bodyMediumEmphasized)
                Text(workspace.statusText(), style = MaterialTheme.typography.bodyMedium)
            }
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
        Row(
            modifier = Modifier.clickable(onClickLabel = "View jobs", onClick = onOpenJobs).padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                usage.statusText(),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
            )
            Chevron()
        }
    }
}
