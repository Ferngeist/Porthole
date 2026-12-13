package io.github.mthli.appine

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File

private const val PRIVATE_FILE_MODE = 384

/** Called off the main thread. Published stores use the worker's per-store owner gate. */
internal class LocalWorkspace(
    private val context: Context,
) {
    private val root = File(context.noBackupFilesDir, "workspaces")

    fun names(): List<String> =
        synchronized(order) {
            root
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory && NAME.matches(it.name) }
                .map { it.name }
                .sorted()
        }

    fun contains(name: String): Boolean = NAME.matches(name) && File(root, name).isDirectory

    fun open(name: String): String {
        require(NAME.matches(name)) { "Use 1–32 lowercase letters, digits, or hyphens; start with a letter or digit." }
        val store =
            synchronized(order) {
                File(root, name).also { if (!it.exists()) importSeed(it) }
            }
        check(store.isDirectory) { "Workspace store is not a directory" }
        return WorkspaceWorker.withStore(store) {
            check(it == null) { "Workspace has an active Alpine worker" }
            NativeStore.readFile(store.path, NOTE)?.toString(Charsets.UTF_8).orEmpty()
        }
    }

    fun create(name: String): Boolean =
        synchronized(order) {
            require(NAME.matches(name)) { "Invalid workspace name" }
            val store = File(root, name)
            if (store.exists()) return@synchronized false
            importSeed(store)
            true
        }

    private fun importSeed(store: File) {
        check(root.isDirectory || root.mkdirs()) { "Cannot create workspace directory" }
        val staging = File(root, ".${store.name}-import")
        check(staging.deleteRecursively()) { "Cannot clear incomplete workspace import" }
        val seed = File.createTempFile("porthole-rootfs-", ".tgz", context.cacheDir)
        try {
            context.assets.open("rootfs.tgz").use { input -> seed.outputStream().use { input.copyTo(it) } }
            NativeStore.importRootfs(staging.path, seed.path)
            NativeStore.syncRootfs(staging.path)
            Os.rename(staging.path, store.path)
            val directory = Os.open(root.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(directory)
            } finally {
                Os.close(directory)
            }
        } finally {
            seed.delete()
            staging.deleteRecursively()
        }
    }

    fun save(
        name: String,
        note: String,
    ) {
        val data = note.toByteArray(Charsets.UTF_8)
        require(data.size <= MAX_NOTE_BYTES) { "Notes are limited to $MAX_NOTE_BYTES UTF-8 bytes." }
        val store = existing(name)
        WorkspaceWorker.withStore(store) {
            check(it == null) { "Workspace has an active Alpine worker" }
            NativeStore.writeFile(store.path, STAGED_NOTE, data, PRIVATE_FILE_MODE, true)
            WorkspaceWorker.bind(context, store).use { worker -> worker.commitNote() }
        }
    }

    fun checkAlpine(name: String): String = WorkspaceWorker.bind(context, existing(name)).use { it.diagnose().output }

    internal fun existing(name: String): File {
        require(NAME.matches(name)) { "Invalid workspace name" }
        return File(root, name).also {
            check(it.isDirectory) { "Workspace is not open" }
        }
    }

    internal companion object {
        private val order = Any()
        private val NAME = Regex("^[a-z0-9][a-z0-9-]{0,31}$")
        const val MAX_NOTE_BYTES = 4096
        const val NOTE = "/root/workspace-note.txt"
        const val STAGED_NOTE = "/root/.workspace-note.new"

        fun isValidName(name: String) = NAME.matches(name)
    }
}
