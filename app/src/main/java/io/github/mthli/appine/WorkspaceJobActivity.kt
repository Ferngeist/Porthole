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
    var rows by remember { mutableStateOf(jobs.list()) }
    var notify by remember { mutableStateOf(WorkspaceJobService.notificationsEnabled(context)) }
    var exempt by remember { mutableStateOf(ignoresBatteryOptimizations(context)) }
    var serviceActive by remember { mutableStateOf(jobs.isActive) }
    var hasSaved by remember { mutableStateOf(KeepRunningStore(context).all().isNotEmpty()) }
    var resumed by remember { mutableStateOf(false) }

    LifecycleResumeEffect(Unit) {
        resumed = true
        WorkspaceJobService.resumeKeepRunning(context)
        rows = jobs.list()
        notify = WorkspaceJobService.notificationsEnabled(context)
        exempt = ignoresBatteryOptimizations(context)
        serviceActive = jobs.isActive
        hasSaved = KeepRunningStore(context).all().isNotEmpty()
        onPauseOrDispose { resumed = false }
    }

    LaunchedEffect(resumed) {
        while (resumed) {
            rows = jobs.list()
            serviceActive = jobs.isActive
            hasSaved = KeepRunningStore(context).all().isNotEmpty()
            delay(REFRESH_INTERVAL_MS)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("jobs-screen"),
        topBar = { JobsTopBar(onBack) },
        bottomBar = bottomBar,
    ) { padding ->
        JobsContent(
            notify = notify,
            exempt = exempt,
            serviceActive = serviceActive,
            hasSaved = hasSaved,
            rows = rows,
            onStop = { jobId ->
                jobs.stopFromHost(jobId)
                rows = jobs.list()
            },
            onNotificationGrant = {
                notify = WorkspaceJobService.notificationsEnabled(context)
                rows = jobs.list()
                WorkspaceJobService.resumeKeepRunning(context)
            },
            onAllowBackground = { requestBackgroundExemption(context) },
            onStartService = {
                WorkspaceJobService.requestForegroundFromVisible(context)
                rows = jobs.list()
            },
            onOpenAppSettings = { context.startActivity(appSettings(context)) },
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
private fun JobsContent(
    notify: Boolean,
    exempt: Boolean,
    serviceActive: Boolean,
    hasSaved: Boolean,
    rows: List<WorkspaceJobs.Row>,
    onStop: (String) -> Unit,
    onNotificationGrant: () -> Unit,
    onAllowBackground: () -> Unit,
    onStartService: () -> Unit,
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
            if (!notify) {
                item("notifications") {
                    JobNotificationGuidance(onPermissionGrant = onNotificationGrant)
                }
            }
            if (notify && hasSaved && !serviceActive) {
                item("foreground") {
                    JobForegroundGuidance(
                        onRetry = onStartService,
                        onOpenAppSettings = onOpenAppSettings,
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
                        onStop = { onStop(row.keepId ?: row.jobId) },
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

/** Foreground service activation guidance, distinct from notification permission and battery exemption. */
@Composable
internal fun JobForegroundGuidance(
    onRetry: () -> Unit,
    onOpenAppSettings: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
    val openSettings = onOpenAppSettings ?: { settings.launch(applicationSettings(context)) }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("jobs-foreground"),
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
                Text("Foreground service required", style = MaterialTheme.typography.titleMedium)
            }
            Text(
                "Android blocked Porthole from starting its workspace job service. Allow Porthole to run in " +
                    "the background in app settings, then retry.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = onRetry, modifier = Modifier.testTag("jobs-foreground-retry")) {
                Text(RETRY_LABEL)
            }
            TextButton(
                onClick = openSettings,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
            ) {
                Text("App settings")
            }
        }
    }
}

/** Battery exemption guidance for a command blocked by keep-running requirements. */
@Composable
internal fun JobBatteryGuidance(onPermissionGrant: () -> Unit) {
    val context = LocalContext.current
    val allow =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (ignoresBatteryOptimizations(context)) onPermissionGrant()
        }
    val settings =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (ignoresBatteryOptimizations(context)) onPermissionGrant()
        }
    val onAllow = {
        try {
            allow.launch(batteryExemptionRequest(context))
        } catch (_: ActivityNotFoundException) {
            settings.launch(applicationSettings(context))
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("jobs-battery"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Background running required", style = MaterialTheme.typography.titleMedium)
            Text(
                "Keep-running commands need Porthole exempt from battery optimization. " +
                    backgroundGuidance(Build.MANUFACTURER),
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = onAllow, modifier = Modifier.testTag("jobs-battery-allow")) {
                Text("Allow background running")
            }
            TextButton(onClick = { settings.launch(applicationSettings(context)) }) {
                Text("App settings")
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
    onStop: () -> Unit,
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
                "${row.workspaceName} · ${row.owner?.packageName ?: "User"} · " +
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
            JobActions(row, onStop)
        }
    }
}

@Composable
private fun JobActions(
    row: WorkspaceJobs.Row,
    onStop: () -> Unit,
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
    }
}

private fun jobStateLabel(row: WorkspaceJobs.Row): String =
    when {
        row.pending -> "Pending restart"
        row.keepRunning && row.status.state.terminal -> "${jobStateText(row)} · restarting soon"
        else -> jobStateText(row)
    }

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
