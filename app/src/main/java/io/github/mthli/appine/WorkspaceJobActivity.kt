@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val REFRESH_INTERVAL_MS = 500L
private val CARD_GAP = 12.dp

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
    var usage by remember { mutableStateOf(jobs.usage) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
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
            val (list, current) = withContext(Dispatchers.IO) { jobs.list() to jobs.usage }
            rows = list
            usage = current
            now = System.currentTimeMillis()
            serviceActive = jobs.isActive
            hasSaved = KeepRunningStore(context).all().isNotEmpty()
            delay(REFRESH_INTERVAL_MS)
        }
    }

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scroll.nestedScrollConnection).testTag("jobs-screen"),
        topBar = { PortholeTopBar("Jobs", scroll, onBack) },
        bottomBar = bottomBar,
    ) { padding ->
        JobsContent(
            notify = notify,
            exempt = exempt,
            serviceActive = serviceActive,
            hasSaved = hasSaved,
            rows = rows,
            usage = usage,
            now = now,
            onStop = { jobId ->
                jobs.stopFromHost(jobId)
                rows = jobs.list()
            },
            onCopy = { jobId -> copyOutput(context, jobs.retainedOutput(jobId)) },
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
    usage: JobsUsage,
    now: Long,
    onStop: (String) -> Unit,
    onCopy: (String) -> Unit,
    onNotificationGrant: () -> Unit,
    onAllowBackground: () -> Unit,
    onStartService: () -> Unit,
    onOpenAppSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (active, finished) = rows.partition { !it.status.state.terminal || it.keepRunning }
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        // Finished rows sit closer together than cards do, so each item brings its own gap.
        LazyColumn(
            modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
        ) {
            if (!notify) {
                item("notifications") {
                    Box(Modifier.padding(bottom = CARD_GAP)) {
                        JobNotificationGuidance(onPermissionGrant = onNotificationGrant)
                    }
                }
            }
            if (notify && hasSaved && !serviceActive) {
                item("foreground") {
                    Box(Modifier.padding(bottom = CARD_GAP)) {
                        JobForegroundGuidance(
                            onRetry = onStartService,
                            onOpenAppSettings = onOpenAppSettings,
                        )
                    }
                }
            }
            item("summary") {
                Box(Modifier.padding(bottom = CARD_GAP)) {
                    JobsSummaryCard(usage, hasHistory = finished.isNotEmpty())
                }
            }
            activeJobs(active, now, onStop, onCopy)
            if (!exempt) {
                item("background") {
                    Box(Modifier.padding(bottom = CARD_GAP)) {
                        BackgroundRestrictedCard(onAllow = onAllowBackground, onOpenAppSettings = onOpenAppSettings)
                    }
                }
            }
            finishedJobs(finished, now, onStop, onCopy)
        }
    }
}

private fun LazyListScope.finishedJobs(
    rows: List<WorkspaceJobs.Row>,
    now: Long,
    onStop: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    if (rows.isEmpty()) return
    item("history") {
        Text(
            "Finished",
            modifier = Modifier.padding(vertical = 12.dp).semantics { heading() },
            style = MaterialTheme.typography.titleLargeEmphasized,
        )
    }
    itemsIndexed(rows, key = { _, row -> row.jobId }) { index, row ->
        JobCard(
            row,
            jobTiming(row, now),
            onStop = { onStop(row.keepId ?: row.jobId) },
            onCopy = { onCopy(row.jobId) },
            modifier = Modifier.padding(bottom = ListItemDefaults.SegmentedGap),
            shape = ListItemDefaults.segmentedShapes(index, rows.size).shape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        )
    }
}

private fun LazyListScope.activeJobs(
    rows: List<WorkspaceJobs.Row>,
    now: Long,
    onStop: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    items(rows, key = { it.jobId }) { row ->
        JobCard(
            row,
            jobTiming(row, now),
            onStop = { onStop(row.keepId ?: row.jobId) },
            onCopy = { onCopy(row.jobId) },
            modifier = Modifier.padding(bottom = CARD_GAP),
        )
    }
}

private fun copyOutput(
    context: Context,
    output: String,
) {
    context
        .getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(ClipData.newPlainText("Job output", output))
    // Android 13 and later confirm a copy themselves.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }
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

private fun requestBackgroundExemption(context: Context) {
    if (ignoresBatteryOptimizations(context)) return
    try {
        context.startActivity(batteryExemptionRequest(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        context.startActivity(appSettings(context))
    }
}
