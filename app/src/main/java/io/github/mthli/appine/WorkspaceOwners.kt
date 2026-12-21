package io.github.mthli.appine

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.net.URLEncoder

/** One app-owned workspace: the caller's key maps to Porthole's workspace name and app owner. */
internal data class WorkspaceOwnerRecord(
    val workspace: String,
    val key: String,
    val owner: AppOwner,
) {
    fun encode(): String =
        listOf(workspace, key, owner.packageName, owner.certDigest).joinToString(" ") {
            URLEncoder.encode(it, Charsets.UTF_8.name())
        }

    companion object {
        private val DIGEST = Regex("[0-9a-f]{64}(:[0-9a-f]{64})*")
        private const val FIELD_COUNT = 4
        private const val MAX_PACKAGE_LENGTH = 255

        fun decode(line: String): WorkspaceOwnerRecord? =
            runCatching {
                val fields = line.split(' ').map { URLDecoder.decode(it, Charsets.UTF_8.name()) }
                require(fields.size == FIELD_COUNT)
                val (workspace, key, packageName) = fields
                val digest = fields.last()
                require(LocalWorkspace.isValidName(workspace))
                require(LocalWorkspace.isValidName(key))
                require(
                    packageName.isNotBlank() &&
                        packageName.length <= MAX_PACKAGE_LENGTH &&
                        packageName.all { !it.isWhitespace() },
                )
                require(DIGEST.matches(digest))
                WorkspaceOwnerRecord(workspace, key, AppOwner(packageName, digest))
            }.getOrNull()
    }
}

/** Durable owner records in sidecar files beside each workspace store. */
internal class WorkspaceOwners(
    context: Context,
) {
    private val root = LocalWorkspace.directory(context)
    private val lock = Any()

    fun all(): List<WorkspaceOwnerRecord> =
        synchronized(lock) {
            root
                .listFiles()
                .orEmpty()
                .filter { it.isFile && !it.name.startsWith('.') && it.name.endsWith(OWNER_SUFFIX) }
                .mapNotNull { file ->
                    val workspace = file.name.removeSuffix(OWNER_SUFFIX)
                    runCatching { file.readText() }.getOrNull()?.let(WorkspaceOwnerRecord::decode)?.takeIf {
                        it.workspace == workspace
                    }
                }.sortedBy { it.workspace }
        }

    fun record(workspace: String): WorkspaceOwnerRecord? =
        synchronized(lock) {
            if (!LocalWorkspace.isValidName(workspace)) return null
            val file = file(workspace)
            if (!file.isFile) return null
            runCatching { file.readText() }.getOrNull()?.let(WorkspaceOwnerRecord::decode)?.takeIf {
                it.workspace == workspace
            }
        }

    fun save(record: WorkspaceOwnerRecord): Boolean =
        synchronized(lock) {
            val target = file(record.workspace)
            val staging = File(root, ".${record.workspace}$OWNER_SUFFIX.tmp")
            try {
                if (!root.isDirectory && !root.mkdirs()) return false
                FileOutputStream(staging).use { stream ->
                    stream.write(record.encode().toByteArray(Charsets.UTF_8))
                    stream.fd.sync()
                }
                Os.rename(staging.path, target.path)
                syncDirectory(root)
                true
            } catch (_: Exception) {
                staging.delete()
                false
            }
        }

    fun remove(workspace: String): Boolean =
        synchronized(lock) {
            if (!LocalWorkspace.isValidName(workspace)) return false
            val target = file(workspace)
            if (!target.exists()) return true
            try {
                check(target.delete()) { "Cannot remove owner record" }
                syncDirectory(root)
                true
            } catch (_: Exception) {
                false
            }
        }

    private fun file(workspace: String): File = File(root, workspace + OWNER_SUFFIX)

    private fun syncDirectory(directory: File) {
        val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }

    private companion object {
        const val OWNER_SUFFIX = ".owner"
    }
}
