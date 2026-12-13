package io.github.mthli.appine

import java.io.IOException

/**
 * Console and process control on a machine handle from [NativeMachine.start].
 *
 * After that machine is stopped, reads and writes return -1 and [waitFor] returns -9 (the
 * processes were all ended by SIGKILL), and opening a console or starting a process throws.
 * Blocking calls ([read], [write], [waitFor]) may only be made on background threads.
 */
internal object NativeConsole {
    init {
        NativeLibrary.ensureLoaded()
    }

    /** Creates a console (an in-process PTY) and returns its number. */
    @JvmStatic
    @Throws(IOException::class)
    external fun openConsole(
        machine: Long,
        rows: Int,
        cols: Int,
    ): Int

    /**
     * Starts a session leader with the console as its controlling terminal and returns the pid. A
     * negative [console] means no console (the stdio is the app's).
     */
    @JvmStatic
    @Throws(IOException::class)
    external fun spawn(
        machine: Long,
        console: Int,
        program: String,
        argv: Array<String>,
        envp: Array<String>,
    ): Int

    /**
     * Reads console output: returns the number of bytes, 0 when the session ended, -1 when the
     * console is closed.
     */
    @JvmStatic
    external fun read(
        machine: Long,
        console: Int,
        buffer: ByteArray,
    ): Int

    /** Input to a console: returns the number of bytes written, -1 when the session has ended. */
    @JvmStatic
    external fun write(
        machine: Long,
        console: Int,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    @JvmStatic
    external fun resize(
        machine: Long,
        console: Int,
        rows: Int,
        cols: Int,
    )

    /** Closes a console: the session leader receives SIGHUP. */
    @JvmStatic
    external fun closeConsole(
        machine: Long,
        console: Int,
    )

    /**
     * Waits for a process to end: returns the exit code, or the negated signal number when a signal
     * terminated it.
     */
    @JvmStatic
    external fun waitFor(
        machine: Long,
        pid: Int,
    ): Int

    /**
     * The current directory of the console's foreground process group (where restored tabs and new
     * tabs start); null once the shell has exited.
     */
    @JvmStatic
    external fun consoleCwd(
        machine: Long,
        console: Int,
    ): String?
}
