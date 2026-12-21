@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.mthli.appine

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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap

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
    var creating by rememberSaveable { mutableStateOf(false) }

    // The editor is driven only by the opened workspace, so close the create form on success.
    val hasWorkspace = state.workspace != null
    LaunchedEffect(hasWorkspace) {
        if (hasWorkspace) creating = false
    }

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
                WorkspaceEditor(
                    workspace = workspace,
                    onClose = viewModel::closeWorkspace,
                    onSave = viewModel::save,
                    onCheck = viewModel::checkAlpine,
                    onDraftChange = viewModel::onDraftChange,
                    onCommandChange = viewModel::onCommandChange,
                    onKeepRunningChange = viewModel::onKeepRunningChange,
                    onNetworkChange = viewModel::onNetworkChange,
                    onRun = viewModel::runCommand,
                    onDetach = viewModel::detachWorkspace,
                )
            } else {
                PortholeTabs(
                    state = state,
                    onNewNameChange = viewModel::onNewNameChange,
                    onOpenWorkspace = viewModel::openWorkspace,
                    onRefreshNames = viewModel::refreshNames,
                    tab = PortholeTab.entries[tabIndex],
                    onTab = { next ->
                        tabIndex = next.ordinal
                        creating = false
                    },
                    creating = creating,
                    onCreatingChange = { creating = it },
                )
            }
        }
    }
}

/** The tabbed home shown while no workspace is open; every tab but Workspaces backs out to it. */
@Composable
private fun PortholeTabs(
    state: PortholeUiState,
    onNewNameChange: (String) -> Unit,
    onOpenWorkspace: (String) -> Unit,
    onRefreshNames: () -> Unit,
    tab: PortholeTab,
    onTab: (PortholeTab) -> Unit,
    creating: Boolean,
    onCreatingChange: (Boolean) -> Unit,
) {
    BackHandler(enabled = tab != PortholeTab.Workspaces) {
        onTab(PortholeTab.Workspaces)
    }
    val bottomBar: @Composable () -> Unit = {
        PortholeNavigationBar(selected = tab, onSelect = onTab)
    }
    when (tab) {
        PortholeTab.Workspaces ->
            WorkspacesRoute(
                state = state,
                onNewNameChange = onNewNameChange,
                onOpenWorkspace = onOpenWorkspace,
                onRefreshNames = onRefreshNames,
                creating = creating,
                onCreatingChange = onCreatingChange,
                bottomBar = bottomBar,
            )
        PortholeTab.Jobs ->
            WorkspaceJobsScreen(
                onBack = { onTab(PortholeTab.Workspaces) },
                bottomBar = bottomBar,
            )
    }
}

@Composable
private fun PortholeNavigationBar(
    selected: PortholeTab,
    onSelect: (PortholeTab) -> Unit,
) {
    NavigationBar {
        PortholeTab.entries.forEach { tab ->
            NavigationBarItem(
                selected = tab == selected,
                onClick = { onSelect(tab) },
                icon = { Icon(tab.icon, contentDescription = null) },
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
    onNewNameChange: (String) -> Unit,
    onOpenWorkspace: (String) -> Unit,
    onRefreshNames: () -> Unit,
    creating: Boolean,
    onCreatingChange: (Boolean) -> Unit,
    bottomBar: @Composable () -> Unit,
) {
    if (creating) {
        CreateWorkspaceScreen(
            state = state,
            onNewNameChange = onNewNameChange,
            onOpenWorkspace = onOpenWorkspace,
            onBack = { onCreatingChange(false) },
        )
        return
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "Porthole",
                        style = MaterialTheme.typography.titleLargeEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
            )
        },
        bottomBar = bottomBar,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { onCreatingChange(true) },
                modifier = Modifier.semantics { contentDescription = "New workspace" },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("New workspace") },
            )
        },
    ) { padding ->
        ScreenColumn(padding) {
            ScreenHeading(
                title = "Workspaces",
                subtitle = "Alpine environments on this phone.",
            )
            WorkspaceList(state, onRefreshNames, onOpenWorkspace)
            // Keep the last row clear of the extended floating action button.
            Spacer(Modifier.height(72.dp))
        }
    }
}

@Composable
private fun CreateWorkspaceScreen(
    state: PortholeUiState,
    onNewNameChange: (String) -> Unit,
    onOpenWorkspace: (String) -> Unit,
    onBack: () -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val nameError = workspaceNameError(state.newName)
    val canCreate = state.newName.trim().isNotEmpty() && nameError == null
    val opening = state.openingName != null
    val exists = state.newName.trim() in state.names
    BackHandler(onBack = onBack)

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "New workspace",
                        style = MaterialTheme.typography.titleLargeEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !opening) {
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
            ScreenHeading(
                title = "Choose a name",
                subtitle = "If the name is taken, Porthole opens that workspace instead.",
            )
            OutlinedTextField(
                value = state.newName,
                onValueChange = onNewNameChange,
                modifier = Modifier.fillMaxWidth(),
                enabled = !opening,
                label = { Text("Workspace name") },
                placeholder = { Text("my-project") },
                singleLine = true,
                isError = state.openError != null || nameError != null,
                supportingText = {
                    Text(state.openError ?: nameError ?: WORKSPACE_NAME_RULE)
                },
                keyboardOptions =
                    KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Done,
                    ),
                keyboardActions =
                    KeyboardActions(
                        onDone = {
                            if (canCreate && !opening) {
                                keyboard?.hide()
                                onOpenWorkspace(state.newName)
                            }
                        },
                    ),
            )
            CreateWorkspaceAction(state, canCreate, opening, exists) { onOpenWorkspace(state.newName) }
        }
    }
}

@Composable
private fun CreateWorkspaceAction(
    state: PortholeUiState,
    canCreate: Boolean,
    opening: Boolean,
    exists: Boolean,
    onOpenWorkspace: () -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    Button(
        onClick = {
            keyboard?.hide()
            onOpenWorkspace()
        },
        modifier = Modifier.fillMaxWidth(),
        enabled = canCreate && !opening,
    ) {
        Icon(
            if (exists) Icons.AutoMirrored.Filled.KeyboardArrowRight else Icons.Filled.Add,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(if (exists) "Open workspace" else "Create workspace")
    }
    state.openingName?.let { openingName ->
        val verb = if (openingName in state.names) "Opening" else "Creating"
        BusyRow("$verb $openingName…")
    }
}

@Composable
private fun WorkspaceList(
    state: PortholeUiState,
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
                    message = "Create one to keep a separate Alpine environment and note.",
                )
            else ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column {
                        state.names.forEachIndexed { index, name ->
                            WorkspaceRow(
                                name = name,
                                owner = state.owners[name],
                                opening = state.openingName == name,
                                enabled = state.openingName == null,
                                onClick = { onOpenWorkspace(name) },
                            )
                            if (index != state.names.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 76.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                )
                            }
                        }
                    }
                }
        }
    }
}

@Composable
private fun WorkspaceRow(
    name: String,
    owner: AppWorkspaces.OwnerInfo?,
    opening: Boolean,
    enabled: Boolean,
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
        badgeContainer = MaterialTheme.colorScheme.primaryContainer,
        badgeContent = MaterialTheme.colorScheme.onPrimaryContainer,
        title = name,
        supporting = owner?.let { "Owned by ${it.label}" },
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
