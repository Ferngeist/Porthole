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
import androidx.activity.result.ActivityResultLauncher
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
    var active by remember { mutableStateOf(jobs.isActive()) }
    var rows by remember { mutableStateOf(jobs.list()) }
    var notificationHelp by remember {
        mutableStateOf(!WorkspaceJobService.notificationsEnabled(context))
    }
    var notice by remember { mutableStateOf<String?>(null) }
    var exempt by remember { mutableStateOf(ignoresBatteryOptimizations(context)) }
    var resumed by remember { mutableStateOf(false) }
    val canNotify =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val requestNotifications =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) {
            notificationHelp = !WorkspaceJobService.notificationsEnabled(context)
        }

    fun openNotificationSettings() {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    fun activate() {
        if (!canNotify) {
            requestNotificationPermission(requestNotifications)
            return
        }
        if (!WorkspaceJobService.notificationsEnabled(context)) {
            notificationHelp = true
            return
        }
        try {
            context.startForegroundService(Intent(context, WorkspaceJobService::class.java))
            notice = "Activation requested."
            requestBackgroundExemption(context)
        } catch (_: IllegalStateException) {
            notice = "Porthole couldn't activate jobs. Keep this screen open and retry."
        }
    }

    LifecycleResumeEffect(Unit) {
        resumed = true
        active = jobs.isActive()
        rows = jobs.list()
        notificationHelp = !WorkspaceJobService.notificationsEnabled(context)
        exempt = ignoresBatteryOptimizations(context)
        if (active) notice = null
        onPauseOrDispose { resumed = false }
    }

    LaunchedEffect(resumed) {
        while (resumed) {
            val nowActive = jobs.isActive()
            val nowRows = jobs.list()
            active = nowActive
            rows = nowRows
            if (nowActive) notice = null
            delay(REFRESH_INTERVAL_MS)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("jobs-screen"),
        topBar = { JobsTopBar(onBack) },
        bottomBar = bottomBar,
    ) { padding ->
        JobsContent(
            active = active,
            notice = notice,
            notificationHelp = notificationHelp,
            canNotify = canNotify,
            exempt = exempt,
            rows = rows,
            onActivate = { activate() },
            onOpenSettings = { openNotificationSettings() },
            onRequestPermission = { requestNotificationPermission(requestNotifications) },
            onStop = { jobId ->
                jobs.stopFromHost(jobId)
                rows = jobs.list()
            },
            onRunAgain = { jobId ->
                notice = startMessage(jobs.runAgain(jobId).code)
                rows = jobs.list()
            },
            onAllowBackground = { requestBackgroundExemption(context) },
            onOpenAppSettings = { context.startActivity(appSettings(context)) },
            modifier = Modifier.padding(padding),
        )
    }
}

/** Stateless jobs list: activation status, notification guidance, then history newest first. */
@Composable
private fun JobsContent(
    active: Boolean,
    notice: String?,
    notificationHelp: Boolean,
    canNotify: Boolean,
    exempt: Boolean,
    rows: List<WorkspaceJobs.Row>,
    onActivate: () -> Unit,
    onOpenSettings: () -> Unit,
    onRequestPermission: () -> Unit,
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
            item("hero") {
                JobsHeroCard(active = active, onActivate = onActivate)
            }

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

            if (!active && notificationHelp) {
                item("notifications") {
                    NotificationsRequiredCard(
                        canNotify = canNotify,
                        onOpenSettings = onOpenSettings,
                        onRequestPermission = onRequestPermission,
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
                    JobCard(row = row, onStop = { onStop(row.jobId) }, onRunAgain = { onRunAgain(row.jobId) })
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

/** Foreground-service status; activation is offered only while jobs are inactive. */
@Composable
private fun JobsHeroCard(
    active: Boolean,
    onActivate: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("jobs-hero"),
        shape = MaterialTheme.shapes.extraLarge,
        color =
            if (active) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        contentColor =
            if (active) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                if (active) "Jobs active" else "Jobs inactive",
                style = MaterialTheme.typography.titleLargeEmphasized,
            )
            Text(
                if (active) {
                    "Run commands from a workspace."
                } else {
                    "Activate to run commands from a workspace."
                },
                style = MaterialTheme.typography.bodyLarge,
            )
            if (!active) {
                OutlinedButton(
                    onClick = onActivate,
                    modifier =
                        Modifier
                            .testTag("jobs-activate")
                            .semantics { contentDescription = "Activate workspace jobs" },
                ) {
                    Text("Activate jobs")
                }
            }
        }
    }
}

/**
 * Jobs need the foreground notification. Without the runtime permission the primary action asks
 * for it; once granted but disabled, only Android settings can turn the channel back on.
 */
@Composable
private fun NotificationsRequiredCard(
    canNotify: Boolean,
    onOpenSettings: () -> Unit,
    onRequestPermission: () -> Unit,
) {
    val explanation =
        if (canNotify) {
            "In Android settings, allow Porthole's Workspace jobs notifications. " +
                "Return and tap Activate jobs."
        } else {
            "Allow Porthole to show Workspace jobs notifications, then tap Activate jobs."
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
                "${row.workspaceName} · ${row.jobId.take(DISPLAY_JOB_ID_LENGTH)}",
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
            if (row.canRunAgain) {
                OutlinedButton(onClick = onRunAgain, modifier = Modifier.testTag("job-${row.jobId}-again")) {
                    Text("Run again")
                }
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

/** POST_NOTIFICATIONS is a runtime permission only from Android 13; earlier, notifications need none. */
private fun requestNotificationPermission(launcher: ActivityResultLauncher<String>) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

/** Asks once per activation; refusing it leaves jobs usable, only less likely to survive the background. */
private fun requestBackgroundExemption(context: Context) {
    if (ignoresBatteryOptimizations(context)) return
    try {
        context.startActivity(batteryExemptionRequest(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        context.startActivity(appSettings(context))
    }
}
