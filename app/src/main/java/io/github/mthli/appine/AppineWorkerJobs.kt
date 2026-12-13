package io.github.mthli.appine

import android.os.Bundle
import android.os.IBinder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS

private const val MAX_JOB_CWD_BYTES = 1024
private const val MAX_JOB_ARGV_BYTES = 16 * 1024
private const val UTF8_ONE_BYTE_LIMIT = 0x80
private const val UTF8_TWO_BYTE_LIMIT = 0x800
private const val UTF8_SUPPLEMENTARY_BYTES = 4
private const val UTF8_THREE_BYTE_LENGTH = 3
private const val JOB_POLL_INTERVAL_MS = 10L
private const val JOB_RESULT_STATE_SHIFT = 48
private const val JOB_RESULT_EXIT_SHIFT = 32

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

/** Private Messenger protocol; only the host's own job runner sends it. */
internal object WorkerJobProtocol {
    const val INIT = 5
    const val STEP = 6
    const val FORGET = 7
    const val WORKER_TAIL = 128 * 1024
    const val CHUNK = 16 * 1024
    const val MAX_JOBS = 32
    const val MAX_ARGUMENTS = 64
    const val LIVE = 1
    const val EXITED = 2
    const val STOPPED = 3
    const val LAUNCH_FAILED = 4

    fun valid(
        argv: Array<out String>,
        cwd: String,
    ): Boolean = validArgv(argv) && validCwd(cwd)

    private fun validArgv(argv: Array<out String>): Boolean {
        if (argv.isEmpty() || argv.size > MAX_ARGUMENTS) return false
        if (argv[0].isEmpty() || argv[0].startsWith('-')) return false
        // At most MAX_ARGUMENTS sizes of at most 4096 each, so the sum cannot overflow.
        val sizes = argv.map { utf8Length(it, 4096) }
        return sizes.none { it < 0 } && sizes.sum() <= MAX_JOB_ARGV_BYTES
    }

    private fun validCwd(cwd: String): Boolean =
        utf8Length(cwd, MAX_JOB_CWD_BYTES) >= 0 && !cwd.startsWith('/') && ".." !in cwd.split('/')

    private fun utf8Length(
        value: String,
        max: Int,
    ): Int {
        if (value.length > max) return -1
        // -1 marks a rejected value (NUL, lone surrogate or over max) and ends the scan.
        var length = 0
        var index = 0
        while (length >= 0 && index < value.length) {
            val c = value[index++]
            val bytes =
                when {
                    c == '\u0000' -> -1
                    c.code < UTF8_ONE_BYTE_LIMIT -> 1
                    c.code < UTF8_TWO_BYTE_LIMIT -> 2
                    c.isHighSurrogate() && index < value.length && value[index++].isLowSurrogate() ->
                        UTF8_SUPPLEMENTARY_BYTES
                    c.isSurrogate() -> -1
                    else -> UTF8_THREE_BYTE_LENGTH
                }
            length = if (bytes < 0 || length + bytes > max) -1 else length + bytes
        }
        return length
    }
}

/** Drain guest pipes on a worker-owned executor, not on a client or Binder dispatch thread. */
internal class AppineWorkerJobs(
    private val fatal: () -> Unit,
) {
    private class Job(
        val pid: Int,
    ) {
        val tail = WorkspaceJobTail(WorkerJobProtocol.WORKER_TAIL)
        var state = if (pid > 0) WorkerJobProtocol.LIVE else WorkerJobProtocol.LAUNCH_FAILED
        var stop = false
        var exit = 0
    }

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val jobs = mutableMapOf<String, Job>()
    private var machine = 0L
    private var memoryUsed = 0L
    private val buffer = ByteArray(64 * 1024)

    fun init(
        endpoint: IBinder,
        memoryLimit: Long,
        reply: (Bundle) -> Unit,
    ) = execute {
        if (machine == 0L) {
            NativeLibrary.ensureLoaded()
            machine = WorkspaceNative.start(WorkspaceNative.Client(endpoint), memoryLimit)
            check(machine != 0L)
            executor.scheduleWithFixedDelay({ guarded { drain() } }, 0, JOB_POLL_INTERVAL_MS, MILLISECONDS)
        }
        reply(Bundle())
    }

    fun trimMemory() =
        execute {
            if (machine != 0L) NativeMachine.trimMemory(machine)
        }

    fun step(
        request: Bundle,
        reply: (Bundle) -> Unit,
    ) = execute {
        val id = requireNotNull(request.getString("job"))
        val offset = request.getLong("offset", -1)
        require(offset >= 0)
        val job =
            jobs.getOrPut(id) {
                val argv = requireNotNull(request.getStringArray("argv"))
                val cwd = requireNotNull(request.getString("cwd"))
                check(machine != 0L && jobs.size < WorkerJobProtocol.MAX_JOBS && WorkerJobProtocol.valid(argv, cwd))
                Job(WorkspaceJobNative.spawn(machine, argv, cwd))
            }
        if (request.getBoolean("stop")) job.stop = true
        val limit = request.getLong("memoryLimit")
        if (limit > 0) memoryUsed = WorkspaceNative.setMemoryLimit(machine, limit)
        val slice = job.tail.read(offset, WorkerJobProtocol.CHUNK)
        reply(
            Bundle().apply {
                putLong("memoryUsed", memoryUsed)
                putInt("state", job.state)
                putLong("offset", slice.offset)
                putByteArray("output", slice.bytes)
                if (job.state != WorkerJobProtocol.LIVE) {
                    putLong("end", job.tail.end)
                    putInt("exit", job.exit)
                }
            },
        )
    }

    fun forget(id: String) =
        execute {
            if (jobs[id]?.state != WorkerJobProtocol.LIVE) jobs.remove(id)
        }

    private fun drain() {
        for (job in jobs.values) {
            if (job.state != WorkerJobProtocol.LIVE) continue
            val result = WorkspaceJobNative.poll(machine, job.pid, job.stop, buffer)
            check(result >= 0)
            val size = result.toInt()
            if (size != 0) job.tail.append(job.tail.end, buffer, size)
            when ((result ushr JOB_RESULT_STATE_SHIFT).toInt()) {
                0 -> Unit
                1 -> job.state = WorkerJobProtocol.EXITED
                2 -> job.state = WorkerJobProtocol.STOPPED
                else -> error("Invalid Appine job status")
            }
            if (job.state != WorkerJobProtocol.LIVE) job.exit = (result ushr JOB_RESULT_EXIT_SHIFT).toShort().toInt()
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
