@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

/** Running a command leads, with its result under it; what is set once and left alone follows. */
@Composable
internal fun WorkspaceDetails(
    workspace: WorkspaceUi,
    usage: WorkspaceUsage?,
    localPorts: List<LocalPort>,
    onClose: () -> Unit,
    onOpenJobs: () -> Unit,
    onCommandChange: (String) -> Unit,
    onNetworkChange: (Boolean) -> Unit,
    onLocalPortChange: (port: Int, access: LocalPortAccess?) -> Unit,
    onRun: () -> Unit,
    onRetryBlockedRun: () -> Unit,
    onDetach: () -> Unit,
    onDelete: () -> Unit,
) {
    BackHandler(enabled = true, onBack = onClose)

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val editable = !workspace.deleting && workspace.deleteError == null
    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            PortholeTopBar(
                title = workspace.name,
                scrollBehavior = scroll,
                subtitle = usage?.statusText().orEmpty().ifEmpty { "Nothing running" },
                onBack = onClose,
                actions = {
                    TextButton(onClick = onOpenJobs, modifier = Modifier.testTag("open-jobs")) {
                        Text("Jobs")
                    }
                },
            )
        },
    ) { padding ->
        ScreenColumn(padding) {
            RunCard(workspace, onCommandChange, onRun, onRetryBlockedRun, editable)
            workspace.runId?.let { WorkspaceRunResult(it) }
            WorkspaceSettings(workspace, localPorts, onNetworkChange, onLocalPortChange, onDetach, editable)
            DeleteWorkspace(workspace, onDelete)
        }
    }
}

@Composable
private fun RunCard(
    workspace: WorkspaceUi,
    onCommandChange: (String) -> Unit,
    onRun: () -> Unit,
    onRetryBlockedRun: () -> Unit,
    editable: Boolean,
) {
    val focus = LocalFocusManager.current
    // The keyboard would cover the output.
    val run = {
        focus.clearFocus()
        onRun()
    }
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Run command", style = MaterialTheme.typography.titleLargeEmphasized)
            OutlinedTextField(
                value = workspace.command,
                onValueChange = onCommandChange,
                modifier = Modifier.fillMaxWidth().testTag("run-command"),
                enabled = editable,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                label = { Text("Shell command") },
                supportingText = workspace.owner?.let { { Text("This can disrupt ${it.label}.") } },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { run() }),
            )
            RunButton(
                onClick = run,
                enabled = editable && workspace.command.isNotBlank() && workspace.blockedRun == null,
            )
            RunProblem(workspace, onRetryBlockedRun)
        }
    }
}

@Composable
private fun RunButton(
    onClick: () -> Unit,
    enabled: Boolean,
) {
    val height = ButtonDefaults.MediumContainerHeight
    Button(
        onClick = onClick,
        shapes = ButtonDefaults.shapesFor(height),
        modifier = Modifier.fillMaxWidth().heightIn(height).testTag("run-button"),
        enabled = enabled,
        contentPadding = ButtonDefaults.contentPaddingFor(height, hasStartIcon = true),
    ) {
        Icon(
            Icons.Filled.PlayArrow,
            contentDescription = null,
            modifier = Modifier.size(ButtonDefaults.iconSizeFor(height)),
        )
        Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(height)))
        Text("Run", style = ButtonDefaults.textStyleFor(height))
    }
}

/** Why the last command did not start, with the fix when there is one. */
@Composable
private fun RunProblem(
    workspace: WorkspaceUi,
    onRetryBlockedRun: () -> Unit,
) {
    when (workspace.blockedRun) {
        WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED ->
            JobNotificationGuidance(onPermissionGrant = onRetryBlockedRun)
        WorkspaceJobs.StartCode.BATTERY_EXEMPTION_REQUIRED ->
            JobBatteryGuidance(onPermissionGrant = onRetryBlockedRun)
        WorkspaceJobs.StartCode.ACTIVATION_REQUIRED, WorkspaceJobs.StartCode.SERVICE_UNAVAILABLE ->
            JobForegroundGuidance(onRetry = onRetryBlockedRun)
        else -> workspace.runMessage?.let { StatusMessage(it) }
    }
}

@Composable
private fun StatusMessage(text: String) {
    Text(
        text,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun WorkspaceSettings(
    workspace: WorkspaceUi,
    localPorts: List<LocalPort>,
    onNetworkChange: (Boolean) -> Unit,
    onLocalPortChange: (port: Int, access: LocalPortAccess?) -> Unit,
    onDetach: () -> Unit,
    editable: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        SettingsRow(index = 0) {
            OwnerSetting(workspace.owner, onDetach, editable)
        }
        SettingsRow(index = 1) {
            NetworkSetting(workspace.network, onNetworkChange, editable)
        }
        SettingsRow(index = 2) {
            LocalPortSetting(localPorts, onLocalPortChange, editable)
        }
        workspace.settingsMessage?.let { message ->
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { StatusMessage(message) }
        }
    }
}

@Composable
private fun SettingsRow(
    index: Int,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ListItemDefaults.segmentedShapes(index, count = 3).shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        content = content,
    )
}

@Composable
private fun OwnerSetting(
    owner: AppWorkspaces.OwnerInfo?,
    onDetach: () -> Unit,
    editable: Boolean,
) {
    val type = MaterialTheme.typography
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (owner == null) {
            Text("Unowned", style = type.titleMedium)
            Text(
                "Apps can't use this workspace. You can still run commands.",
                style = type.bodyMedium,
                color = quiet,
            )
            return@Column
        }
        Text("Owner", style = type.labelLarge, color = quiet)
        Text(owner.label, style = type.titleMedium)
        Text("${owner.owner.packageName} · key ${owner.key}", style = type.bodySmall, color = quiet)
        Text(
            "Can run commands and connect to ports here. Detaching stops its commands, closes its " +
                "connections and turns off internet access.",
            style = type.bodyMedium,
            color = quiet,
        )
        OutlinedButton(
            onClick = onDetach,
            shapes = ButtonDefaults.shapes(),
            enabled = editable,
            modifier = Modifier.testTag("detach"),
        ) {
            Text("Detach")
        }
    }
}

@Composable
private fun NetworkSetting(
    on: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean,
) {
    Row(
        modifier =
            Modifier
                .toggleable(value = on, enabled = enabled, role = Role.Switch, onValueChange = onChange)
                .testTag("network")
                .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Internet access", style = MaterialTheme.typography.titleMedium)
            Text(
                "Turning this off closes open connections.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun DeleteWorkspace(
    workspace: WorkspaceUi,
    onDelete: () -> Unit,
) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    if (confirm) {
        DeleteDialog(
            name = workspace.name,
            enabled = !workspace.deleting,
            onDismiss = { confirm = false },
            onConfirm = {
                confirm = false
                onDelete()
            },
        )
    }
    when {
        workspace.deleting -> BusyRow("Deleting ${workspace.name}…")
        workspace.deleteError != null ->
            ErrorPanel(
                title = "Couldn't delete workspace",
                message = workspace.deleteError,
                actionLabel = RETRY_LABEL,
                onAction = onDelete,
            )
        else ->
            OutlinedButton(
                onClick = { confirm = true },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.testTag("delete"),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text("Delete workspace")
            }
    }
}

@Composable
private fun DeleteDialog(
    name: String,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (enabled) onDismiss() },
        title = { Text("Delete \"$name\"?") },
        text = { Text("This stops its commands and deletes all its files. It cannot be undone.") },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = enabled,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text("Delete")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = enabled) {
                Text("Cancel")
            }
        },
    )
}
