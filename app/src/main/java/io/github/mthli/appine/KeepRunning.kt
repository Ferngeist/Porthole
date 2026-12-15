package io.github.mthli.appine

import android.content.Context
import androidx.core.content.edit
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.MILLISECONDS

/** How long to wait before starting a keep-running command again. */
internal object KeepRunningBackoff {
    private const val FIRST_MS = 1_000L
    private const val MAX_MS = 5 * 60_000L
    private const val RESET_UP_MS = 10 * 60_000L

    /** [previousMs] is the last wait (0 before the first restart); [upMs] is how long the run lasted. */
    fun next(
        previousMs: Long,
        upMs: Long,
    ): Long = if (upMs >= RESET_UP_MS || previousMs <= 0) FIRST_MS else minOf(previousMs * 2, MAX_MS)
}

/** A command that is started again whenever it ends, saved so it comes back after Porthole restarts. */
internal data class KeepRunningCommand(
    val id: String,
    val workspaceId: String,
    val argv: List<String>,
    val cwd: String,
    val delayMs: Long = 0,
) {
    /** Space-separated, each field URL-encoded, so no argument can break the framing. */
    fun encode(): String = (listOf(id, workspaceId, cwd, delayMs.toString()) + argv).joinToString(" ") { enc(it) }

    companion object {
        private const val DELAY_FIELD = 3
        private const val FIXED_FIELDS = 4

        fun decode(line: String): KeepRunningCommand? =
            runCatching {
                val fields = line.split(' ').map { URLDecoder.decode(it, Charsets.UTF_8.name()) }
                require(fields.size > FIXED_FIELDS)
                KeepRunningCommand(
                    fields[0],
                    fields[1],
                    fields.drop(FIXED_FIELDS),
                    fields[2],
                    fields[DELAY_FIELD].toLong(),
                )
            }.getOrNull()

        private fun enc(field: String) = URLEncoder.encode(field, Charsets.UTF_8.name())
    }
}

/** The keep-running commands, saved before they start and removed only when the user stops them. */
internal class KeepRunningStore(
    context: Context,
) {
    private val saved = context.getSharedPreferences("keep-running-v1", Context.MODE_PRIVATE)

    fun all(): List<KeepRunningCommand> =
        saved.all.values.mapNotNull { (it as? String)?.let(KeepRunningCommand::decode) }

    fun get(id: String): KeepRunningCommand? = saved.getString(id, null)?.let(KeepRunningCommand::decode)

    /** False when the disk commit failed, so the caller does not start what would not come back. */
    fun save(command: KeepRunningCommand): Boolean {
        val before = saved.getString(command.id, null)
        val update = saved.edit().putString(command.id, command.encode())
        if (update.commit()) return true
        // SharedPreferences changes its in-memory snapshot even when disk commit fails.
        saved.edit { putString(command.id, before) }
        return false
    }

    fun remove(id: String) = saved.edit(commit = true) { remove(id) }
}

/** Starts saved keep-running commands again after their backoff, and when Porthole comes back up. */
internal class KeepRunningRestarts(
    private val store: KeepRunningStore,
    private val executor: ScheduledExecutorService,
    /** The workspace's store directory, or null when the workspace is gone. */
    private val directory: (String) -> File?,
    private val admit: (KeepRunningCommand, File) -> WorkspaceJobs.StartCode,
    /** Forgets the runs of a command, so [resume] picks it up later. */
    private val untrack: (String) -> Unit,
    private val tracked: () -> Set<String>,
) {
    /** Waits out the backoff after a run of [upMs], then starts the command again unless it was stopped meanwhile. */
    fun schedule(
        id: String,
        upMs: Long,
    ) {
        val command = store.get(id) ?: return
        val delay = KeepRunningBackoff.next(command.delayMs, upMs)
        store.save(command.copy(delayMs = delay))
        // shortcut: a plain timer, so a restart is late while the CPU sleeps; upgrade to AlarmManager if that shows up.
        executor.schedule({ restart(id) }, delay, MILLISECONDS)
    }

    /** Starts each saved command that has no run or pending restart; the service calls this once it is up. */
    fun resume() {
        executor.execute { store.all().filter { it.id !in tracked() }.forEach { restart(it.id) } }
    }

    private fun restart(id: String) {
        val command = store.get(id) ?: return
        val dir = directory(command.workspaceId) ?: return store.remove(id)
        when (admit(command, dir)) {
            WorkspaceJobs.StartCode.ACCEPTED -> Unit
            // No foreground service: the service's next start resumes it.
            WorkspaceJobs.StartCode.ACTIVATION_REQUIRED -> untrack(id)
            WorkspaceJobs.StartCode.INVALID_ARGUMENT -> store.remove(id)
            else -> schedule(id, 0)
        }
    }
}
