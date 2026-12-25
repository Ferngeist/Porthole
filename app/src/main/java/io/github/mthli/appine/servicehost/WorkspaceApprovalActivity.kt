@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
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
internal fun WorkspaceApprovalDialog(
    approval: AppWorkspaces.ApprovalInfo,
    onDecide: (Boolean) -> Unit,
) {
    var busy by rememberSaveable { mutableStateOf(false) }
    val decide = { allow: Boolean ->
        busy = true
        onDecide(allow)
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDecide(false) },
        // The app chooses its own name, so the name stays out of the question.
        title = { Text("Allow workspace access?") },
        text = { ApprovalDetails(approval) },
        confirmButton = { ApprovalButtons(enabled = !busy, onDecide = decide) },
        properties = DialogProperties(dismissOnClickOutside = false),
    )
}

@Composable
private fun ApprovalDetails(approval: AppWorkspaces.ApprovalInfo) {
    val type = MaterialTheme.typography
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            rememberAppIcon(approval.packageName)?.let {
                Image(bitmap = it, contentDescription = null, modifier = Modifier.size(56.dp))
            }
            Column {
                Text(
                    approval.label,
                    style = type.titleMediumEmphasized,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(approval.packageName, style = type.bodySmall)
            }
        }
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLowest) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Fact("Workspace: ${approval.workspace}", "The app can run commands and connect to ports here.")
                if (approval.network) {
                    Fact("Internet access", "Allowing access also turns this on for the workspace.")
                }
                Fact("Certificate fingerprint", approval.certDigest, FontFamily.Monospace)
            }
        }
        Text("You can detach the app later in Porthole.", style = type.bodyMedium)
    }
}

@Composable
private fun Fact(
    title: String,
    detail: String,
    font: FontFamily? = null,
) {
    val type = MaterialTheme.typography
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = type.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        Text(
            detail,
            style = if (font == null) type.bodyMedium else type.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontFamily = font,
        )
    }
}

/** Both answers look alike, so the dialog does not push the user towards granting access. */
@Composable
private fun ApprovalButtons(
    enabled: Boolean,
    onDecide: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((label, allow) in listOf("Allow access" to true, "Don’t allow" to false)) {
            FilledTonalButton(
                onClick = { onDecide(allow) },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                enabled = enabled,
            ) {
                Text(label)
            }
        }
    }
}

private const val APPROVAL_ICON_PX = 192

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
