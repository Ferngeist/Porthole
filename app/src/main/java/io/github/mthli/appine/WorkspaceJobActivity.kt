@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val REFRESH_INTERVAL_MS = 300L
private const val DISPLAY_JOB_ID_LENGTH = 8

class WorkspaceJobActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
        enableEdgeToEdge()
        setContent {
            PortholeTheme {
                WorkspaceJobsScreen(onBack = { finish() })
            }
        }
    }
}

@Composable
internal fun WorkspaceJobsScreen(
    onBack: (() -> Unit)? = null,
    bottomBar: @Composable () -> Unit = {},
) {
    val context = LocalContext.current
    val jobs = remember(context) { WorkspaceJobs.get(context) }
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf(jobs.list()) }
    var blockedJobId by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var exempt by remember { mutableStateOf(ignoresBatteryOptimizations(context)) }
    var resumed by remember { mutableStateOf(false) }

    fun runAgain(jobId: String) {
        scope.launch {
            val code = jobs.runAgain(jobId).code
            blockedJobId = jobId.takeIf { code == WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED }
            notice = if (blockedJobId == null) startMessage(code) else null
            rows = jobs.list()
        }
    }

    LifecycleResumeEffect(Unit) {
        resumed = true
        rows = jobs.list()
        exempt = ignoresBatteryOptimizations(context)
        onPauseOrDispose { resumed = false }
    }

    LaunchedEffect(resumed) {
        while (resumed) {
            rows = jobs.list()
            delay(REFRESH_INTERVAL_MS)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("jobs-screen"),
        topBar = { JobsTopBar(onBack) },
        bottomBar = bottomBar,
    ) { padding ->
        JobsContent(
            notice = notice,
            blockedJobId = blockedJobId,
            exempt = exempt,
            rows = rows,
            onStop = { jobId ->
                jobs.stopFromHost(jobId)
                rows = jobs.list()
            },
            onRunAgain = ::runAgain,
            onAllowBackground = { requestBackgroundExemption(context) },
            onOpenAppSettings = { context.startActivity(appSettings(context)) },
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
private fun JobsContent(
    notice: String?,
    blockedJobId: String?,
    exempt: Boolean,
    rows: List<WorkspaceJobs.Row>,
    onStop: (String) -> Unit,
    onRunAgain: (String) -> Unit,
    onAllowBackground: () -> Unit,
    onOpenAppSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
            contentPadding = PaddingValues(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            notice?.let { message ->
                item("notice") {
                    Text(
                        message,
                        modifier =
                            Modifier
                                .testTag("jobs-notice")
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (!exempt) {
                item("background") {
                    BackgroundRestrictedCard(onAllow = onAllowBackground, onOpenAppSettings = onOpenAppSettings)
                }
            }

            item("history") {
                Text(
                    "Job history",
                    style = MaterialTheme.typography.headlineMediumEmphasized,
                )
            }

            if (rows.isEmpty()) {
                item("empty") { EmptyJobsCard() }
            } else {
                items(rows, key = { it.jobId }) { row ->
                    JobCard(
                        row = row,
                        notificationsRequired = row.jobId == blockedJobId,
                        onStop = { onStop(row.jobId) },
                        onRunAgain = { onRunAgain(row.jobId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun JobsTopBar(onBack: (() -> Unit)?) {
    TopAppBar(
        title = {
            Text(
                "Jobs",
                style = MaterialTheme.typography.titleLargeEmphasized,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
        },
        colors =
            TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
    )
}

@Composable
internal fun JobNotificationGuidance(onPermissionGrant: () -> Unit) {
    val context = LocalContext.current
    var permissionRequested by rememberSaveable { mutableStateOf(false) }
    val canNotify =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val request =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) onPermissionGrant()
        }
    val settings =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (WorkspaceJobService.notificationsEnabled(context)) onPermissionGrant()
        }
    val onOpenSettings = {
        settings.launch(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        )
    }
    val onRequestPermission = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            request.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    LaunchedEffect(canNotify) {
        if (!canNotify && !permissionRequested) {
            permissionRequested = true
            onRequestPermission()
        }
    }
    JobNotificationCard(canNotify, onOpenSettings, onRequestPermission)
}

@Composable
private fun JobNotificationCard(
    canNotify: Boolean,
    onOpenSettings: () -> Unit,
    onRequestPermission: () -> Unit,
) {
    val explanation =
        if (canNotify) {
            "Allow Porthole's Workspace jobs notifications in Android settings to run this command."
        } else {
            "Allow Porthole to show Workspace jobs notifications so commands can run in the background."
        }
    val primaryLabel = if (canNotify) "Notification settings" else "Allow notifications"
    val onPrimary = if (canNotify) onOpenSettings else onRequestPermission
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("jobs-notifications"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Filled.Warning, contentDescription = null)
                Text(
                    "Notifications required",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Text(explanation, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onPrimary) {
                Text(primaryLabel)
            }
            if (!canNotify) {
                TextButton(
                    onClick = onOpenSettings,
                    colors =
                        ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                ) {
                    Text("Notification settings")
                }
            }
        }
    }
}

/** Battery optimization and OEM managers stop long jobs in the background; Android gives no API for the latter. */
@Composable
private fun BackgroundRestrictedCard(
    onAllow: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("jobs-background"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Background running is restricted", style = MaterialTheme.typography.titleMedium)
            Text(
                "Long jobs can stop when the screen is off. Allow Porthole to run in the background. " +
                    backgroundGuidance(Build.MANUFACTURER),
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = onAllow, modifier = Modifier.testTag("jobs-background-allow")) {
                Text("Allow background running")
            }
            TextButton(onClick = onOpenAppSettings) {
                Text("App settings")
            }
        }
    }
}

@Composable
private fun EmptyJobsCard() {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("jobs-empty"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("No jobs yet", style = MaterialTheme.typography.titleMedium)
            Text(
                "Jobs appear here after you run a command in a workspace.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun JobCard(
    row: WorkspaceJobs.Row,
    notificationsRequired: Boolean,
    onStop: () -> Unit,
    onRunAgain: () -> Unit,
) {
    val state = row.status.state
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("job-${row.jobId}"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "${row.workspaceName}${row.owner?.let { " · ${it.packageName}" }.orEmpty()} · " +
                    row.jobId.take(DISPLAY_JOB_ID_LENGTH),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                jobStateLabel(row),
                modifier =
                    Modifier
                        .testTag("job-${row.jobId}-state")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color =
                    when (state) {
                        WorkspaceJobs.State.UNREACHABLE, WorkspaceJobs.State.FAILED ->
                            MaterialTheme.colorScheme.error
                        WorkspaceJobs.State.EXITED, WorkspaceJobs.State.STOPPED,
                        WorkspaceJobs.State.INTERRUPTED,
                        ->
                            MaterialTheme.colorScheme.onSurfaceVariant
                        else -> MaterialTheme.colorScheme.onSurface
                    },
            )
            row.status.reason?.let { reason ->
                Text(
                    reason,
                    modifier = Modifier.testTag("job-${row.jobId}-reason"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (row.output.isNotEmpty()) {
                Text(
                    row.output,
                    modifier = Modifier.testTag("job-${row.jobId}-output"),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
            }
            JobActions(row, notificationsRequired, onStop, onRunAgain)
        }
    }
}

@Composable
private fun JobActions(
    row: WorkspaceJobs.Row,
    notificationsRequired: Boolean,
    onStop: () -> Unit,
    onRunAgain: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val state = row.status.state
        if ((!state.terminal && state != WorkspaceJobs.State.STOPPING) || row.keepRunning) {
            FilledTonalButton(
                onClick = onStop,
                modifier =
                    Modifier
                        .testTag("job-${row.jobId}-stop")
                        .semantics {
                            contentDescription =
                                "Stop ${row.workspaceName} job ${row.jobId.take(DISPLAY_JOB_ID_LENGTH)}"
                        },
            ) {
                Text(if (state.terminal) "Stop restarting" else "Stop job")
            }
        }
        if (notificationsRequired) {
            JobNotificationGuidance(onPermissionGrant = onRunAgain)
        } else if (row.canRunAgain) {
            OutlinedButton(onClick = onRunAgain, modifier = Modifier.testTag("job-${row.jobId}-again")) {
                Text("Run again")
            }
        }
    }
}

private fun jobStateLabel(row: WorkspaceJobs.Row): String =
    jobStateText(row) + if (row.keepRunning && row.status.state.terminal) " · restarting soon" else ""

private fun jobStateText(row: WorkspaceJobs.Row): String =
    when (row.status.state) {
        WorkspaceJobs.State.STARTING -> "Starting"
        WorkspaceJobs.State.RUNNING -> "Running"
        WorkspaceJobs.State.STOPPING -> "Stopping"
        WorkspaceJobs.State.UNREACHABLE -> "Worker unreachable"
        WorkspaceJobs.State.EXITED -> row.status.exitCode?.let { "Exited ($it)" } ?: "Exited"
        WorkspaceJobs.State.STOPPED -> "Stopped"
        WorkspaceJobs.State.INTERRUPTED -> "Interrupted"
        WorkspaceJobs.State.FAILED -> "Launch failed"
    }

private fun requestBackgroundExemption(context: Context) {
    if (ignoresBatteryOptimizations(context)) return
    try {
        context.startActivity(batteryExemptionRequest(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        context.startActivity(appSettings(context))
    }
}
