package io.github.mthli.appine.servicehost

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.drawable.toBitmap
import io.github.mthli.appine.AppWorkspaces
import io.github.mthli.appine.PortholeTheme

class WorkspaceApprovalActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)

        val path = intent.data?.pathSegments.orEmpty()
        if (path.firstOrNull() != "workspace") {
            finish()
            return
        }
        workspaceApproval(path.getOrNull(1))
    }

    private fun workspaceApproval(token: String?) {
        val requestToken =
            token ?: run {
                finish()
                return
            }
        val approval = AppWorkspaces.get(this).approval(requestToken)
        if (approval == null) {
            finish()
            return
        }
        setContent {
            PortholeTheme {
                WorkspaceApprovalDialog(approval) { allow -> decideWorkspace(requestToken, allow) }
            }
        }
    }

    private fun decideWorkspace(
        token: String,
        allow: Boolean,
    ) {
        Thread({
            val ok = AppWorkspaces.get(applicationContext).decide(token, allow)
            runOnUiThread {
                setResult(if (ok) RESULT_OK else RESULT_CANCELED)
                finish()
            }
        }, "porthole-approval").start()
    }

    companion object {
        internal fun workspaceIntent(
            context: Context,
            token: String,
        ): Intent =
            Intent(context, WorkspaceApprovalActivity::class.java).setData(
                Uri
                    .Builder()
                    .scheme("porthole-approval")
                    .appendPath("workspace")
                    .appendPath(token)
                    .build(),
            )
    }
}

@Composable
private fun WorkspaceApprovalDialog(
    approval: AppWorkspaces.ApprovalInfo,
    onDecide: (Boolean) -> Unit,
) {
    var busy by rememberSaveable { mutableStateOf(false) }
    val icon = rememberAppIcon(approval.packageName)
    AlertDialog(
        onDismissRequest = { if (!busy) onDecide(false) },
        title = { Text("Allow workspace access?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    icon?.let {
                        Image(
                            bitmap = it,
                            contentDescription = approval.label,
                            modifier = Modifier.size(48.dp),
                        )
                    }
                    Column {
                        Text(approval.label, style = MaterialTheme.typography.titleMedium)
                        Text(
                            approval.packageName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text("Certificate fingerprint: ${approval.certDigest}")
                Text("Workspace: ${approval.workspace}")
                if (approval.network) {
                    Text("Network: allow this workspace to reach the internet through Porthole.")
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    busy = true
                    onDecide(true)
                },
                enabled = !busy,
            ) {
                Text("Allow access")
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    busy = true
                    onDecide(false)
                },
                enabled = !busy,
            ) {
                Text("Don’t allow")
            }
        },
        properties = DialogProperties(dismissOnClickOutside = false),
    )
}

private const val APPROVAL_ICON_PX = 48

@Composable
private fun rememberAppIcon(packageName: String): ImageBitmap? {
    val context = LocalContext.current
    return remember(packageName) {
        runCatching {
            context.packageManager
                .getApplicationIcon(packageName)
                .toBitmap(APPROVAL_ICON_PX, APPROVAL_ICON_PX)
                .asImageBitmap()
        }.getOrNull()
    }
}
