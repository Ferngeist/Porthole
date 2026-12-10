package io.github.mthli.appine

import java.io.IOException

/**
 * Store operations of libappine.so: importing a rootfs and reading or writing files in the inode
 * store, including while the kernel runs.
 */
internal object NativeStore {
    init {
        NativeLibrary.ensureLoaded()
    }

    /** Creates an inode store in the empty directory [store] and imports a rootfs tar.gz. */
    @JvmStatic
    @Throws(IOException::class)
    external fun importRootfs(
        store: String,
        tarball: String,
    )

    /**
     * Writes store [store] to disk (with its whole filesystem): after an import and writing the
     * configuration, before renaming it into place.
     */
    @JvmStatic
    @Throws(IOException::class)
    external fun syncRootfs(store: String)

    /** Writes a file in the store; with [overwrite] false, an existing file is left alone. */
    @JvmStatic
    @Throws(IOException::class)
    external fun writeFile(
        store: String,
        path: String,
        data: ByteArray,
        mode: Int,
        overwrite: Boolean,
    )

    /** Reads a regular file in the store (null when missing); also works while the kernel runs. */
    @JvmStatic
    @Throws(IOException::class)
    external fun readFile(
        store: String,
        path: String,
    ): ByteArray?
}
