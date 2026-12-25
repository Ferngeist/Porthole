package io.github.mthli.appine

import android.os.SystemClock
import java.util.UUID

/** A workspace request waiting for the user's answer. */
internal data class PendingRequest(
    val caller: AppCaller,
    val key: String,
    val network: Boolean,
    val workspace: String,
    val existing: Boolean,
    val expiresAt: Long,
)

/**
 * Requests waiting for approval, by token. Any installed app can ask, so each app holds at most
 * [MAX_PER_APP]; asking for one more key drops its oldest. The caller synchronizes access.
 */
internal class PendingRequests(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val entries = linkedMapOf<String, PendingRequest>()

    fun approval(token: String): PendingRequest? {
        purge()
        return entries[token]
    }

    fun remove(token: String): PendingRequest? {
        purge()
        return entries.remove(token)
    }

    fun takenExcept(
        caller: AppCaller,
        key: String,
    ): List<String> = entries.values.filterNot { it.from(caller) && it.key == key }.map { it.workspace }

    fun issue(
        caller: AppCaller,
        key: String,
        network: Boolean,
        workspace: String,
        existing: Boolean,
    ): String {
        purge()
        entries.values.removeAll { it.from(caller) && it.key == key }
        val held = entries.filterValues { it.from(caller) }.keys
        if (held.size >= MAX_PER_APP) entries.remove(held.first())
        val token = UUID.randomUUID().toString()
        entries[token] = PendingRequest(caller, key, network, workspace, existing, clock() + APPROVAL_TIMEOUT_MS)
        return token
    }

    private fun PendingRequest.from(other: AppCaller): Boolean =
        caller.packageName == other.packageName && caller.uid == other.uid

    private fun purge() {
        val now = clock()
        entries.values.removeAll { it.expiresAt <= now }
    }

    companion object {
        const val MAX_PER_APP = 8
        private const val APPROVAL_TIMEOUT_MS = 120_000L
    }
}
