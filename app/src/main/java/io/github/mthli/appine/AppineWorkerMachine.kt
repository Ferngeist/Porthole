package io.github.mthli.appine

import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS

private const val JOB_POLL_INTERVAL_MS = 10L
private const val JOB_RESULT_STATE_SHIFT = 48
private const val JOB_RESULT_EXIT_SHIFT = 32
private const val MAX_PORT = 65_535
private const val BRIDGE_WAIT_MS = 500L
private const val BRIDGE_POLL_MS = 10L
private const val STATE_KEY = "state"
private const val PID_KEY = "pid"

internal object WorkspaceJobNative {
    init {
        System.loadLibrary("appine")
    }

    @JvmStatic external fun spawn(
        machine: Long,
        argv: Array<String>,
        cwd: String,
    ): Int

    @JvmStatic external fun poll(
        machine: Long,
        pid: Int,
        stop: Boolean,
        output: ByteArray,
    ): Long
}

/** JNI names for the guest port bridge. Keep in sync with the runtime's exported symbols. */
internal object ServiceJobNative {
    init {
        System.loadLibrary("appine")
    }

    @JvmStatic external fun listening(
        machine: Long,
        port: Int,
    ): Boolean

    @JvmStatic external fun bridge(
        machine: Long,
        port: Int,
        fd: Int,
    ): Int
}

/** Hands [descriptor] to the guest relay for [port] on [machine]; closes it when the relay does not take it. */
internal fun bridgeToGuest(
    machine: Long,
    port: Int,
    descriptor: ParcelFileDescriptor,
): Boolean {
    val fd = descriptor.detachFd()
    var transferred = false
    try {
        transferred = machine != 0L && ServiceJobNative.bridge(machine, port, fd) == 0
    } finally {
        if (!transferred) ParcelFileDescriptor.adoptFd(fd).close()
    }
    return transferred
}

