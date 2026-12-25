package com.tamimarafat.porthole.client

import android.app.ActivityOptions
import android.app.PendingIntent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.core.os.BundleCompat
import androidx.lifecycle.Lifecycle
import com.tamimarafat.porthole.api.WorkspaceApi
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.roundToInt

private const val RESPONSE_TIMEOUT_MS = 15_000L
private const val COMMAND_TIMEOUT_MS = 15_000L
private const val COMMAND_POLL_MS = 50L
private const val MAX_RESPONSE_BYTES = 8 * 1024
private const val MAX_PORT = 65_535

/** A long script must not push the status text off the screen. */
private const val MAX_FIELD_LINES = 3

/** Gets an app-owned workspace, runs commands in it, connects to its port and reconnects. */
class WorkspaceClientActivity : ComponentActivity() {
    private val calls = Executors.newSingleThreadExecutor()
    private lateinit var key: EditText
    private lateinit var setup: EditText
    private lateinit var listener: EditText
    private lateinit var port: EditText
    private lateinit var network: CheckBox
    private lateinit var status: TextView
    private val buttons = mutableListOf<Button>()
    private var approvalRetry: (() -> Unit)? = null
    private var activationRetry: (() -> Unit)? = null

    private val approval =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val retry = approvalRetry
            approvalRetry = null
            if (result.resultCode == RESULT_OK && retry != null) retry() else status.setText(R.string.workspace_denied)
        }

    private val activation =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val retry = activationRetry
            activationRetry = null
            if (result.resultCode == RESULT_OK && retry != null) retry() else status.setText(R.string.activation_failed)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        key = field(R.string.workspace_key, "workspaceKey", "gateway").also(content::addView)
        setup = field(R.string.setup_command, "setupCommand", "id -u").also(content::addView)
        listener = field(R.string.listener_command, "listenerCommand", "true").also(content::addView)
        port = field(R.string.port, "port", "8787").also(content::addView)
        network =
            CheckBox(this)
                .apply {
                    setText(R.string.network)
                    isChecked = intent.getBooleanExtra("network", false)
                }.also(content::addView)
        button(R.string.request_workspace) { requestWorkspace() }.also(content::addView)
        button(R.string.run_setup) { runCommand(setup, keep = false) }.also(content::addView)
        button(R.string.start_listener) { runCommand(listener, keep = true) }.also(content::addView)
        button(R.string.connect) { connect() }.also(content::addView)
        button(R.string.reconnect) { reconnect() }.also(content::addView)
        status = TextView(this).apply { setTextIsSelectable(true) }.also(content::addView)

        val margin = (24 * resources.displayMetrics.density).roundToInt()
        setContentView(
            ScrollView(this).apply {
                addView(content)
                setOnApplyWindowInsetsListener { view, insets ->
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    view.setPadding(bars.left + margin, bars.top + margin, bars.right + margin, bars.bottom + margin)
                    insets
                }
            },
        )
    }

    private fun field(
        label: Int,
        extra: String,
        fallback: String,
    ): EditText =
        EditText(this).apply {
            setHint(label)
            setText(intent.getStringExtra(extra) ?: fallback)
            maxLines = MAX_FIELD_LINES
        }

    private fun button(
        label: Int,
        click: () -> Unit,
    ): Button =
        Button(this).apply {
            isAllCaps = false
            setText(label)
            setOnClickListener { click() }
            buttons.add(this)
        }

    private fun requestWorkspace() {
        val key = key.text.toString().trim()
        val wantNetwork = network.isChecked
        call(R.string.workspace_unavailable, {
            contentResolver.call(
                WorkspaceApi.URI,
                WorkspaceApi.REQUEST_WORKSPACE,
                key,
                Bundle().apply {
                    putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
                    putString(WorkspaceApi.KEY, key)
                    putBoolean(WorkspaceApi.NETWORK, wantNetwork)
                },
            ) ?: throw ClientFailure(R.string.workspace_unavailable)
        }) { reply ->
            if (!validReply(reply)) {
                status.setText(R.string.workspace_unavailable)
                return@call
            }
            val pending =
                BundleCompat.getParcelable(reply, WorkspaceApi.APPROVAL, PendingIntent::class.java)
            when {
                reply.getBoolean(WorkspaceApi.GRANTED) -> status.setText(R.string.workspace_approved)
                pending != null -> {
                    approvalRetry = { requestWorkspace() }
                    launchPending(pending, approval)
                }
                reply.getString(WorkspaceApi.REASON) == WorkspaceApi.NOT_GRANTED ->
                    status.setText(R.string.workspace_denied)
                else -> status.setText(R.string.workspace_unavailable)
            }
        }
    }

    private fun runCommand(
        command: EditText,
        keep: Boolean,
    ) {
        val key = key.text.toString().trim()
        val script = command.text.toString()
        call(R.string.workspace_command_unavailable, {
            val extras =
                Bundle().apply {
                    putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
                    putString(WorkspaceApi.KEY, key)
                    putStringArray(WorkspaceApi.ARGV, arrayOf("sh", "-c", script))
                    putBoolean(WorkspaceApi.KEEP_RUNNING, keep)
                    putString(WorkspaceApi.CWD, "")
                    putStringArray(WorkspaceApi.ENV, emptyArray())
                }
            val started =
                contentResolver.call(WorkspaceApi.URI, WorkspaceApi.RUN, key, extras)
                    ?: throw ClientFailure(R.string.workspace_command_unavailable)
            if (!validReply(started)) return@call RunResult(text = null)
            val pending =
                BundleCompat.getParcelable(started, WorkspaceApi.ACTIVATION, PendingIntent::class.java)
            if (started.getBoolean(WorkspaceApi.ACTIVATION_REQUIRED) && pending != null) {
                return@call RunResult(activation = pending)
            }
            started.getString(WorkspaceApi.REASON)?.let { return@call RunResult(refused = it) }
            val id = started.getString(WorkspaceApi.COMMAND) ?: return@call RunResult(refused = "command")
            RunResult(text = readCommand(id, stopOnOutput = keep))
        }) { outcome ->
            when {
                outcome.activation != null -> {
                    activationRetry = { runCommand(command, keep) }
                    launchPending(outcome.activation, activation)
                }
                outcome.text != null -> status.text = outcome.text
                outcome.refused != null ->
                    status.text = getString(R.string.workspace_command_refused, outcome.refused)
                else -> status.setText(R.string.workspace_command_unavailable)
            }
        }
    }

    private fun readCommand(
        id: String,
        stopOnOutput: Boolean,
    ): String {
        val output = ByteArrayOutputStream()
        var offset = 0L
        val deadline = SystemClock.elapsedRealtime() + COMMAND_TIMEOUT_MS
        while (true) {
            val extras =
                Bundle().apply {
                    putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
                    putString(WorkspaceApi.COMMAND, id)
                    putLong(WorkspaceApi.OFFSET, offset)
                }
            val frame =
                contentResolver
                    .call(WorkspaceApi.URI, WorkspaceApi.READ, id, extras)
                    ?.takeIf(::validReply)
                    ?: return ""
            frame.getString(WorkspaceApi.REASON)?.let { return "[$it]" }
            val start = frame.getLong(WorkspaceApi.OFFSET, offset)
            val bytes = frame.getByteArray(WorkspaceApi.OUTPUT) ?: ByteArray(0)
            if (bytes.isNotEmpty()) output.write(bytes)
            offset = start + bytes.size
            val state = frame.getString(WorkspaceApi.STATE) ?: WorkspaceApi.STATE_GONE
            if (state != WorkspaceApi.STATE_RUNNING) {
                val exit =
                    if (frame.containsKey(WorkspaceApi.EXIT_CODE)) " ${frame.getInt(WorkspaceApi.EXIT_CODE)}" else ""
                return "${output.toString(Charsets.UTF_8.name())}[$state$exit]"
            }
            if (stopOnOutput && output.size() > 0) {
                return "${output.toString(Charsets.UTF_8.name())}[running]"
            }
            check(SystemClock.elapsedRealtime() < deadline) { "Command did not respond" }
            SystemClock.sleep(COMMAND_POLL_MS)
        }
    }

    private fun connect() {
        val key = key.text.toString().trim()
        val port =
            port.text
                .toString()
                .trim()
                .toIntOrNull()
                ?.takeIf { it in 1..MAX_PORT }
        if (key.isEmpty() || port == null) {
            status.setText(R.string.workspace_connection_unavailable)
            return
        }
        call(R.string.workspace_connection_unavailable, { exchange(key, port) }) { result ->
            status.text = result
        }
    }

    private fun exchange(
        key: String,
        port: Int,
    ): String {
        val stream =
            contentResolver.openFileDescriptor(WorkspaceApi.streamUri(key, port), "rw")
                ?: throw IOException("No workspace stream")
        return stream.use { readResponse(it.fileDescriptor) }
    }

    private fun writeRequest(fd: FileDescriptor) {
        val request = "GET / HTTP/1.0\r\nHost: localhost\r\n\r\n".toByteArray()
        var written = 0
        while (written < request.size) {
            val count = Os.write(fd, request, written, request.size - written)
            if (count <= 0) throw IOException("Request write made no progress")
            written += count
        }
        Os.shutdown(fd, OsConstants.SHUT_WR)
    }

    private fun readResponse(fd: FileDescriptor): String {
        writeRequest(fd)
        val poll =
            StructPollfd().apply {
                this.fd = fd
                events = OsConstants.POLLIN.toShort()
            }
        val deadline = SystemClock.elapsedRealtime() + RESPONSE_TIMEOUT_MS
        val buffer = ByteArray(MAX_RESPONSE_BYTES)
        val response = ByteArrayOutputStream()
        var closed = false
        var done = false
        while (!done && response.size() < buffer.size) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            when {
                remaining <= 0 -> done = true
                Os.poll(arrayOf(poll), remaining.toInt()) <= 0 -> done = true
                else -> {
                    val count = Os.read(fd, buffer, 0, buffer.size - response.size())
                    if (count <= 0) {
                        closed = count == 0
                        done = true
                    } else {
                        response.write(buffer, 0, count)
                    }
                }
            }
        }
        return response.toString(Charsets.UTF_8.name()) + if (closed) "[closed]" else "[timeout]"
    }

    private fun workspaceStatus(key: String): Bundle {
        val reply =
            contentResolver.call(
                WorkspaceApi.URI,
                WorkspaceApi.WORKSPACE,
                key,
                Bundle().apply {
                    putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
                    putString(WorkspaceApi.KEY, key)
                },
            ) ?: throw ClientFailure(R.string.workspace_unavailable)
        if (!validReply(reply)) throw ClientFailure(R.string.workspace_unavailable)
        return reply
    }

    private fun reconnect() {
        val key = key.text.toString().trim()
        call(R.string.workspace_unavailable, {
            val reply = workspaceStatus(key)
            if (!reply.getBoolean(WorkspaceApi.GRANTED)) throw ClientFailure(R.string.workspace_denied)
            val id =
                reply.getStringArray(WorkspaceApi.KEEP_RUNNING).orEmpty().firstOrNull()
                    ?: reply.getStringArray(WorkspaceApi.LIVE).orEmpty().firstOrNull()
                    ?: throw ClientFailure(R.string.workspace_no_command)
            "Reconnected: ${readCommand(id, stopOnOutput = true)}"
        }) { result -> status.text = result }
    }

    private fun launchPending(
        pending: PendingIntent,
        launcher: ActivityResultLauncher<IntentSenderRequest>,
    ) {
        if (lifecycle.currentState != Lifecycle.State.RESUMED) return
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
        buttons.forEach { it.isEnabled = false }
        status.text = ""
        calls.execute {
            val result = runCatching(work)
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    buttons.forEach { it.isEnabled = true }
                    result
                        .onSuccess(render)
                        .onFailure {
                            status.setText(if (it is ClientFailure) it.messageRes else error)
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

private data class RunResult(
    val text: String? = null,
    val activation: PendingIntent? = null,
    val refused: String? = null,
)

private class ClientFailure(
    val messageRes: Int,
) : Exception()

private fun validReply(reply: Bundle?): Boolean =
    reply != null && reply.getInt(WorkspaceApi.CONTRACT) == WorkspaceApi.VERSION
