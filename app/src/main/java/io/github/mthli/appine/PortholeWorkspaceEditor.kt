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
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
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
internal fun WorkspaceEditor(
    workspace: WorkspaceUi,
    onClose: () -> Unit,
    onCommandChange: (String) -> Unit,
    onKeepRunningChange: (Boolean) -> Unit,
    onNetworkChange: (Boolean) -> Unit,
    onRun: () -> Unit,
    onDetach: () -> Unit,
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
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
            )
        },
    ) { padding ->
        ScreenColumn(padding) {
            workspace.owner?.let { OwnerCard(it, onDetach) }
            RunCard(
                workspace = workspace,
                onCommandChange = onCommandChange,
                onKeepRunningChange = onKeepRunningChange,
                onNetworkChange = onNetworkChange,
                onRun = onRun,
            )
        }
    }
}

@Composable
private fun OwnerCard(
    owner: AppWorkspaces.OwnerInfo,
    onDetach: () -> Unit,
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
            OutlinedButton(onClick = onDetach, modifier = Modifier.testTag("detach")) {
                Text("Detach")
            }
        }
    }
}

@Composable
private fun RunCard(
    workspace: WorkspaceUi,
    onCommandChange: (String) -> Unit,
    onKeepRunningChange: (Boolean) -> Unit,
    onNetworkChange: (Boolean) -> Unit,
    onRun: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Run a command", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = workspace.command,
            onValueChange = onCommandChange,
            modifier = Modifier.fillMaxWidth().testTag("run-command"),
            label = { Text("Shell command") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { onRun() }),
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(
                checked = workspace.keepRunning,
                onCheckedChange = onKeepRunningChange,
                modifier = Modifier.testTag("keep-running"),
            )
            Text("Keep running: start it again when it ends, and after a reboot")
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(
                checked = workspace.network,
                onCheckedChange = onNetworkChange,
                modifier = Modifier.testTag("network"),
            )
            Text("Network: let commands reach the internet. Turning it off ends open connections")
        }
        Button(
            onClick = onRun,
            enabled = workspace.command.isNotBlank(),
            modifier = Modifier.testTag("run-button"),
        ) {
            Text("Run")
        }
        if (workspace.jobNotificationsRequired) {
            JobNotificationGuidance(onPermissionGrant = onRun)
        } else {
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
