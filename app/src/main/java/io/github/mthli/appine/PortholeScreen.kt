@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private const val SCREEN_SLIDE_DIVISOR = 8

private enum class PortholeTab(
    val label: String,
    val icon: ImageVector,
) {
    Workspaces("Workspaces", Icons.AutoMirrored.Filled.List),
    Jobs("Jobs", Icons.Filled.PlayArrow),
}

@Composable
internal fun PortholeApp(
    state: PortholeUiState,
    viewModel: PortholeViewModel,
) {
    var tabIndex by rememberSaveable { mutableIntStateOf(PortholeTab.Workspaces.ordinal) }

    LifecycleResumeEffect(viewModel) {
        viewModel.refreshNames()
        onPauseOrDispose { }
    }

    val context = LocalContext.current
    val usage by rememberJobsUsage()
    val localPorts by viewModel.localPorts.collectAsStateWithLifecycle()
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    Box(Modifier.fillMaxSize().imePadding()) {
        AnimatedContent(
            targetState = state.workspace,
            contentKey = { it != null },
            transitionSpec = {
                if (targetState != null) {
                    (slideInHorizontally(spatial) { it / SCREEN_SLIDE_DIVISOR } + fadeIn(effects)) togetherWith
                        (slideOutHorizontally(spatial) { -it / SCREEN_SLIDE_DIVISOR } + fadeOut(effects))
                } else {
                    (slideInHorizontally(spatial) { -it / SCREEN_SLIDE_DIVISOR } + fadeIn(effects)) togetherWith
                        (slideOutHorizontally(spatial) { it / SCREEN_SLIDE_DIVISOR } + fadeOut(effects))
                }
            },
            modifier = Modifier.fillMaxSize(),
            label = "workspace",
        ) { workspace ->
            if (workspace != null) {
                WorkspaceDetails(
                    workspace = workspace,
                    usage = usage.workspaces.find { it.workspaceId == workspace.name },
                    localPorts = localPorts[workspace.name].orEmpty(),
                    onClose = viewModel::closeWorkspace,
                    onOpenJobs = {
                        context.startActivity(Intent(context, WorkspaceJobActivity::class.java))
                    },
                    onCommandChange = viewModel::onCommandChange,
                    onNetworkChange = viewModel::onNetworkChange,
                    onLocalPortChange = viewModel::onLocalPortChange,
                    onRun = viewModel::runCommand,
                    onRetryBlockedRun = viewModel::retryBlockedRun,
                    onDetach = viewModel::detachWorkspace,
                    onDelete = viewModel::deleteWorkspace,
                )
            } else {
                PortholeTabs(
                    state = state,
                    usage = usage,
                    onOpenWorkspace = viewModel::openWorkspace,
                    onRefreshNames = viewModel::refreshNames,
                    tab = PortholeTab.entries[tabIndex],
                    onTab = { next -> tabIndex = next.ordinal },
                )
            }
        }
    }
}

/** The tabbed home shown while no workspace is open; every tab but Workspaces backs out to it. */
@Composable
private fun PortholeTabs(
    state: PortholeUiState,
    usage: JobsUsage,
    onOpenWorkspace: (String) -> Unit,
    onRefreshNames: () -> Unit,
    tab: PortholeTab,
    onTab: (PortholeTab) -> Unit,
) {
    BackHandler(enabled = tab != PortholeTab.Workspaces) {
        onTab(PortholeTab.Workspaces)
    }
    val bottomBar: @Composable () -> Unit = {
        PortholeNavigationBar(selected = tab, running = usage.running(), onSelect = onTab)
    }
    when (tab) {
        PortholeTab.Workspaces ->
            WorkspacesRoute(
                state = state,
                usage = usage,
                onOpenWorkspace = onOpenWorkspace,
                onRefreshNames = onRefreshNames,
                bottomBar = bottomBar,
            )
        PortholeTab.Jobs ->
            WorkspaceJobsScreen(bottomBar = bottomBar)
    }
}

