package io.github.mthli.appine

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

internal data class PortholeUiState(
    val names: List<String> = emptyList(),
    /** App-owned workspaces with their owner's display identity. */
    val owners: Map<String, AppWorkspaces.OwnerInfo> = emptyMap(),
    val namesLoading: Boolean = true,
    val namesError: String? = null,
    val openingName: String? = null,
    val openError: String? = null,
    val workspace: WorkspaceUi? = null,
)

internal data class WorkspaceUi(
    val name: String,
    val owner: AppWorkspaces.OwnerInfo? = null,
    val command: String = "",
    /** Whether the workspace may reach the internet through Porthole. */
    val network: Boolean = false,
    val runMessage: String? = null,
    /** The outcome of the last owner or internet change, shown beside those settings. */
    val settingsMessage: String? = null,
    /** A start refusal that needs an explicit user action before the same command retries once. */
    val blockedRun: WorkspaceJobs.StartCode? = null,
    /** The last command started from this screen, shown there until the workspace is closed. */
    val runId: String? = null,
    val deleting: Boolean = false,
    val deleteError: String? = null,
)

internal class PortholeViewModel(
    application: Application,
    private val saved: SavedStateHandle,
) : AndroidViewModel(application) {
    private val workspace = LocalWorkspace(application)
    private val networkSwitch = WorkspaceNetworkSwitch(application)
    private val _state = MutableStateFlow(PortholeUiState(workspace = restoredWorkspace()))
    val state: StateFlow<PortholeUiState> = _state.asStateFlow()
    val localPorts: StateFlow<Map<String, List<LocalPort>>>
        get() = WorkspaceJobs.get(getApplication()).localPorts.open

    private var loadingNames = false
    private var submittingRun = false

    init {
        _state.value.workspace?.name?.let { name ->
            viewModelScope.launch {
                val restored =
                    withContext(workspaceDispatcher) {
                        runCatching {
                            val exists = workspace.contains(name)
                            val registry = AppWorkspaces.get(getApplication())
                            Triple(
                                exists,
                                if (exists) registry.ownerOf(name) else null,
                                exists && registry.isDeleting(name),
                            )
                        }.getOrNull()
                    }
                if (restored != null && !restored.first) {
                    saved.remove<String>(KEY_OPENED)
                    _state.update {
                        it.copy(
                            workspace = null,
                            openError = "Workspace \"$name\" is missing.",
                        )
                    }
                    refreshNames()
                } else {
                    val owner = restored?.second
                    val deleting = restored?.third == true
                    _state.update { state ->
                        val current = state.workspace
                        if (current?.name == name && current.owner == null && current.settingsMessage == null) {
                            state.copy(
                                workspace =
                                    current.copy(
                                        owner = owner,
                                        deleteError = if (deleting) DELETE_INCOMPLETE else null,
                                    ),
                            )
                        } else {
                            state
                        }
                    }
                }
            }
        }
        refreshNames()
    }

    fun refreshNames() {
        if (loadingNames) return
        loadingNames = true
        _state.update { it.copy(namesLoading = true, namesError = null) }
        viewModelScope.launch {
            try {
                val result =
                    withContext(workspaceDispatcher) {
                        runCatching {
                            val registry = AppWorkspaces.get(getApplication())
                            workspace.names() to registry.owners()
                        }
                    }
                result
                    .onSuccess { (names, owners) ->
                        _state.update { state ->
                            state.copy(
                                names = withLocal(names, state.workspace?.name),
                                owners = owners,
                                namesLoading = false,
                            )
                        }
                    }.onFailure { error ->
                        _state.update { it.copy(namesLoading = false, namesError = message(error)) }
                    }
            } finally {
                loadingNames = false
            }
        }
    }

    fun openWorkspace(rawName: String) {
        val name = rawName.trim()
        if (name.isEmpty()) {
            _state.update { it.copy(openError = "Enter a workspace name.") }
            return
        }
        workspaceNameError(name)?.let { rule ->
            _state.update { it.copy(openError = rule) }
            return
        }
        if (_state.value.openingName != null) return

        _state.update { it.copy(openingName = name, openError = null) }
        viewModelScope.launch {
            val result =
                withContext(workspaceDispatcher) {
                    runCatching {
                        workspace.open(name)
                        val registry = AppWorkspaces.get(getApplication())
                        registry.ownerOf(name) to registry.isDeleting(name)
                    }
                }
            result
                .onSuccess { (owner, deleting) ->
                    saved[KEY_OPENED] = name
                    _state.update {
                        it.copy(
                            names = withLocal(it.names, name),
                            openingName = null,
                            openError = null,
                            workspace =
                                WorkspaceUi(
                                    name,
                                    owner = owner,
                                    command = saved.get<String>(KEY_COMMAND + name).orEmpty(),
                                    network = networkSwitch.enabled(name),
                                    deleteError = if (deleting) DELETE_INCOMPLETE else null,
                                ),
                        )
                    }
                }.onFailure { error ->
                    _state.update { it.copy(openingName = null, openError = message(error)) }
                    refreshNames()
                }
        }
    }

    fun onCommandChange(command: String) {
        val current = _state.value.workspace ?: return
        saved[KEY_COMMAND + current.name] = command
        _state.update {
            it.updateWorkspace(current.name) { workspace ->
                workspace.copy(command = command, runMessage = null, blockedRun = null)
            }
        }
    }

    /** Turning network off also ends the workspace's open host sockets; the saved switch refuses new ones. */
    fun onNetworkChange(on: Boolean) {
        val current = _state.value.workspace ?: return
        val name = current.name
        viewModelScope.launch {
            val saved = withContext(workspaceDispatcher) { networkSwitch.set(name, on) }
            if (saved &&
                !on
            ) {
                withContext(
                    workspaceDispatcher,
                ) {
                    WorkspaceJobs
                        .get(getApplication())
                        .liveWorkers[name]
                        ?.commands
                        ?.networkOff()
                }
            }
            _state.update {
                it.updateWorkspace(name) { workspace ->
                    if (saved) {
                        workspace.copy(network = on, settingsMessage = null)
                    } else {
                        workspace.copy(
                            settingsMessage = "Porthole couldn't save this change. Tap Internet access again.",
                        )
                    }
                }
            }
        }
    }

    /** Opens a guest port to [access], or closes it when null. */
    fun onLocalPortChange(
        port: Int,
        access: LocalPortAccess?,
    ) {
        val name = _state.value.workspace?.name ?: return
        viewModelScope.launch {
            val result =
                withContext(workspaceDispatcher) {
                    val ports = WorkspaceJobs.get(getApplication()).localPorts
                    runCatching {
                        when (access) {
                            LocalPortAccess.PHONE -> ports.open(name, port)
                            LocalPortAccess.NETWORK -> ports.open(name, port, networkAddress(getApplication()))
                            null -> ports.close(name, port)
                        }
                    }
                }
            _state.update {
                it.updateWorkspace(name) { workspace ->
                    workspace.copy(settingsMessage = result.exceptionOrNull()?.let(::message))
                }
            }
        }
    }

    /** Starts a one-shot diagnostic as the user; its job card then shows on the same screen. */
    fun runCommand() {
        val current = _state.value.workspace ?: return
        if (current.blockedRun != null || current.command.isBlank()) return
        startDiagnostic(current.name, current.command)
    }

    /** Retries the pending diagnostic once after the user resolves a start restriction. */
    fun retryBlockedRun() {
        val current = _state.value.workspace ?: return
        if (current.blockedRun == null) return
        val name = current.name
        val command = current.command
        _state.update { state ->
            state.updateWorkspace(name) { workspace -> workspace.copy(blockedRun = null, runMessage = null) }
        }
        if (command.isNotBlank()) startDiagnostic(name, command)
    }

    private fun startDiagnostic(
        name: String,
        command: String,
    ) {
        if (submittingRun) return
        submittingRun = true
        viewModelScope.launch {
            try {
                val store = withContext(workspaceDispatcher) { runCatching { workspace.existing(name) } }
                val start =
                    store.getOrNull()?.let { directory ->
                        WorkspaceJobs
                            .get(getApplication())
                            .startFromHost(name, directory, listOf("/bin/sh", "-c", command), "")
                    }
                val code = start?.code
                val blocked = code?.takeIf(::actionableStart)
                _state.update {
                    it.updateWorkspace(name) { workspace ->
                        workspace.copy(
                            runMessage =
                                if (blocked != null) {
                                    null
                                } else {
                                    code?.let(::startMessage) ?: store.exceptionOrNull()?.let(::message)
                                },
                            blockedRun = blocked,
                            runId = start?.jobId ?: workspace.runId,
                        )
                    }
                }
            } finally {
                submittingRun = false
            }
        }
    }

    /** Detaches the owning app: its commands stop, its streams close, the workspace becomes the user's. */
    fun detachWorkspace() {
        val current = _state.value.workspace ?: return
        if (current.owner == null) return
        val name = current.name
        viewModelScope.launch {
            val result =
                withContext(workspaceDispatcher) {
                    runCatching { AppWorkspaces.get(getApplication()).detach(name) }
                }
            result
                .onSuccess { detached ->
                    _state.update { state ->
                        if (!detached) {
                            state.updateWorkspace(name) {
                                it.copy(settingsMessage = "Porthole couldn't finish detaching. Tap Detach again.")
                            }
                        } else {
                            state
                                .copy(owners = state.owners - name)
                                .updateWorkspace(name) {
                                    it.copy(
                                        owner = null,
                                        network = false,
                                        settingsMessage = "Detached. This workspace is now yours.",
                                    )
                                }
                        }
                    }
                }.onFailure { error ->
                    _state.update {
                        it.updateWorkspace(name) { workspace -> workspace.copy(settingsMessage = message(error)) }
                    }
                }
        }
    }

    /** Permanently deletes the workspace after confirmation; failure keeps access revoked and allows retry. */
    fun deleteWorkspace() {
        val current = _state.value.workspace ?: return
        if (current.deleting) return
        val name = current.name
        _state.update {
            it.updateWorkspace(name) { workspace ->
                workspace.copy(
                    deleting = true,
                    deleteError = null,
                    owner = null,
                    blockedRun = null,
                    runMessage = null,
                    settingsMessage = null,
                )
            }
        }
        viewModelScope.launch {
            val deleted =
                withContext(workspaceDispatcher) {
                    runCatching { AppWorkspaces.get(getApplication()).delete(name) }.getOrElse { false }
                }
            if (deleted) {
                saved.remove<String>(KEY_OPENED)
                saved.remove<String>(KEY_COMMAND + name)
                _state.update { state ->
                    state.copy(
                        workspace = null,
                        names = state.names - name,
                        owners = state.owners - name,
                    )
                }
                refreshNames()
            } else {
                reportDeleteFailure(name)
            }
        }
    }

    private suspend fun reportDeleteFailure(name: String) {
        val actual =
            withContext(workspaceDispatcher) {
                runCatching {
                    val registry = AppWorkspaces.get(getApplication())
                    registry.ownerOf(name) to networkSwitch.enabled(name)
                }.getOrNull()
            }
        val owner = actual?.first
        val revoked = actual != null && owner == null && !actual.second
        _state.update { state ->
            val updated =
                if (owner == null) state.copy(owners = state.owners - name) else state
            updated.updateWorkspace(name) { workspace ->
                workspace.copy(
                    owner = owner,
                    deleting = false,
                    deleteError =
                        if (revoked) {
                            "Access is revoked, but some files may still be here. Retry to delete them."
                        } else {
                            DELETE_FAILED
                        },
                )
            }
        }
    }

    fun closeWorkspace() {
        if (_state.value.workspace == null) return
        saved.remove<String>(KEY_OPENED)
        _state.update { it.copy(workspace = null) }
    }

    private fun restoredWorkspace(): WorkspaceUi? {
        val name = saved.get<String>(KEY_OPENED) ?: return null
        if (!LocalWorkspace.isValidName(name)) return null
        return WorkspaceUi(
            name,
            command = saved.get<String>(KEY_COMMAND + name).orEmpty(),
            network = networkSwitch.enabled(name),
        )
    }

    /** Local workspace names with [opened] when it is one. */
    private fun withLocal(
        names: List<String>,
        opened: String?,
    ) = (names + listOfNotNull(opened)).distinct().sorted()

    private fun message(error: Throwable) = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName

    private companion object {
        // One executor for every LocalWorkspace call, including a recreated activity.
        val workspaceDispatcher =
            Executors
                .newSingleThreadExecutor { runnable ->
                    Thread(runnable, "porthole-workspace")
                }.asCoroutineDispatcher()

        const val KEY_OPENED = "opened"
        const val KEY_COMMAND = "command:"
        const val DELETE_INCOMPLETE =
            "Porthole didn't finish deleting this workspace. Retry to remove its files."
        const val DELETE_FAILED = "Porthole couldn't confirm that anything was deleted. Retry to delete it."
    }
}

