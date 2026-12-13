package io.github.mthli.appine

import java.io.IOException

// ---- The host browsing the store (DocumentsProvider, the android/documents map) ----
// Paths are document IDs: the guest's absolute paths, with `%`, control characters and bytes
// that are not UTF-8 written as `%XX`. Each call opens the store separately, which also works
// while the kernel runs; the caller holds the read lock of [Rootfs.access]. Metadata is
// `<d|f>\t<bytes>\t<modification time (ms)>\t<permission bits>`. Only directories and regular
// files (following symbolic links); anything else, or anything missing, throws
// FileNotFoundException.
internal object NativeBrowse {
    init {
        NativeLibrary.ensureLoaded()
    }

    /** Metadata of the directory or regular file a path points at. */
    @JvmStatic
    @Throws(IOException::class)
    external fun browseStat(
        store: String,
        path: String,
    ): String

    /** Lists a directory: entries are `<name>\t<metadata>`, with names written like paths. */
    @JvmStatic
    @Throws(IOException::class)
    external fun browseList(
        store: String,
        dir: String,
    ): Array<String>

    /** Opens a regular file for reading and returns the fd (for ParcelFileDescriptor.adoptFd). */
    @JvmStatic
    @Throws(IOException::class)
    external fun browseOpen(
        store: String,
        path: String,
    ): Int

    /**
     * Whether the regular files at these paths look like text (no NUL in the first 4 KB, valid
     * UTF-8): used when the extension does not tell the type ([Documents]). At most 1000 are looked
     * at per call; the rest are false.
     */
    @JvmStatic
    @Throws(IOException::class)
    external fun browseSniff(
        store: String,
        paths: Array<String>,
    ): BooleanArray

    /**
     * Finds entries under directory [dir] whose name contains [query] (case-insensitive), shallow
     * ones first, at most [limit]: `<path>\t<metadata>`.
     */
    @JvmStatic
    @Throws(IOException::class)
    external fun browseSearch(
        store: String,
        dir: String,
        query: String,
        limit: Int,
    ): Array<String>

    // Changes are all confined to [top] (the login account's home directory), judged by real path:
    // leading out through a symbolic link is not allowed.
    // New names come from the user and are used as they are; returned names are written as paths
    // are.

    /**
     * Creates a file or directory in directory [dir], owned by [uid] and [gid]; when the name is
     * taken another one is used (`a (1).txt`), and the actual name is returned.
     */
    @JvmStatic
    @Throws(IOException::class)
    external fun browseCreate(
        store: String,
        top: String,
        dir: String,
        name: String,
        directory: Boolean,
        uid: Int,
        gid: Int,
    ): String

    /** Removes a file, a symbolic link (only the link) or a whole directory tree. */
    @JvmStatic
    @Throws(IOException::class)
    external fun browseRemove(
        store: String,
        top: String,
        path: String,
    )

    /** Renames within the same directory, without replacing; returns the new name. */
    @JvmStatic
    @Throws(IOException::class)
    external fun browseRename(
        store: String,
        top: String,
        path: String,
        name: String,
    ): String

    /** Moves to directory [to], keeping the name, without replacing. */
    @JvmStatic
    @Throws(IOException::class)
    external fun browseMove(
        store: String,
        top: String,
        path: String,
        to: String,
    )

    /**
     * Opens a regular file for reading and writing, truncating first with [truncate], with O_APPEND
     * with [append]; returns the fd.
     */
    @JvmStatic
    @Throws(IOException::class)
    external fun browseOpenWrite(
        store: String,
        top: String,
        path: String,
        truncate: Boolean,
        append: Boolean,
    ): Int

    /**
     * A file handed out by [browseOpenWrite] was closed: tells the running kernel it was written
     * (inotify in the guest).
     */
    @JvmStatic
    external fun browseWritten(
        store: String,
        top: String,
        path: String,
    )
}