@Composable
private fun PortholeNavigationBar(
    selected: PortholeTab,
    running: Int,
    onSelect: (PortholeTab) -> Unit,
) {
    NavigationBar {
        PortholeTab.entries.forEach { tab ->
            NavigationBarItem(
                selected = tab == selected,
                onClick = { onSelect(tab) },
                icon = {
                    BadgedBox(
                        badge = {
                            if (tab == PortholeTab.Jobs && running > 0) {
                                Badge(
                                    modifier = Modifier.semantics { contentDescription = "$running running" },
                                    containerColor = MaterialTheme.colorScheme.primary,
                                ) {
                                    Text("$running")
                                }
                            }
                        },
                    ) {
                        Icon(tab.icon, contentDescription = null)
                    }
                },
                label = {
                    // Fixed slots can't fit a scaled "Workspaces" at 200%; fit one line.
                    BasicText(
                        tab.label,
                        modifier = Modifier.padding(horizontal = 2.dp),
                        style = MaterialTheme.typography.labelMedium.copy(color = LocalContentColor.current),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        autoSize =
                            TextAutoSize.StepBased(
                                minFontSize = 5.sp,
                                maxFontSize = 12.sp,
                            ),
                    )
                },
            )
        }
    }
}

@Composable
private fun WorkspacesRoute(
    state: PortholeUiState,
    usage: JobsUsage,
    onOpenWorkspace: (String) -> Unit,
    onRefreshNames: () -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scroll.nestedScrollConnection),
        topBar = { PortholeTopBar("Workspaces", scroll) },
        bottomBar = bottomBar,
        snackbarHost = { UpdateSnackbar() },
    ) { padding ->
        ScreenColumn(padding) {
            state.openError?.let { message ->
                ErrorPanel(title = "Couldn't open workspace", message = message)
            }
            WorkspaceList(state, usage, onRefreshNames, onOpenWorkspace)
            AppVersion()
        }
    }
}

@Composable
private fun WorkspaceList(
    state: PortholeUiState,
    usage: JobsUsage,
    onRefreshNames: () -> Unit,
    onOpenWorkspace: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val namesError = state.namesError
        when {
            state.namesLoading -> BusyRow("Loading workspaces…")
            namesError != null ->
                ErrorPanel(
                    title = "Couldn't load workspaces",
                    message = namesError,
                    actionLabel = RETRY_LABEL,
                    onAction = onRefreshNames,
                )
            state.names.isEmpty() ->
                EmptyCard(
                    title = "No workspaces yet",
                    message =
                        "Open a client app and request a workspace. After you allow its request, " +
                            "the workspace appears here.",
                )
            else ->
                Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    state.names.forEachIndexed { index, name ->
                        WorkspaceRow(
                            name = name,
                            owner = state.owners[name],
                            usage = usage.workspaces.find { it.workspaceId == name },
                            opening = state.openingName == name,
                            enabled = state.openingName == null,
                            shape = ListItemDefaults.segmentedShapes(index, state.names.size).shape,
                            onClick = { onOpenWorkspace(name) },
                        )
                    }
                }
        }
    }
}

@Composable
private fun WorkspaceRow(
    name: String,
    owner: AppWorkspaces.OwnerInfo?,
    usage: WorkspaceUsage?,
    opening: Boolean,
    enabled: Boolean,
    shape: Shape,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val badgeIcon =
        remember(owner?.owner?.packageName) {
            owner?.let {
                runCatching {
                    context.packageManager
                        .getApplicationIcon(it.owner.packageName)
                        .toBitmap(48, 48)
                        .asImageBitmap()
                }.getOrNull()
            }
        }
    EntryRow(
        badge = name.take(1).uppercase(),
        badgeIcon = badgeIcon,
        title = name,
        activity = usage?.statusText()?.ifEmpty { null },
        supporting = owner?.let { "Owned by ${it.label}" },
        shape = shape,
        enabled = enabled,
        onClick = onClick,
        trailing = {
            if (opening) {
                LoadingIndicator(modifier = Modifier.size(20.dp))
            } else {
                Chevron()
            }
        },
    )
}
