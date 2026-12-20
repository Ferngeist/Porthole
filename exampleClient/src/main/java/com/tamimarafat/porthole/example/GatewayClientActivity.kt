package com.tamimarafat.porthole.example

import android.app.ActivityOptions
import android.app.PendingIntent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import com.tamimarafat.porthole.api.WorkspaceApi
import java.io.IOException
import java.util.concurrent.Executors

/** Installs, starts, reaches, reconnects to and stops a gateway using only contract version 2. */
class GatewayClientActivity : ComponentActivity() {
    private val calls = Executors.newSingleThreadExecutor()
    private val client by lazy { WorkspaceClient(contentResolver) }
    private val gatewayIds by lazy { GatewayIds(applicationContext) }
    private lateinit var views: GatewayViews
    private var approvalRetry: (() -> Unit)? = null
    private var activationRetry: (() -> Unit)? = null

    private val approval =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val retry = approvalRetry
            approvalRetry = null
            if (result.resultCode == RESULT_OK && retry != null) {
                retry()
            } else {
                views.status.setText(R.string.workspace_denied)
            }
        }

    private val activation =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            val retry = activationRetry
            activationRetry = null
            if (retry != null) retry() else views.status.setText(R.string.activation_guidance)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        views = GatewayViews(this)
        views.addButton(R.string.request_workspace) { requestWorkspace() }
        views.addButton(R.string.install_gateway) { installGateway() }
        views.addButton(R.string.start_gateway) { startGateway() }
        views.addButton(R.string.connect_gateway) { connect() }
        views.addButton(R.string.reconnect_gateway) { reconnect() }
        views.addButton(R.string.stop_gateway) { stopGateway() }
        setContentView(views.scroll())
    }

    private fun workspaceKey(): String =
        views.key.text
            .toString()
            .trim()

    private fun requestWorkspace(auto: Boolean = false) {
        val key = workspaceKey()
        if (key.isEmpty()) {
            views.status.setText(R.string.workspace_key_required)
            return
        }
        val wantNetwork = views.network.isChecked
        call(R.string.workspace_unavailable, { client.request(key, wantNetwork) }) { result ->
            when {
                result.granted -> views.status.text = getString(R.string.workspace_approved, result.workspace ?: key)
                result.approval != null && !auto -> {
                    approvalRetry = { requestWorkspace(auto = true) }
                    launchPending(result.approval, approval)
                }
                result.refusal == REFUSAL_UNAVAILABLE -> views.status.setText(R.string.workspace_unavailable)
                result.refusal == WorkspaceApi.NOT_GRANTED -> views.status.setText(R.string.workspace_denied)
                else -> views.status.setText(R.string.approval_unavailable)
            }
        }
    }

    private fun installGateway() {
        val argv = arrayOf("sh", "-c", GatewayScripts.INSTALL)
        runCommand(argv, keep = false, auto = false) { _, _ -> }
    }

    private fun startGateway(auto: Boolean = false) {
        runCommand(GatewayScripts.START, keep = true, auto = auto) { key, id -> gatewayIds.put(key, id) }
    }

    private fun runCommand(
        argv: Array<String>,
        keep: Boolean,
        auto: Boolean,
        onStarted: (String, String) -> Unit,
    ) {
        val key = workspaceKey()
        if (key.isEmpty()) {
            views.status.setText(R.string.workspace_key_required)
            return
        }
        call(R.string.workspace_command_unavailable, {
            val started = client.run(key, argv, keep)
            if (started.activation != null) return@call RunOutcome.Activation(started.activation)
            val reason = started.refusal
            if (reason == REFUSAL_UNAVAILABLE) throw ClientFailure(R.string.workspace_unavailable)
            if (reason != null) return@call RunOutcome.Refused(reason)
            val id = started.command ?: return@call RunOutcome.Refused(REFUSAL_UNAVAILABLE)
            val summary =
                if (keep) CommandOutput.readUntilOutput(client, id) else CommandOutput.readUntilFinished(client, id)
            RunOutcome.Started(key, id, summary)
        }) { outcome -> renderRunOutcome(outcome, argv, keep, auto, onStarted) }
    }

    private fun renderRunOutcome(
        outcome: RunOutcome,
        argv: Array<String>,
        keep: Boolean,
        auto: Boolean,
        onStarted: (String, String) -> Unit,
    ) {
        when (outcome) {
            is RunOutcome.Activation ->
                if (auto) {
                    views.status.setText(R.string.activation_guidance)
                } else {
                    activationRetry = { runCommand(argv, keep, auto = true, onStarted) }
                    launchPending(outcome.pending, activation)
                }
            is RunOutcome.Refused ->
                when (outcome.reason) {
                    WorkspaceApi.NOT_GRANTED -> showGrantLost()
                    REFUSAL_UNAVAILABLE -> views.status.setText(R.string.workspace_command_unavailable)
                    else -> views.status.text = getString(R.string.workspace_command_refused, outcome.reason)
                }
            is RunOutcome.Started -> {
                onStarted(outcome.key, outcome.id)
                showSummary(outcome.summary)
            }
        }
    }

    private fun showSummary(summary: CommandSummary) {
        when (summary.refusal) {
            WorkspaceApi.NOT_GRANTED -> showGrantLost()
            REFUSAL_UNAVAILABLE -> views.status.setText(R.string.workspace_unavailable)
            else -> views.status.text = CommandOutput.describe(summary)
        }
    }

    private fun connect() {
        val key = workspaceKey()
        if (key.isEmpty()) {
            views.status.setText(R.string.workspace_key_required)
            return
        }
        call(R.string.workspace_connection_unavailable, {
            val result = runCatching { PortStream.exchange(contentResolver, key, GatewayScripts.PORT) }
            if (result.isFailure) {
                checkAccess(client.status(key))
                throw result.exceptionOrNull() ?: IOException("No workspace stream")
            }
            result.getOrThrow()
        }) { response -> views.status.text = response }
    }

    private fun reconnect() {
        val key = workspaceKey()
        if (key.isEmpty()) {
            views.status.setText(R.string.workspace_key_required)
            return
        }
        call(R.string.workspace_unavailable, {
            val reply = client.status(key)
            checkAccess(reply)
            val saved = gatewayIds.get(key)
            val id =
                saved?.takeIf { it in reply.keepRunning || it in reply.live }
                    ?: reply.keepRunning.firstOrNull()
                    ?: reply.live.firstOrNull()
                    ?: throw ClientFailure(R.string.workspace_no_command)
            ReconnectResult(id in reply.keepRunning, CommandOutput.readUntilOutput(client, id))
        }) { outcome ->
            val summary = outcome.summary
            when (summary.refusal) {
                WorkspaceApi.NOT_GRANTED -> showGrantLost()
                REFUSAL_UNAVAILABLE -> views.status.setText(R.string.workspace_unavailable)
                else ->
                    if (summary.state == WorkspaceApi.STATE_GONE && outcome.saved) {
                        views.status.setText(R.string.reconnect_pending)
                    } else {
                        views.status.text = getString(R.string.reconnected, CommandOutput.describe(summary))
                    }
            }
        }
    }

    private fun stopGateway() {
        val key = workspaceKey()
        if (key.isEmpty()) {
            views.status.setText(R.string.workspace_key_required)
            return
        }
        call(R.string.workspace_stop_unavailable, { stopGatewayCommand(client, gatewayIds, key) }) { state ->
            when (state) {
                STOP_NOT_GRANTED -> showGrantLost()
                STOP_UNAVAILABLE -> views.status.setText(R.string.workspace_unavailable)
                STOP_FAILED -> views.status.setText(R.string.workspace_stop_unavailable)
                NO_COMMAND -> views.status.setText(R.string.workspace_no_command)
                else -> views.status.text = getString(R.string.gateway_stopped, state)
            }
        }
    }

    private fun showGrantLost() {
        gatewayIds.remove(workspaceKey())
        views.status.setText(R.string.grant_lost)
    }

    private fun launchPending(
        pending: PendingIntent,
        launcher: ActivityResultLauncher<IntentSenderRequest>,
    ) {
        if (lifecycle.currentState != Lifecycle.State.RESUMED) {
            views.status.setText(R.string.foreground_required)
            return
        }
        val options = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            options.pendingIntentBackgroundActivityStartMode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
                } else {
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                }
        }
        val request = IntentSenderRequest.Builder(pending).build()
        launcher.launch(
            request,
            object : ActivityOptionsCompat() {
                override fun toBundle(): Bundle = options.toBundle()
            },
        )
    }

    private fun <T> call(
        error: Int,
        work: () -> T,
        render: (T) -> Unit,
    ) {
        views.setEnabled(false)
        views.status.text = ""
        calls.execute {
            val result = runCatching(work)
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    views.setEnabled(true)
                    result
                        .onSuccess(render)
                        .onFailure {
                            when (it) {
                                is GrantLost -> showGrantLost()
                                is ClientFailure -> views.status.setText(it.messageRes)
                                else -> views.status.setText(error)
                            }
                        }
                }
            }
        }
    }

    override fun onDestroy() {
        calls.shutdownNow()
        super.onDestroy()
    }
}

private sealed interface RunOutcome {
    data class Activation(
        val pending: PendingIntent,
    ) : RunOutcome

    data class Refused(
        val reason: String,
    ) : RunOutcome

    data class Started(
        val key: String,
        val id: String,
        val summary: CommandSummary,
    ) : RunOutcome
}

private data class ReconnectResult(
    val saved: Boolean,
    val summary: CommandSummary,
)
