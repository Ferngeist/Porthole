package io.github.mthli.appine

import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.util.concurrent.ConcurrentHashMap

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
private const val PROBE_TIMEOUT_MS = 60_000L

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

    /** Test-only: asks the worker to re-aim its handed-out TCP socket and returns the errno. */
    fun probeReaim(): Int {
        if (!session.isInitialized || state.closing) return -1
        val request = Bundle().apply { putBoolean("probeReaim", true) }
        val reply =
            runCatching {
                transport.request(MachineProtocol.STEP, request, PROBE_TIMEOUT_MS)
            }.getOrNull() ?: return -1
        return reply.getInt("errno", -1)
    }

    /** Ends the workspace's open host sockets and relays; new dials are refused off-switch. */
    fun networkOff() {
        if (!session.isInitialized || state.closing) return
        session.networkOff()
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
}
