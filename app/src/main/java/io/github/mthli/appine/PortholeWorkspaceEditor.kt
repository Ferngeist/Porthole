@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun WorkspaceEditor(
    workspace: WorkspaceUi,
    onClose: () -> Unit,
    onSave: () -> Unit,
    onCheck: () -> Unit,
    onDraftChange: (String) -> Unit,
    onCommandChange: (String) -> Unit,
    onKeepRunningChange: (Boolean) -> Unit,
    onNetworkChange: (Boolean) -> Unit,
    onRun: () -> Unit,
    onDetach: () -> Unit,
) {
    var showDiscardDialog by rememberSaveable(workspace.name) { mutableStateOf(false) }
    val requestClose = {
        when {
            workspace.saving -> Unit
            workspace.dirty -> showDiscardDialog = true
            else -> onClose()
        }
    }
    BackHandler(enabled = true, onBack = requestClose)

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
                    IconButton(onClick = requestClose, enabled = !workspace.saving) {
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
        bottomBar = {
            SaveBar(
                workspace = workspace,
                onSave = onSave,
                modifier = Modifier.navigationBarsPadding(),
            )
        },
    ) { padding ->
        ScreenColumn(padding) {
            workspace.owner?.let { OwnerCard(it, onDetach) }
            AlpineCard(
                alpine = workspace.alpine,
                onCheck = onCheck,
            )
            RunCard(
                workspace = workspace,
                onCommandChange = onCommandChange,
                onKeepRunningChange = onKeepRunningChange,
                onNetworkChange = onNetworkChange,
                onRun = onRun,
            )
            NoteEditor(
                workspace = workspace,
                onDraftChange = onDraftChange,
            )
        }
    }

    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = { Text("Discard this draft?") },
            text = {
                Text("Your workspace and last saved note stay.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDiscardDialog = false
                        onClose()
                    },
                    colors =
                        ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                ) {
                    Text("Discard")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardDialog = false }) {
                    Text("Keep editing")
                }
            },
        )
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
private fun AlpineCard(
    alpine: AlpineUi,
    onCheck: () -> Unit,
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
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Alpine environment", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Local diagnostic for this workspace.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when (alpine) {
                AlpineUi.Idle -> {
                    Text(
                        "Version and architecture haven't been checked yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilledTonalButton(onClick = onCheck) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Check Alpine")
                    }
                }
                AlpineUi.Checking -> BusyRow("Checking Alpine…")
                is AlpineUi.Ready -> {
                    StatusRow("Alpine version", alpine.version)
                    StatusRow("Architecture", alpine.architecture)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            "Alpine is responding.",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    TextButton(onClick = onCheck) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Check again")
                    }
                }
                is AlpineUi.Failed ->
                    ErrorPanel(
                        title = "Couldn't check Alpine",
                        message = alpine.message,
                        actionLabel = "Try again",
                        onAction = onCheck,
                    )
            }
        }
    }
}

@Composable
private fun StatusRow(
    label: String,
    value: String,
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MaterialTheme.typography.titleSmall,
            textAlign = TextAlign.End,
        )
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

@Composable
private fun NoteEditor(
    workspace: WorkspaceUi,
    onDraftChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Workspace note", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (workspace.dirty) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        Icons.Filled.Edit,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        "Unsaved",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
        }
        Text(
            "Saved with this workspace, not in shared phone storage.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = workspace.draftNote,
            onValueChange = onDraftChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Note") },
            minLines = 8,
            maxLines = 16,
            isError = workspace.overNoteLimit || workspace.saveError != null,
            supportingText = {
                val counter =
                    if (workspace.overNoteLimit) {
                        "${workspace.noteBytes} / ${LocalWorkspace.MAX_NOTE_BYTES} bytes — " +
                            "remove ${workspace.noteBytes - LocalWorkspace.MAX_NOTE_BYTES} to save."
                    } else {
                        "${workspace.noteBytes} / ${LocalWorkspace.MAX_NOTE_BYTES} bytes"
                    }
                Text(
                    counter,
                    color =
                        if (workspace.overNoteLimit) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
        )
        val saveError = workspace.saveError
        if (saveError != null) {
            ErrorPanel(
                title = "Couldn't save the note",
                message = saveError,
            )
        }
    }
}

@Composable
private fun SaveBar(
    workspace: WorkspaceUi,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 3.dp,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SaveStatus(workspace)
                if (workspace.canSave) {
                    Text(
                        "Not kept until you save.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(
                onClick = onSave,
                enabled = workspace.canSave,
            ) {
                if (workspace.saving) {
                    LoadingIndicator(modifier = Modifier.size(18.dp))
                } else {
                    Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text(if (workspace.saving) "Saving" else "Save")
            }
        }
    }
}

private val WorkspaceUi.canSave: Boolean
    get() = dirty && !saving && !overNoteLimit

@Composable
private fun SaveStatus(workspace: WorkspaceUi) {
    val status =
        when {
            workspace.saving -> "Saving…"
            workspace.saveError != null -> "Not saved"
            workspace.overNoteLimit -> "Note too long"
            workspace.dirty -> "Unsaved changes"
            else -> "All changes saved"
        }
    Text(
        status,
        style = MaterialTheme.typography.labelLarge,
        color =
            when {
                workspace.saveError != null || workspace.overNoteLimit -> MaterialTheme.colorScheme.error
                workspace.dirty || workspace.saving -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
