package io.github.mthli.appine

import android.content.Context
import androidx.core.content.edit
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService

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
    val owner: AppOwner? = null,
) {
    /** Space-separated, each field URL-encoded, so no argument can break the framing. */
    fun encode(): String {
        val fields =
            mutableListOf(id, workspaceId, cwd, delayMs.toString()) +
                listOfNotNull(owner?.packageName, owner?.certDigest) +
                argv
        val prefix = if (owner != null) "$VERSION_PREFIX " else ""
        return prefix + fields.joinToString(" ") { enc(it) }
    }

    companion object {
        private const val VERSION_PREFIX = "v2"
        private const val DELAY_FIELD = 3
        private const val LEGACY_FIELDS = 4
        private const val OWNER_FIELDS = 6

        fun decode(line: String): KeepRunningCommand? =
            runCatching {
                val owned = line.startsWith("$VERSION_PREFIX ")
                val body = if (owned) line.removePrefix("$VERSION_PREFIX ") else line
                val fields = body.split(' ').map { URLDecoder.decode(it, Charsets.UTF_8.name()) }
                val fixed = if (owned) OWNER_FIELDS else LEGACY_FIELDS
                require(fields.size > fixed)
                val owner =
                    if (owned) {
                        val packageName = fields[4]
                        val digest = fields[5]
                        require(packageName.isNotBlank() && digest.matches(Regex("[0-9a-f]{64}(:[0-9a-f]{64})*")))
                        AppOwner(packageName, digest)
                    } else {
                        null
                    }
                KeepRunningCommand(
                    fields[0],
                    fields[1],
                    fields.drop(fixed),
                    fields[2],
                    fields[DELAY_FIELD].toLong(),
                    owner,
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
        synchronized(lock) { saved.all.values.mapNotNull { (it as? String)?.let(KeepRunningCommand::decode) } }

    fun get(id: String): KeepRunningCommand? =
        synchronized(lock) { saved.getString(id, null)?.let(KeepRunningCommand::decode) }

    /** False when the disk commit failed, so the caller does not start what would not come back. */
    fun save(command: KeepRunningCommand): Boolean =
        synchronized(lock) {
            val before = saved.getString(command.id, null)
            val update = saved.edit().putString(command.id, command.encode())
            if (update.commit()) return true
            // SharedPreferences changes its in-memory snapshot even when disk commit fails.
            saved.edit { putString(command.id, before) }
            false
        }

    /**
     * Updates a saved command's backoff without re-creating an entry that was stopped: null when
     * the entry is gone, false when the disk commit failed (the old delay is restored).
     */
    fun updateDelay(
        id: String,
        delayMs: Long,
    ): Boolean? =
        synchronized(lock) {
            val command = saved.getString(id, null)?.let(KeepRunningCommand::decode) ?: return null
            val before = saved.getString(id, null)
            val update = saved.edit().putString(id, command.copy(delayMs = delayMs).encode())
            if (update.commit()) return true
            saved.edit { putString(id, before) }
            false
        }

    fun remove(id: String) = synchronized(lock) { saved.edit(commit = true) { remove(id) } }

    private companion object {
        private val lock = Any()
    }
}

/**
 * Schedules the saved keep-running retries; admission and pending claims live under the jobs lock.
 */
internal class KeepRunningRestarts(
    private val executor: ScheduledExecutorService,
    private val onSchedule: (String, Long, String?) -> Unit,
    private val onResume: () -> Unit,
) {
    /** Waits out the backoff after a run of [upMs], then starts [id] again unless it was stopped. */
    fun schedule(
        id: String,
        upMs: Long,
        claim: String? = null,
    ) = onSchedule(id, upMs, claim)

    /** Starts each saved command that has no run or pending restart; the service calls this once it is up. */
    fun resume(): Future<*> = executor.submit(onResume)
}
