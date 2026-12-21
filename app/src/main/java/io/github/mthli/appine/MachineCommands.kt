package io.github.mthli.appine

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val FIXED_TIMEOUT_MS = 60_000L
private const val FIXED_POLL_MS = 20L
private const val MAX_PORT = 65_535
private const val FIXED_ID_PREFIX = "fixed-"
private const val DIAGNOSE_SCRIPT = "test -s /etc/alpine-release && cat /etc/alpine-release && uname -m"
private const val COMMIT_SCRIPT =
    "mv -fT -- ${LocalWorkspace.STAGED_NOTE} ${LocalWorkspace.NOTE} && sync -f /root"
private const val KEY_OFFSET = "offset"
private const val KEY_STATE = "state"
private const val KEY_MEMORY_LIMIT = "memoryLimit"
private const val KEY_OUTPUT = "output"
private const val KEY_END = "end"
private const val KEY_EXIT = "exit"
private const val KEY_PORT = "port"
private const val KEY_FD = "fd"
private const val KEY_BRIDGED = "bridged"
private const val KEY_STOP = "stop"
private const val KEY_NETWORK_OFF = "networkOff"
private const val KEY_ID = "id"
private const val KEY_ARGV = "argv"
private const val KEY_CWD = "cwd"

/** Commands routed to one worker: workspace jobs, keep-running commands and fixed actions. */
internal class MachineCommands(
    private val transport: MachineTransport,
    private val session: MachineSession,
    private val state: MachineState,
) {
    private val spawned = ConcurrentHashMap.newKeySet<String>()

    fun stepJob(
        id: String,
        offset: Long,
        stop: Boolean,
        argv: Array<String>?,
        cwd: String,
        memoryLimit: Long = 0,
        onSpawnReply: (() -> Unit)? = null,
    ): Bundle {
        check(session.isInitialized && !state.closing)
        if (argv != null && spawned.add(id)) {
            val launch = spawn(id, argv, cwd, memoryLimit = memoryLimit)
            onSpawnReply?.invoke()
            if (launch.getInt(KEY_STATE) == MachineProtocol.LAUNCH_FAILED) {
                return Bundle().apply {
                    putInt(KEY_STATE, MachineProtocol.LAUNCH_FAILED)
                    putLong(KEY_OFFSET, offset)
                    putLong(KEY_END, offset)
                    putByteArray(KEY_OUTPUT, ByteArray(0))
                    putInt(KEY_EXIT, 0)
                }
            }
        }
        val reply = stepRequest(id, offset, stop, memoryLimit)
        if (reply.containsKey(KEY_OUTPUT)) return reply
        return Bundle().apply { putInt(KEY_STATE, MachineProtocol.NO_JOB) }
    }

    fun forgetJob(id: String) {
        spawned.remove(id)
        if (state.closing) return
        runCatching { transport.send(MachineProtocol.FORGET, Bundle().apply { putString(KEY_ID, id) }) }
    }

    /** Ends the guest's open host sockets; the host refuses new ones once the workspace's switch is off. */
    fun networkOff() {
        if (!session.isInitialized || state.closing) return
        runCatching {
            transport.send(MachineProtocol.STEP, Bundle().apply { putBoolean(KEY_NETWORK_OFF, true) })
        }
    }

    fun bridge(
        port: Int,
        descriptor: ParcelFileDescriptor,
    ): Boolean {
        check(session.isInitialized && !state.closing)
        val reply =
            transport.request(
                MachineProtocol.BRIDGE,
                Bundle().apply {
                    putInt(KEY_PORT, port)
                    putParcelable(KEY_FD, descriptor)
                },
                WORKER_REQUEST_TIMEOUT_MS,
            )
        return reply.getBoolean(KEY_BRIDGED)
    }

    fun diagnose(): Machine.Diagnostic {
        session.openJobsIfNeeded(0)
        val output = runFixed(DIAGNOSE_SCRIPT)
        val errno = session.privatePathError
        val denied =
            errno == OsConstants.EACCES ||
                errno == OsConstants.EPERM ||
                errno == OsConstants.ENOENT
        check(denied) { "Alpine worker did not confirm private storage denial (errno $errno)" }
        return Machine.Diagnostic(output, errno)
    }

    fun commitNote() {
        session.openJobsIfNeeded(0)
        runFixed(COMMIT_SCRIPT)
    }

    private fun spawn(
        id: String,
        argv: Array<String>,
        cwd: String,
        memoryLimit: Long = 0,
    ): Bundle =
        transport.request(
            MachineProtocol.SPAWN,
            Bundle().apply {
                putString(KEY_ID, id)
                putStringArray(KEY_ARGV, argv)
                putString(KEY_CWD, cwd)
                if (memoryLimit > 0) putLong(KEY_MEMORY_LIMIT, memoryLimit)
            },
            WORKER_START_TIMEOUT_MS,
        )

    private fun stepRequest(
        id: String,
        offset: Long,
        stop: Boolean,
        memoryLimit: Long,
    ): Bundle =
        transport.request(
            MachineProtocol.STEP,
            Bundle().apply {
                putString(KEY_ID, id)
                putLong(KEY_OFFSET, offset)
                putBoolean(KEY_STOP, stop)
                if (memoryLimit > 0) putLong(KEY_MEMORY_LIMIT, memoryLimit)
            },
            WORKER_REQUEST_TIMEOUT_MS,
        )

    private fun runFixed(script: String): String {
        val id = "$FIXED_ID_PREFIX${UUID.randomUUID()}"
        try {
            spawn(id, arrayOf("/bin/busybox", "sh", "-c", script), ".")
            return fixedOutput(id)
        } finally {
            forgetJob(id)
        }
    }

    private fun fixedOutput(id: String): String {
        val output = ByteArrayOutputStream()
        var offset = 0L
        val deadline = SystemClock.elapsedRealtime() + FIXED_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val frame = stepRequest(id, offset, stop = false, memoryLimit = 0)
            val bytes = frame.getByteArray(KEY_OUTPUT) ?: ByteArray(0)
            val base = frame.getLong(KEY_OFFSET, -1)
            if (base >= 0) {
                output.write(bytes)
                offset = base + bytes.size
            }
            val state = frame.getInt(KEY_STATE)
            if (state == MachineProtocol.LIVE) {
                Thread.sleep(FIXED_POLL_MS)
                continue
            }
            check(state == MachineProtocol.EXITED) { "Alpine action stopped" }
            val exit = frame.getInt(KEY_EXIT)
            check(exit == 0) { "Alpine exited $exit: ${output.toString(Charsets.UTF_8.name())}" }
            return output.toString(Charsets.UTF_8.name()).trim()
        }
        error("Alpine action timed out")
    }
}
