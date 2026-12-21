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
    val newName: String = "",
    val openingName: String? = null,
    val openError: String? = null,
    val workspace: WorkspaceUi? = null,
)

internal data class WorkspaceUi(
    val name: String,
    val savedNote: String,
    val draftNote: String,
    val owner: AppWorkspaces.OwnerInfo? = null,
    val saving: Boolean = false,
    val saveError: String? = null,
    val alpine: AlpineUi = AlpineUi.Idle,
    val command: String = "",
    val keepRunning: Boolean = false,
    /** Whether the workspace may reach the internet through Porthole. */
    val network: Boolean = false,
    val runMessage: String? = null,
    val jobNotificationsRequired: Boolean = false,
) {
    fun startSaving() = copy(saving = true, saveError = null)

    fun finishSaving(note: String) = copy(savedNote = note, saving = false, saveError = null)

    // A changed draft stays dirty even when a save of an older snapshot succeeds.
    fun failSaving(message: String) = copy(saving = false, saveError = message)
}

/** Derived from the draft; a data-class copy cannot keep these in sync from its constructor. */
internal val WorkspaceUi.noteBytes: Int
    get() = noteByteCount(draftNote)

internal val WorkspaceUi.dirty: Boolean
    get() = draftNote != savedNote

internal val WorkspaceUi.overNoteLimit: Boolean
    get() = noteBytes > LocalWorkspace.MAX_NOTE_BYTES

internal sealed interface AlpineUi {
    data object Idle : AlpineUi

    data object Checking : AlpineUi

    data class Ready(
        val version: String,
        val architecture: String,
    ) : AlpineUi

    data class Failed(
        val message: String,
    ) : AlpineUi
}

