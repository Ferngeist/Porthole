package io.github.mthli.appine

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.content.edit
import com.tamimarafat.porthole.api.WorkspaceApi
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/**
 * Durable app ownership of workspaces: caller-scoped keys, approval requests, owner-gone checks
 * and Detach. Porthole's workspace store and owner sidecars are the source of truth.
 */
internal class AppWorkspaces private constructor(
    context: Context,
) {
    data class RequestOutcome(
        val workspace: String? = null,
        val granted: Boolean = false,
        val network: Boolean = false,
        val approval: String? = null,
        val reason: String? = null,
    )

    data class Status(
        val workspace: String,
        val owner: AppOwner,
        val network: Boolean,
    )

    data class OwnerInfo(
        val label: String,
        val owner: AppOwner,
        val key: String,
    )

    data class ApprovalInfo(
        val label: String,
        val packageName: String,
        val certDigest: String,
        val workspace: String,
        val network: Boolean,
    )

    private data class Pending(
        val caller: AppCaller,
        val key: String,
        val network: Boolean,
        val workspace: String,
        val existing: Boolean,
        val expiresAt: Long,
    )

    private val appContext = context.applicationContext
    private val local = LocalWorkspace(appContext)
    private val owners = WorkspaceOwners(appContext)
    private val networkSwitch = WorkspaceNetworkSwitch(appContext)
    private val deleting = Deletions()
    private val pending = PendingRequests()
    private val lock = Any()

    init {
        synchronized(lock) { deleting.recoverLocked() }
    }

    fun request(
        caller: AppCaller,
        key: String?,
        network: Boolean,
    ): RequestOutcome =
        withRegistry(lock) {
            sweepLocked()
            if (key == null || !LocalWorkspace.isValidName(key)) {
                return@withRegistry RequestOutcome(reason = WorkspaceApi.INVALID_ARGUMENT)
            }
            val owner = caller.owner()
            val record = owners.all().firstOrNull { it.owner == owner && it.key == key }
            if (record != null && local.contains(record.workspace) && !deleting.contains(record.workspace)) {
                val enabled = networkSwitch.enabled(record.workspace)
                if (network && !enabled) {
                    val token = pending.issue(caller, key, network = true, record.workspace, existing = true)
                    return@withRegistry RequestOutcome(record.workspace, network = enabled, approval = token)
                }
                return@withRegistry RequestOutcome(record.workspace, granted = true, network = enabled)
            }
            val taken =
                (
                    local.names() +
                        deleting.all() +
                        pending.takenExcept(caller, key)
                ).toSet()
            val workspace = WorkspaceNaming.unique(caller.label, taken)
            val token = pending.issue(caller, key, network, workspace, existing = false)
            RequestOutcome(workspace, network = network, approval = token)
        }

    fun approval(token: String): ApprovalInfo? =
        synchronized(lock) {
            val held = pending.approval(token) ?: return null
            ApprovalInfo(
                held.caller.label,
                held.caller.packageName,
                held.caller.certDigest,
                held.workspace,
                held.network,
            )
        }

    fun decide(
        token: String,
        allow: Boolean,
    ): Boolean =
        withRegistry(lock) {
            val held = pending.remove(token) ?: return@withRegistry false
            if (!allow) return@withRegistry false
            val current =
                PackageIdentity.resolveCaller(appContext.packageManager, held.caller.packageName, held.caller.uid)
                    ?: return@withRegistry false
            if (current.certDigest != held.caller.certDigest) return@withRegistry false
            sweepLocked()
            val owner = current.owner()
            val record = owners.all().firstOrNull { it.owner == owner && it.key == held.key }
            if (held.existing || record != null) {
                val workspace = record?.workspace
                workspace != null &&
                    !deleting.contains(workspace) &&
                    (!held.network || networkSwitch.set(workspace, true))
            } else {
                createOwned(held, current, owner)
            }
        }

    fun resolve(
        caller: AppCaller,
        key: String?,
    ): Status? =
        withRegistry(lock) {
            sweepLocked()
            if (key == null || !LocalWorkspace.isValidName(key)) return@withRegistry null
            val owner = caller.owner()
            val record = owners.all().firstOrNull { it.owner == owner && it.key == key } ?: return@withRegistry null
            if (!local.contains(record.workspace)) {
                owners.remove(record.workspace)
                return@withRegistry null
            }
            if (deleting.contains(record.workspace)) return@withRegistry null
            Status(record.workspace, record.owner, networkSwitch.enabled(record.workspace))
        }

    fun owns(
        caller: AppCaller,
        workspace: String,
    ): Boolean =
        withRegistry(lock) {
            sweepLocked()
            owners.record(workspace)?.owner == caller.owner() &&
                local.contains(workspace) &&
                !deleting.contains(workspace)
        }

    /**
     * Runs [block] under the registry lock after sweeping stale owner records. The block receives
     * a check that [owner] (when non-null) still owns [workspace] and that [workspace] is open.
     * Admission takes the jobs lock inside, matching Detach's registry → jobs lock order.
     */
    internal fun <T> underRegistry(block: (owns: (String, AppOwner?) -> Boolean) -> T): T =
        withRegistry(lock) {
            sweepLocked()
            block { workspace, owner ->
                val record = owners.record(workspace)
                val open = local.contains(workspace)
                when {
                    !open || deleting.contains(workspace) || (owner != null && record?.owner != owner) -> false
                    owner == null -> true
                    PackageIdentity.installedOwner(appContext.packageManager, owner.packageName) == owner -> true
                    else -> {
                        owners.remove(workspace)
                        WorkspaceJobs.get(appContext).appCommands.stopWorkspace(workspace)
                        false
                    }
                }
            }
        }

    fun owners(): Map<String, OwnerInfo> =
        withRegistry(lock) {
            sweepLocked()
            owners
                .all()
                .mapNotNull { record ->
                    if (!local.contains(record.workspace)) return@mapNotNull null
                    record.workspace to
                        OwnerInfo(
                            PackageIdentity.label(appContext.packageManager, record.owner.packageName),
                            record.owner,
                            record.key,
                        )
                }.toMap()
        }

    fun ownerOf(workspace: String): OwnerInfo? =
        withRegistry(lock) {
            sweepLocked()
            val record = owners.record(workspace) ?: return@withRegistry null
            if (!local.contains(workspace)) {
                owners.remove(workspace)
                return@withRegistry null
            }
            OwnerInfo(
                PackageIdentity.label(appContext.packageManager, record.owner.packageName),
                record.owner,
                record.key,
            )
        }

    fun detach(workspace: String): Boolean {
        val revoked =
            withRegistry(lock) {
                sweepLocked()
                revokeAccessLocked(workspace, destroy = false)
            }
        if (!revoked) return false
        return WorkspaceJobs
            .get(appContext)
            .appCommands
            .awaitRevocation(workspace, REVOCATION_TIMEOUT_MS)
    }

    /**
     * Permanently removes a workspace after revoking access and confirming worker/broker teardown.
     * On failure access stays revoked and a retry repeats the remaining cleanup; true only once the
     * store and its settings are gone.
     */
    fun delete(workspace: String): Boolean {
        if (!LocalWorkspace.isValidName(workspace)) return false
        val jobs = WorkspaceJobs.get(appContext)
        val store = File(LocalWorkspace.directory(appContext), workspace)
        val token =
            withRegistry(lock) {
                sweepLocked()
                val marked = deleting.mark(workspace)
                if (marked != null) {
                    jobs.appCommands.blockAdmission(workspace)
                    marked.takeIf { revokeAccessLocked(workspace, destroy = true) }
                } else {
                    null
                }
            }
        if (token == null) return false
        val ready =
            jobs.appCommands.awaitRevocation(workspace, REVOCATION_TIMEOUT_MS) &&
                runCatching { Machines.assertIdle(store) }.isSuccess
        if (!ready) return false
        // Provisioning takes this lock too, so the tombstoned name stays reserved until storage,
        // ownership and settings are all clean instead of a replacement losing its new grant.
        return withRegistry(lock) { deleting.finish(workspace, jobs, token) }
    }

    /** True while a delete has started but not finished; the workspace is still offered for retry. */
    fun isDeleting(workspace: String): Boolean =
        synchronized(lock) {
            LocalWorkspace.isValidName(workspace) && deleting.contains(workspace)
        }

    /** Shared Detach/Delete revocation; caller holds the registry lock. */
    private fun revokeAccessLocked(
        workspace: String,
        destroy: Boolean,
    ): Boolean {
        val record = owners.record(workspace)
        if (record != null && !owners.remove(workspace)) return false
        val jobs = WorkspaceJobs.get(appContext)
        jobs.localPorts.closeAll(workspace)
        if (destroy) jobs.appCommands.blockAdmission(workspace)
        val owner = if (destroy) null else record?.owner
        if (destroy || owner != null) jobs.appCommands.stopWorkspace(workspace, owner, destroy)
        if (!networkSwitch.set(workspace, false)) return false
        val worker = jobs.liveWorkers[workspace]
        worker?.commands?.networkOff()
        return true
    }

    fun openStream(
        caller: AppCaller,
        key: String,
        port: Int,
    ): ParcelFileDescriptor {
        // Reserve under the registry lock so Detach cannot close the machine before the stream exists.
        val reserved =
            withRegistry(lock) {
                sweepLocked()
                val owner = caller.owner()
                val record =
                    owners.all().firstOrNull { it.owner == owner && it.key == key }
                        ?: throw FileNotFoundException("Workspace access not granted")
                val open = local.contains(record.workspace)
                if (!open || deleting.contains(record.workspace)) {
                    if (!open) owners.remove(record.workspace)
                    throw FileNotFoundException(if (open) "Workspace access not granted" else "Workspace is not open")
                }
                WorkspaceJobs.get(appContext).ports.reserve(record.workspace, port)
            }
        return reserved.connect()
    }

    private fun createOwned(
        held: Pending,
        caller: AppCaller,
        owner: AppOwner,
    ): Boolean {
        val taken = local.names().toSet() + deleting.all()
        var workspace =
            held.workspace.takeIf {
                it !in taken && LocalWorkspace.isValidName(it)
            } ?: WorkspaceNaming.unique(caller.label, taken)
        if (!local.create(workspace)) {
            workspace = WorkspaceNaming.unique(caller.label, local.names().toSet() + deleting.all())
            if (!local.create(workspace)) return false
        }
        if (!owners.save(WorkspaceOwnerRecord(workspace, held.key, owner))) {
            File(LocalWorkspace.directory(appContext), workspace).deleteRecursively()
            return false
        }
        if (held.network && !networkSwitch.set(workspace, true)) {
            owners.remove(workspace)
            File(LocalWorkspace.directory(appContext), workspace).deleteRecursively()
            return false
        }
        return true
    }

    private fun sweepLocked() {
        val gone = mutableListOf<String>()
        for (record in owners.all()) {
            val installed =
                PackageIdentity.installedOwner(appContext.packageManager, record.owner.packageName) == record.owner
            if (!installed || !local.contains(record.workspace)) {
                owners.remove(record.workspace)
                gone.add(record.workspace)
            }
        }
        gone.forEach { WorkspaceJobs.get(appContext).appCommands.stopWorkspace(it) }
    }

    /** Durable delete tombstones: the name stays reserved and access stays revoked across restarts. */
    private inner class Deletions {
        private val saved = appContext.getSharedPreferences("workspace-deleting-v2", Context.MODE_PRIVATE)

        fun all(): Set<String> =
            saved
                .all
                .keys
                .filter { LocalWorkspace.isValidName(it) && token(it) != null }
                .toSet()

        fun entries(): Map<String, String> =
            all().mapNotNull { workspace -> token(workspace)?.let { workspace to it } }.toMap()

        fun token(workspace: String): String? = saved.getString(workspace, null)?.takeIf { it.isNotBlank() }

        fun contains(workspace: String): Boolean = token(workspace) != null

        fun mark(workspace: String): String? {
            val token = UUID.randomUUID().toString()
            val before = token(workspace)
            val update = saved.edit().putString(workspace, token)
            if (update.commit()) return token
            saved.edit { if (before == null) remove(workspace) else putString(workspace, before) }
            return null
        }

        fun clear(
            workspace: String,
            token: String,
        ): Boolean {
            if (this.token(workspace) != token) return false
            val update = saved.edit().remove(workspace)
            if (update.commit()) return true
            saved.edit { putString(workspace, token) }
            return false
        }

        fun finish(
            workspace: String,
            jobs: WorkspaceJobs,
            token: String,
        ): Boolean {
            if (this.token(workspace) != token) return false
            val cleaned =
                local.delete(workspace) &&
                    owners.remove(workspace) &&
                    networkSwitch.remove(workspace) &&
                    clear(workspace, token)
            if (!cleaned) return false
            jobs.appCommands.unblockAdmission(workspace)
            return true
        }

        /** Re-applies durable delete state after a host restart before anything can reuse the name. */
        fun recoverLocked() {
            val jobs = WorkspaceJobs.get(appContext)
            for ((workspace, token) in entries()) {
                jobs.appCommands.blockAdmission(workspace)
                val ownerRemoved = owners.remove(workspace)
                networkSwitch.set(workspace, false)
                jobs.appCommands.stopWorkspace(workspace, destroy = true)
                if (!local.contains(workspace) && ownerRemoved) {
                    val settingsRemoved = networkSwitch.remove(workspace)
                    if (settingsRemoved && clear(workspace, token)) {
                        jobs.appCommands.unblockAdmission(workspace)
                    }
                }
            }
        }
    }

    private inner class PendingRequests {
        private val entries = mutableMapOf<String, Pending>()

        fun approval(token: String): Pending? {
            purge()
            return entries[token]
        }

        fun remove(token: String): Pending? {
            purge()
            return entries.remove(token)
        }

        fun takenExcept(
            caller: AppCaller,
            key: String,
        ): List<String> =
            entries.values
                .filterNot {
                    it.caller.packageName == caller.packageName &&
                        it.caller.uid == caller.uid &&
                        it.key == key
                }.map { it.workspace }

        fun issue(
            caller: AppCaller,
            key: String,
            network: Boolean,
            workspace: String,
            existing: Boolean,
        ): String {
            purge()
            entries.values.removeAll {
                it.caller.packageName == caller.packageName && it.caller.uid == caller.uid && it.key == key
            }
            val token = UUID.randomUUID().toString()
            val now = SystemClock.elapsedRealtime()
            entries[token] = Pending(caller, key, network, workspace, existing, now + APPROVAL_TIMEOUT_MS)
            return token
        }

        private fun purge() {
            val now = SystemClock.elapsedRealtime()
            entries.values.removeAll { it.expiresAt <= now }
        }
    }

    companion object {
        private const val APPROVAL_TIMEOUT_MS = 120_000L

        @Volatile private var instance: AppWorkspaces? = null

        fun get(context: Context): AppWorkspaces =
            instance ?: synchronized(this) {
                instance ?: AppWorkspaces(context.applicationContext).also { instance = it }
            }

        /**
         * Runs [block] under [lock]. Revocations it starts run off the locks; sweeps return
         * without waiting for them and only Detach joins a workspace's shared completion.
         */
        private fun <T> withRegistry(
            lock: Any,
            block: () -> T,
        ): T = synchronized(lock) { block() }

        /** Revocation waits bound the worker reply timeout with a margin; never called on the main thread. */
        private const val REVOCATION_TIMEOUT_MS = WORKER_START_TIMEOUT_MS + 10_000L
    }
}
