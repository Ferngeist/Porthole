package io.github.mthli.appine

import android.os.SystemClock
import android.system.OsConstants
import java.util.UUID

/** Runs a guest command in a bound machine and checks the worker cannot open host-private files. */
internal fun Machine.assertGuestWorks(script: String = "echo guest-ok"): String {
    val output = runGuestCommand(script)
    val denied =
        setOf(
            OsConstants.EACCES,
            OsConstants.EPERM,
            OsConstants.ENOENT,
        )
    check(privatePathError in denied) { "Worker did not deny host private storage (errno $privatePathError)" }
    return output
}

internal fun Machine.runGuestCommand(script: String): String {
    openJobsIfNeeded(0)
    val id = "probe-${UUID.randomUUID()}"
    var argv: Array<String>? = arrayOf("/bin/sh", "-c", script)
    var offset = 0L
    val output = StringBuilder()
    val deadline = SystemClock.elapsedRealtime() + PROBE_TIMEOUT_MS
    while (SystemClock.elapsedRealtime() < deadline) {
        val frame = commands.stepJob(id, offset, false, argv, ".", 0)
        argv = null
        val bytes = requireNotNull(frame.getByteArray("output"))
        offset = frame.getLong("offset") + bytes.size
        output.append(bytes.toString(Charsets.UTF_8))
        if (frame.getInt("state") != MachineProtocol.LIVE) {
            check(frame.getInt("state") == MachineProtocol.EXITED) { "Guest probe failed: $output" }
            val exit = frame.getInt("exit")
            check(exit == 0) { "Guest probe exited $exit: $output" }
            return output.toString()
        }
        SystemClock.sleep(20)
    }
    error("Guest probe timed out")
}

private const val PROBE_TIMEOUT_MS = 30_000L
