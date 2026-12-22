package io.github.mthli.appine

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File

/** Called off the main thread. Published stores use the worker's per-store owner gate. */
internal class LocalWorkspace(
    private val context: Context,
) {
    private val root = directory(context)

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

    fun open(name: String) {
        require(NAME.matches(name)) { "Use 1–32 lowercase letters, digits, or hyphens; start with a letter or digit." }
        val store = synchronized(order) { File(root, name) }
        check(store.isDirectory) { "Workspace \"$name\" is missing." }
    }

    fun create(name: String): Boolean =
        synchronized(order) {
            require(NAME.matches(name)) { "Invalid workspace name" }
            val store = File(root, name)
            if (store.exists()) return@synchronized false
            importSeed(store)
            true
        }

    fun delete(name: String): Boolean {
        if (!NAME.matches(name)) return false
        val store = File(root, name)
        synchronized(order) {
            if (store.exists()) store.deleteRecursively()
        }
        return !store.exists()
    }

    private fun importSeed(store: File) {
        check(root.isDirectory || root.mkdirs()) { "Cannot create workspace directory" }
        val staging = File(root, ".${store.name}-import")
        check(staging.deleteRecursively()) { "Cannot clear incomplete workspace import" }
        val seed = File.createTempFile("porthole-rootfs-", ".tgz", context.cacheDir)
        try {
            context.assets.open("rootfs.tgz").use { input -> seed.outputStream().use { input.copyTo(it) } }
            NativeStore.importRootfs(staging.path, seed.path)
            for ((path, text) in SEED_CONFIG) {
                NativeStore.writeFile(staging.path, path, text.toByteArray(), CONFIG_MODE, true)
            }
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

    internal fun existing(name: String): File {
        require(NAME.matches(name)) { "Invalid workspace name" }
        return File(root, name).also {
            check(it.isDirectory) { "Workspace is not open" }
        }
    }

    internal companion object {
        private val order = Any()

        /** The seed names public DNS servers; 127.0.0.53 is the runtime's stub, which uses Android's resolver. */
        private val SEED_CONFIG =
            mapOf(
                "/etc/resolv.conf" to "nameserver 127.0.0.53\n",
                "/etc/hosts" to "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n",
                "/etc/hostname" to "localhost\n",
            )
        private const val CONFIG_MODE = 0b110_100_100
        private val NAME = Regex("^[a-z0-9][a-z0-9-]{0,31}$")

        fun directory(context: Context): File = File(context.noBackupFilesDir, "workspaces")

        fun isValidName(name: String) = NAME.matches(name)
    }
}
