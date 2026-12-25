@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun WorkspaceDetails(
    workspace: WorkspaceUi,
    usage: WorkspaceUsage?,
    onClose: () -> Unit,
    onOpenJobs: () -> Unit,
    onCommandChange: (String) -> Unit,
    onNetworkChange: (Boolean) -> Unit,
    onRun: () -> Unit,
    onRetryBlockedRun: () -> Unit,
    onDetach: () -> Unit,
    onDelete: () -> Unit,
) {
    BackHandler(enabled = true, onBack = onClose)

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        workspace.name,
                        style = MaterialTheme.typography.titleLargeEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to workspaces",
                        )
                    }
                },
                actions = {
                    TextButton(onClick = onOpenJobs, modifier = Modifier.testTag("open-jobs")) {
                        Text("Jobs")
                    }
                },
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
            )
        },
    ) { padding ->
        ScreenColumn(padding) {
            val owner = workspace.owner
            val editable = !workspace.deleting && workspace.deleteError == null
            if (usage != null) WorkspaceUsageCard(usage, onOpenJobs)
            if (owner != null) OwnerCard(owner, onDetach, editable) else UnownedCard()
            NetworkCard(workspace, onNetworkChange, editable)
            AdvancedCard(
                workspace = workspace,
                onCommandChange = onCommandChange,
                onRun = onRun,
                onRetryBlockedRun = onRetryBlockedRun,
                editable = editable,
            )
            DeleteCard(workspace, onDelete)
        }
    }
}

@Composable
private fun OwnerCard(
    owner: AppWorkspaces.OwnerInfo,
    onDetach: () -> Unit,
    editable: Boolean,
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Owner", style = MaterialTheme.typography.titleMedium)
            Text(owner.label, style = MaterialTheme.typography.titleSmall)
            Text(
                "${owner.owner.packageName} · key ${owner.key}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "This app can run commands and connect to ports in this workspace. Detaching stops its " +
                    "commands and closes its connections.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = onDetach, enabled = editable, modifier = Modifier.testTag("detach")) {
                Text("Detach")
            }
        }
    }
}

@Composable
private fun UnownedCard() {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().testTag("unowned"),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Unowned", style = MaterialTheme.typography.titleMedium)
            Text(
                "No app owns this workspace. You can run diagnostics on it; it is never assigned to an app " +
                    "automatically.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun NetworkCard(
    workspace: WorkspaceUi,
    onNetworkChange: (Boolean) -> Unit,
    enabled: Boolean,
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Network", style = MaterialTheme.typography.titleMedium)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Internet access", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Turning this off ends open connections.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = workspace.network,
                    onCheckedChange = onNetworkChange,
                    enabled = enabled,
                    modifier = Modifier.testTag("network"),
                )
            }
        }
    }
}

@Composable
private fun AdvancedCard(
    workspace: WorkspaceUi,
    onCommandChange: (String) -> Unit,
    onRun: () -> Unit,
    onRetryBlockedRun: () -> Unit,
    editable: Boolean,
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Advanced", style = MaterialTheme.typography.titleMedium)
            Text("Run command", style = MaterialTheme.typography.titleSmall)
            Text(
                "Runs once. Can change files and disrupt the owning app.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = workspace.command,
                onValueChange = onCommandChange,
                modifier = Modifier.fillMaxWidth().testTag("run-command"),
                enabled = editable,
                label = { Text("Shell command") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { onRun() }),
            )
            Button(
                onClick = onRun,
                enabled = editable && workspace.command.isNotBlank() && workspace.blockedRun == null,
                modifier = Modifier.testTag("run-button"),
            ) {
                Text("Run")
            }
            when (workspace.blockedRun) {
                WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED ->
                    JobNotificationGuidance(onPermissionGrant = onRetryBlockedRun)
                WorkspaceJobs.StartCode.BATTERY_EXEMPTION_REQUIRED ->
                    JobBatteryGuidance(onPermissionGrant = onRetryBlockedRun)
                WorkspaceJobs.StartCode.ACTIVATION_REQUIRED, WorkspaceJobs.StartCode.SERVICE_UNAVAILABLE ->
                    JobForegroundGuidance(onRetry = onRetryBlockedRun)
                else ->
                    workspace.runMessage?.let { message ->
                        Text(
                            message,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
            }
        }
    }
}

@Composable
private fun DeleteCard(
    workspace: WorkspaceUi,
    onDelete: () -> Unit,
) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { if (!workspace.deleting) confirm = false },
            title = { Text("Delete \"${workspace.name}\"?") },
            text = {
                Text(
                    "This permanently deletes the workspace \"${workspace.name}\" and all its files. " +
                        "This cannot be undone.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirm = false
                        onDelete()
                    },
                    enabled = !workspace.deleting,
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }, enabled = !workspace.deleting) {
                    Text("Cancel")
                }
            },
        )
    }
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Delete workspace", style = MaterialTheme.typography.titleMedium)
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
                    OutlinedButton(onClick = { confirm = true }, modifier = Modifier.testTag("delete")) {
                        Text("Delete workspace")
                    }
            }
        }
    }
}
