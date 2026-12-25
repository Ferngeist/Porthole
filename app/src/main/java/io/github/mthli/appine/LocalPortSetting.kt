@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri

/** Opens the workspace's server ports to a browser on this phone or, when asked, on its network. */
@Composable
internal fun LocalPortSetting(
    ports: List<LocalPort>,
    onChange: (port: Int, access: LocalPortAccess?) -> Unit,
    enabled: Boolean,
) {
    var entered by rememberSaveable { mutableStateOf("") }
    var network by rememberSaveable { mutableStateOf(false) }
    val port = entered.toIntOrNull()?.takeIf { it in 1..WorkspacePortUri.MAX_PORT }
    val submit = {
        if (port != null) {
            onChange(port, if (network) LocalPortAccess.NETWORK else LocalPortAccess.PHONE)
            entered = ""
        }
    }
    val submitToNetwork = rememberNetworkPermission(onGrant = submit)
    val open = { if (network) submitToNetwork() else submit() }
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("External access", style = MaterialTheme.typography.titleMedium)
        Text(
            "Open a port to reach a server running here. Any app on this phone can connect while it's open.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ports.forEach { OpenPort(it, onClose = { onChange(it.port, null) }) }
        OutlinedTextField(
            value = entered,
            onValueChange = { entered = it },
            modifier = Modifier.fillMaxWidth().testTag("local-port"),
            enabled = enabled,
            label = { Text("Port") },
            isError = entered.isNotEmpty() && port == null,
            supportingText = { Text("1 to ${WorkspacePortUri.MAX_PORT}") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (port != null) open() }),
        )
        NetworkAccess(network, onChange = { network = it }, enabled)
        OutlinedButton(
            onClick = open,
            shapes = ButtonDefaults.shapes(),
            enabled = enabled && port != null,
            modifier = Modifier.testTag("open-local-port"),
        ) {
            Text("Open port")
        }
    }
}

@Composable
private fun NetworkAccess(
    on: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean,
) {
    Row(
        modifier =
            Modifier
                .toggleable(value = on, enabled = enabled, role = Role.Switch, onValueChange = onChange)
                .testTag("local-port-network"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Allow other devices", style = MaterialTheme.typography.titleSmall)
            Text(
                "Anyone on your Wi-Fi or Ethernet network can connect. The connection isn't encrypted.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun OpenPort(
    port: LocalPort,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    Column {
        Text(
            "Port ${port.port} · " + if (port.onNetwork()) "Your network" else "This phone",
            style = MaterialTheme.typography.labelLarge,
        )
        SelectionContainer {
            Text(port.url(), style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { browse(context, port.url()) }) { Text("Open in browser") }
            TextButton(
                onClick = onClose,
                modifier = Modifier.semantics { contentDescription = "Close port ${port.port}" },
            ) {
                Text("Close")
            }
        }
    }
}

internal fun browse(
    context: Context,
    url: String,
) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    } catch (_: ActivityNotFoundException) {
        toast(context, "No browser is installed.")
    }
}

/** Runs [onGrant] at once when Porthole may use the local network, else after asking; Android 17 added the permission. */
@Composable
private fun rememberNetworkPermission(onGrant: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) onGrant() else toast(context, "Allow Nearby devices for Porthole in Android settings.")
        }
    return {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
        ) {
            launcher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else {
            onGrant()
        }
    }
}

private fun toast(
    context: Context,
    text: String,
) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
