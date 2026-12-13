package io.github.mthli.appine

import java.io.IOException

/**
 * Machine lifecycle and telemetry of libappine.so (implemented in hosts/android/src/lib.rs).
 *
 * `machine` is the handle [start] returns. Using it after [stop] is safe: lifecycle calls do
 * nothing and telemetry returns an empty result.
 */
internal object NativeMachine {
    init {
        NativeLibrary.ensureLoaded()
    }

    /** Starts the kernel; [tier] 0 is the interpreter, 1 is the DBT. */
    @JvmStatic
    @Throws(IOException::class)
    external fun start(
        store: String,
        tier: Int,
    ): Long

    /**
     * Boots by `/etc/inittab` (the kernel/process map; OpenRC on Alpine): blocks until the sysinit
     * and wait commands have all finished, with the output in the guest's `/var/log/boot.log`. Not
     * called on the main thread.
     */
    @JvmStatic
    external fun boot(machine: Long)

    /**
     * The host's default network changed: the guest's routing table becomes [routes], with entries
     * `<destination network in hex>/<prefix length> <gateway in hex or -> <interface>`; with null
     * it goes back to being synthesised from the interfaces' addresses.
     */
    @JvmStatic
    external fun setRoutes(
        machine: Long,
        routes: Array<String>?,
    )

    /**
     * Takes the ports the guest listened on for the first time on a non-loopback address (design
     * doc §12 item 7): each entry is `<process name>\t<port>\t<host port>`. Ports below 1024 that
     * the host refuses have been moved to other ports, and other devices must connect to the one on
     * the host. Takes the BKL; not called on the main thread.
     */
    @JvmStatic
    external fun takeListens(machine: Long): Array<String>?

    /**
     * Takes the processes the kernel layer ended:
     * `<console or -1>\t<pid>\t<process name>\t<bug|oom>\t<a>\t<b>\t<c>`; for bug, a is the report;
     * for oom, a is the cgroup (empty for the app's limit), b and c the usage and the limit
     * (bytes).
     */
    @JvmStatic
    external fun takeKills(machine: Long): Array<String>?

    /**
     * The latest hold of the kernel lock that lasted longer than the kernel's watchdog allows,
     * ended or not: `<id>\t<seconds>\t<report>\t<kernel log record once ended, else empty>`, or
     * null for none. Does not take the BKL: called on the main thread, since the worker waits for
     * a hold that has not ended.
     */
    @JvmStatic
    external fun bklStall(machine: Long): String?

    /** Takes the guest's power request (busybox's reboot, halt, poweroff): [POWER_NONE] etc. */
    @JvmStatic
    external fun takePower(machine: Long): Int

    const val POWER_NONE = 0
    const val POWER_REBOOT = 1
    const val POWER_HALT = 2
    const val POWER_OFF = 3

    /** Number of guest processes still running (not counting init). */
    @JvmStatic
    external fun processes(machine: Long): Int

    /** Guest CPU nanoseconds, including exited threads; -1 when unavailable. Takes the BKL. */
    @JvmStatic
    external fun guestCpuTime(machine: Long): Long

    /**
     * Takes the directories whose entries (create, delete, rename) the guest changed, written as
     * document IDs, so the Files app refreshes them. Recording starts only with the first call.
     * Takes the BKL; not called on the main thread.
     */
    @JvmStatic
    external fun takeChangedDirs(machine: Long): Array<String>?

    /**
     * Drops caches that can be rebuilt (translations kept in the pool and so on) and commits the
     * deferred write transaction. Takes the BKL; not called on the main thread.
     */
    @JvmStatic
    external fun trimMemory(machine: Long)

    /**
     * Shuts down: runs the shutdown commands in inittab (at most 30 seconds), sends SIGTERM to all
     * processes and waits at most 1 second, ends those left, and then releases the handle. Not
     * called on the main thread.
     */
    @JvmStatic
    external fun shutdown(machine: Long)

    /** Ends all guest processes and releases the handle. */
    @JvmStatic
    external fun stop(machine: Long)
}