internal fun actionableStart(code: WorkspaceJobs.StartCode): Boolean =
    when (code) {
        WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED,
        WorkspaceJobs.StartCode.BATTERY_EXEMPTION_REQUIRED,
        WorkspaceJobs.StartCode.ACTIVATION_REQUIRED,
        WorkspaceJobs.StartCode.SERVICE_UNAVAILABLE,
        -> true
        else -> false
    }

/** Why a command did not start; null once it has, since its job card says so. */
internal fun startMessage(code: WorkspaceJobs.StartCode): String? =
    when (code) {
        WorkspaceJobs.StartCode.ACCEPTED -> null
        WorkspaceJobs.StartCode.ACTIVATION_REQUIRED ->
            "Android blocked Porthole's foreground job service. Allow background running or open app settings, then retry."
        WorkspaceJobs.StartCode.SERVICE_UNAVAILABLE ->
            "Porthole's foreground job service didn't start. Try again or open app settings."
        WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED -> "Allow workspace job notifications to run commands."
        WorkspaceJobs.StartCode.BATTERY_EXEMPTION_REQUIRED ->
            "Keep running needs Porthole to run in the background. Allow background running, then retry."
        WorkspaceJobs.StartCode.INVALID_ARGUMENT -> "The command is too long or contains a NUL character."
        WorkspaceJobs.StartCode.BUSY -> "Too many commands are running. Stop one, then run this again."
        WorkspaceJobs.StartCode.FAILED -> "Porthole couldn't save this command, so it didn't start. Run it again."
        WorkspaceJobs.StartCode.STALE -> "The command was stopped."
        WorkspaceJobs.StartCode.NOT_GRANTED -> "This app no longer owns the workspace."
    }

private fun PortholeUiState.updateWorkspace(
    name: String,
    block: (WorkspaceUi) -> WorkspaceUi,
): PortholeUiState {
    val current = workspace ?: return this
    return if (current.name == name) copy(workspace = block(current)) else this
}