internal class PortholeViewModel(
    application: Application,
    private val saved: SavedStateHandle,
) : AndroidViewModel(application) {
    private val workspace = LocalWorkspace(application)
    private val networkSwitch = WorkspaceNetworkSwitch(application)
    private val _state = MutableStateFlow(PortholeUiState(workspace = restoredWorkspace()))
    val state: StateFlow<PortholeUiState> = _state.asStateFlow()

    private var loadingNames = false

    init {
        _state.value.workspace?.name?.let { name ->
            viewModelScope.launch {
                val owner =
                    withContext(workspaceDispatcher) {
                        runCatching { AppWorkspaces.get(getApplication()).ownerOf(name) }.getOrNull()
                    }
                _state.update { state ->
                    val current = state.workspace
                    if (current?.name == name && current.owner == null && current.runMessage == null) {
                        state.copy(workspace = current.copy(owner = owner))
                    } else {
                        state
                    }
                }
            }
        }
        refreshNames()
    }

    fun onNewNameChange(value: String) {
        _state.update { it.copy(newName = value, openError = null) }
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
                        val note = workspace.open(name)
                        note to AppWorkspaces.get(getApplication()).ownerOf(name)
                    }
                }
            result
                .onSuccess { (note, owner) ->
                    saved[KEY_OPENED] = name
                    saved[KEY_SAVED_NOTE] = note
                    saved[KEY_DRAFT_NOTE] = note
                    _state.update {
                        it.copy(
                            names = withLocal(it.names, name),
                            newName = "",
                            openingName = null,
                            openError = null,
                            workspace =
                                WorkspaceUi(
                                    name,
                                    savedNote = note,
                                    draftNote = note,
                                    owner = owner,
                                    command = saved.get<String>(KEY_COMMAND + name).orEmpty(),
                                    network = networkSwitch.enabled(name),
                                ),
                        )
                    }
                }.onFailure { error ->
                    _state.update { it.copy(openingName = null, openError = message(error)) }
                }
        }
    }

    fun onDraftChange(note: String) {
        val current = _state.value.workspace ?: return
        saved[KEY_DRAFT_NOTE] = note
        _state.update {
            it.updateWorkspace(current.name) { workspace ->
                workspace.copy(draftNote = note, saveError = null)
            }
        }
    }

    fun save() {
        val current = _state.value.workspace ?: return
        if (current.saving || !current.dirty || current.overNoteLimit) return
        val name = current.name
        val note = current.draftNote
        _state.update { it.updateWorkspace(name) { workspace -> workspace.startSaving() } }

        viewModelScope.launch {
            val result = withContext(workspaceDispatcher) { runCatching { workspace.save(name, note) } }
            result
                .onSuccess {
                    saved[KEY_SAVED_NOTE] = note
                    _state.update { it.updateWorkspace(name) { workspace -> workspace.finishSaving(note) } }
                }.onFailure { error ->
                    _state.update { it.updateWorkspace(name) { workspace -> workspace.failSaving(message(error)) } }
                }
        }
    }

    fun checkAlpine() {
        val current = _state.value.workspace ?: return
        if (current.alpine is AlpineUi.Checking) return
        val name = current.name
        _state.update { it.updateWorkspace(name) { workspace -> workspace.copy(alpine = AlpineUi.Checking) } }

        viewModelScope.launch {
            val result = withContext(workspaceDispatcher) { runCatching { workspace.checkAlpine(name) } }
            result
                .onSuccess { output ->
                    val report = parseAlpineReport(output)
                    _state.update {
                        it.updateWorkspace(name) { workspace ->
                            workspace.copy(
                                alpine =
                                    if (report == null) {
                                        AlpineUi.Failed("Alpine did not report a version.")
                                    } else {
                                        AlpineUi.Ready(report.version, report.architecture)
                                    },
                            )
                        }
                    }
                }.onFailure { error ->
                    _state.update {
                        it.updateWorkspace(name) { workspace ->
                            workspace.copy(alpine = AlpineUi.Failed(message(error)))
                        }
                    }
                }
        }
    }

    fun onCommandChange(command: String) {
        val current = _state.value.workspace ?: return
        saved[KEY_COMMAND + current.name] = command
        _state.update {
            it.updateWorkspace(current.name) { workspace ->
                workspace.copy(command = command, runMessage = null, jobNotificationsRequired = false)
            }
        }
    }

    fun onKeepRunningChange(keepRunning: Boolean) {
        val current = _state.value.workspace ?: return
        _state.update { it.updateWorkspace(current.name) { workspace -> workspace.copy(keepRunning = keepRunning) } }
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
                        workspace.copy(network = on, runMessage = null)
                    } else {
                        workspace.copy(runMessage = "Porthole couldn't save the network setting. Retry.")
                    }
                }
            }
        }
    }

    /** Starts the command as `sh -c` in the workspace home; output and stop live on the Jobs tab. */
    fun runCommand() {
        val current = _state.value.workspace ?: return
        val command = current.command
        val keepRunning = current.keepRunning
        if (command.isBlank()) return
        val name = current.name
        viewModelScope.launch {
            val store = withContext(workspaceDispatcher) { runCatching { workspace.existing(name) } }
            val code =
                store.getOrNull()?.let { directory ->
                    WorkspaceJobs
                        .get(getApplication())
                        .startFromHost(name, directory, listOf("/bin/sh", "-c", command), "", keepRunning)
                        .code
                }
            _state.update {
                it.updateWorkspace(name) { workspace ->
                    workspace.copy(
                        runMessage = code?.let(::startMessage) ?: store.exceptionOrNull()?.let(::message),
                        jobNotificationsRequired = code == WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED,
                    )
                }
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
                                it.copy(runMessage = "Porthole couldn't detach this app. Retry.")
                            }
                        } else {
                            state
                                .copy(owners = state.owners - name)
                                .updateWorkspace(name) {
                                    it.copy(owner = null, runMessage = "Detached. This workspace is now yours.")
                                }
                        }
                    }
                }.onFailure { error ->
                    _state.update {
                        it.updateWorkspace(name) { workspace -> workspace.copy(runMessage = message(error)) }
                    }
                }
        }
    }

    fun closeWorkspace() {
        val current = _state.value.workspace ?: return
        if (current.saving) return
        saved.remove<String>(KEY_OPENED)
        saved.remove<String>(KEY_SAVED_NOTE)
        saved.remove<String>(KEY_DRAFT_NOTE)
        _state.update { it.copy(workspace = null) }
    }

    private fun restoredWorkspace(): WorkspaceUi? {
        val name = saved.get<String>(KEY_OPENED) ?: return null
        if (!LocalWorkspace.isValidName(name)) return null
        val savedNote = saved.get<String>(KEY_SAVED_NOTE) ?: ""
        val draftNote = saved.get<String>(KEY_DRAFT_NOTE) ?: savedNote
        return WorkspaceUi(
            name,
            savedNote,
            draftNote,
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
        const val KEY_SAVED_NOTE = "saved-note"
        const val KEY_DRAFT_NOTE = "draft-note"
        const val KEY_COMMAND = "command:"
    }
}

internal fun startMessage(code: WorkspaceJobs.StartCode): String =
    when (code) {
        WorkspaceJobs.StartCode.ACCEPTED -> "Started. Follow its output on the Jobs tab."
        WorkspaceJobs.StartCode.ACTIVATION_REQUIRED, WorkspaceJobs.StartCode.SERVICE_UNAVAILABLE ->
            "Porthole couldn't start the workspace job service. Try again."
        WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED -> "Allow workspace job notifications to run commands."
        WorkspaceJobs.StartCode.BATTERY_EXEMPTION_REQUIRED ->
            "Keep running needs Porthole to run in the background. Allow it on the Jobs tab, then run again."
        WorkspaceJobs.StartCode.INVALID_ARGUMENT -> "The command is too long or contains a NUL character."
        WorkspaceJobs.StartCode.BUSY -> "Too many jobs are running. Stop one and retry."
        WorkspaceJobs.StartCode.FAILED -> "Porthole couldn't record the job. Retry."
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
