package io.github.mthli.appine

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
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
    private val pending = mutableMapOf<String, Pending>()
    private val lock = Any()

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
            val record = ownerRecordLocked(owner, key)
            if (record != null && local.contains(record.workspace)) {
                val enabled = networkSwitch.enabled(record.workspace)
                if (network && !enabled) {
                    val token = pendingLocked(caller, key, network = true, record.workspace, existing = true)
                    return@withRegistry RequestOutcome(record.workspace, network = enabled, approval = token)
                }
                return@withRegistry RequestOutcome(record.workspace, granted = true, network = enabled)
            }
            val taken =
                (
                    local.names() +
                        pending.values
                            .filterNot {
                                it.caller.packageName == caller.packageName &&
                                    it.caller.uid == caller.uid &&
                                    it.key == key
                            }.map { it.workspace }
                ).toSet()
            val workspace = WorkspaceNaming.unique(caller.label, taken)
            val token = pendingLocked(caller, key, network, workspace, existing = false)
            RequestOutcome(workspace, network = network, approval = token)
        }

    fun approval(token: String): ApprovalInfo? =
        synchronized(lock) {
            purgePendingLocked()
            val held = pending[token] ?: return null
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
            purgePendingLocked()
            val held = pending.remove(token) ?: return@withRegistry false
            if (!allow) return@withRegistry false
            val current =
                PackageIdentity.resolveCaller(appContext.packageManager, held.caller.packageName, held.caller.uid)
                    ?: return@withRegistry false
            if (current.certDigest != held.caller.certDigest) return@withRegistry false
            sweepLocked()
            val owner = current.owner()
            val record = ownerRecordLocked(owner, held.key)
            if (held.existing || record != null) {
                val workspace = record?.workspace ?: return@withRegistry false
                return@withRegistry !held.network || networkSwitch.set(workspace, true)
            }
            createOwned(held, current, owner)
        }

    fun resolve(
        caller: AppCaller,
        key: String?,
    ): Status? =
        withRegistry(lock) {
            sweepLocked()
            if (key == null || !LocalWorkspace.isValidName(key)) return@withRegistry null
            val record = ownerRecordLocked(caller.owner(), key) ?: return@withRegistry null
            if (!local.contains(record.workspace)) {
                owners.remove(record.workspace)
                return@withRegistry null
            }
            Status(record.workspace, record.owner, networkSwitch.enabled(record.workspace))
        }

    fun owns(
        caller: AppCaller,
        workspace: String,
    ): Boolean =
        withRegistry(lock) {
            sweepLocked()
            owners.record(workspace)?.owner == caller.owner() && local.contains(workspace)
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
                    !open || (owner != null && record?.owner != owner) -> false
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
                val record = owners.record(workspace)
                if (record != null) {
                    if (!owners.remove(workspace)) return@withRegistry false
                    WorkspaceJobs.get(appContext).appCommands.stopWorkspace(workspace, record.owner)
                }
                if (!networkSwitch.set(workspace, false)) return@withRegistry false
                val worker = WorkspaceJobs.get(appContext).liveWorkers[workspace]
                worker?.commands?.networkOff()
                true
            }
        if (!revoked) return false
        return WorkspaceJobs
            .get(appContext)
            .appCommands
            .awaitRevocation(workspace, DETACH_REVOCATION_TIMEOUT_MS)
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
                val record =
                    ownerRecordLocked(caller.owner(), key)
                        ?: throw FileNotFoundException("Workspace access not granted")
                if (!local.contains(record.workspace)) {
                    owners.remove(record.workspace)
                    throw FileNotFoundException("Workspace is not open")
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
        val taken = local.names().toSet()
        var workspace =
            held.workspace.takeIf {
                it !in taken && LocalWorkspace.isValidName(it)
            } ?: WorkspaceNaming.unique(caller.label, taken)
        if (!local.create(workspace)) {
            workspace = WorkspaceNaming.unique(caller.label, local.names().toSet())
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

    private fun ownerRecordLocked(
        owner: AppOwner,
        key: String,
    ): WorkspaceOwnerRecord? = owners.all().firstOrNull { it.owner == owner && it.key == key }

    private fun pendingLocked(
        caller: AppCaller,
        key: String,
        network: Boolean,
        workspace: String,
        existing: Boolean,
    ): String {
        purgePendingLocked()
        pending.values.removeAll {
            it.caller.packageName == caller.packageName && it.caller.uid == caller.uid && it.key == key
        }
        val token = UUID.randomUUID().toString()
        val now = SystemClock.elapsedRealtime()
        pending[token] =
            Pending(caller, key, network, workspace, existing, now + APPROVAL_TIMEOUT_MS)
        return token
    }

    private fun purgePendingLocked() {
        val now = SystemClock.elapsedRealtime()
        pending.values.removeAll { it.expiresAt <= now }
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

        /** Detach's wait bounds the worker reply timeout with a margin; it never blocks the main thread. */
        private const val DETACH_REVOCATION_TIMEOUT_MS = WORKER_START_TIMEOUT_MS + 10_000L
    }
}