/** One worker-owned machine and its workspace jobs. */
internal class AppineWorkerMachine(
    private val fatal: () -> Unit,
    private val privatePathErrno: () -> Int,
) {
    private class Job(
        val pid: Int,
    ) {
        val tail = WorkspaceJobTail(MachineProtocol.TAIL)
        var state = if (pid > 0) MachineProtocol.LIVE else MachineProtocol.LAUNCH_FAILED
        var stop = false
        var exit = 0
    }

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val jobs = mutableMapOf<String, Job>()
    private var machine = 0L
    private var memoryUsed = 0L
    private val buffer = ByteArray(64 * 1024)

    fun init(
        store: IBinder,
        network: IBinder?,
        memoryLimit: Long,
        reply: (Bundle) -> Unit,
    ) = execute {
        if (machine == 0L) {
            NativeLibrary.ensureLoaded()
            machine =
                WorkspaceNative.start(
                    WorkspaceNative.Client(store),
                    memoryLimit,
                    network?.let(WorkspaceNative::Network),
                )
            check(machine != 0L)
            executor.scheduleWithFixedDelay({ guarded { drain() } }, 0, JOB_POLL_INTERVAL_MS, MILLISECONDS)
        }
        reply(Bundle().apply { putInt("privatePathErrno", privatePathErrno()) })
    }

    fun spawn(
        request: Bundle,
        reply: (Bundle) -> Unit,
    ) = execute {
        val id = requireNotNull(request.getString("id"))
        val existing = jobs[id]
        if (existing != null) {
            reply(stateReply(existing.state, existing.pid))
            return@execute
        }
        val argv = request.getStringArray("argv")
        val cwd = request.getString("cwd")
        if (!validSpawn(argv, cwd)) {
            reply(stateReply(MachineProtocol.LAUNCH_FAILED, -1))
            return@execute
        }
        val pid = WorkspaceJobNative.spawn(machine, argv!!, cwd!!)
        val job = Job(pid)
        jobs[id] = job
        applyMemoryLimit(request)
        reply(stateReply(job.state, pid))
    }

    fun step(
        request: Bundle,
        reply: (Bundle) -> Unit,
    ) = execute {
        if (BuildConfig.DEBUG && request.getBoolean("probeReaim")) {
            val errno = if (machine != 0L) WorkspaceProbeNative.probeReaim(machine) else -1
            reply(Bundle().apply { putInt("errno", errno) })
            return@execute
        }
        applyNetwork(request)
        val id = request.getString("id") ?: return@execute reply(Bundle())
        val job = jobs[id] ?: return@execute reply(Bundle())
        val offset = request.getLong("offset", -1)
        if (offset < 0) return@execute reply(Bundle())
        if (request.getBoolean("stop")) job.stop = true
        applyMemoryLimit(request)
        reply(frame(job, offset))
    }

    fun forget(id: String) =
        execute {
            val job = jobs[id] ?: return@execute
            if (job.state != MachineProtocol.LIVE) jobs.remove(id)
        }

    fun bridge(
        port: Int,
        descriptor: ParcelFileDescriptor,
        reply: (Bundle) -> Unit,
    ) = execute {
        val valid = machine != 0L && port in 1..MAX_PORT
        val deadline = SystemClock.elapsedRealtime() + BRIDGE_WAIT_MS
        var reachable = valid && ServiceJobNative.listening(machine, port)
        while (!reachable && valid && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(BRIDGE_POLL_MS)
            reachable = ServiceJobNative.listening(machine, port)
        }
        val bridged =
            if (!reachable) {
                descriptor.close()
                false
            } else {
                bridgeToGuest(machine, port, descriptor)
            }
        reply(Bundle().apply { putBoolean("bridged", bridged) })
    }

    fun trimMemory() =
        execute {
            if (machine != 0L) NativeMachine.trimMemory(machine)
        }

    private fun validSpawn(
        argv: Array<String>?,
        cwd: String?,
    ): Boolean =
        argv != null &&
            cwd != null &&
            machine != 0L &&
            jobs.size < MachineProtocol.MAX_JOBS &&
            MachineProtocol.valid(argv, cwd)

    private fun stateReply(
        state: Int,
        pid: Int,
    ): Bundle =
        Bundle().apply {
            putInt(STATE_KEY, state)
            putInt(PID_KEY, pid)
        }

    private fun applyNetwork(request: Bundle) {
        if (request.getBoolean("networkOff") && machine != 0L) {
            WorkspaceNative.networkOff(machine)
        }
    }

    private fun applyMemoryLimit(request: Bundle) {
        val limit = request.getLong("memoryLimit")
        if (limit > 0) memoryUsed = WorkspaceNative.setMemoryLimit(machine, limit)
    }

    private fun frame(
        job: Job,
        offset: Long,
    ): Bundle {
        val slice = job.tail.read(offset, MachineProtocol.CHUNK)
        return Bundle().apply {
            putLong("memoryUsed", memoryUsed)
            putInt(STATE_KEY, job.state)
            putLong("offset", slice.offset)
            putByteArray("output", slice.bytes)
            if (job.state != MachineProtocol.LIVE) {
                putLong("end", job.tail.end)
                putInt("exit", job.exit)
            }
        }
    }

    private fun drain() {
        for (job in jobs.values) {
            if (job.state != MachineProtocol.LIVE) continue
            val result = WorkspaceJobNative.poll(machine, job.pid, job.stop, buffer)
            check(result >= 0)
            val size = result.toInt()
            if (size != 0) job.tail.append(job.tail.end, buffer, size)
            when ((result ushr JOB_RESULT_STATE_SHIFT).toInt()) {
                0 -> Unit
                1 -> job.state = MachineProtocol.EXITED
                2 -> job.state = MachineProtocol.STOPPED
                else -> error("Invalid Appine job status")
            }
            if (job.state != MachineProtocol.LIVE) job.exit = (result ushr JOB_RESULT_EXIT_SHIFT).toShort().toInt()
        }
    }

    private fun execute(block: () -> Unit) {
        executor.execute { guarded(block) }
    }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            fatal()
        } catch (_: LinkageError) {
            fatal()
        }
    }
}
