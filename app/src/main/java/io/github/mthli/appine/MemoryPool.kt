package io.github.mthli.appine

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock

/**
 * A third of the RAM at most, shared by all workers (the kernel's per-worker default does not compose), cut
 * to what other apps leave free so the guest OOM killer acts before Android's does. [held] is what
 * the workers use now; callers serialise [size].
 */
class MemoryPool(
    context: Context,
    private val held: () -> Long,
) {
    private val manager = context.getSystemService(ActivityManager::class.java)
    private val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
    val ceiling = info.totalMem / CEILING_SHARE
    private val killLine = maxOf(info.threshold, killLine(info.totalMem))
    private var checkedAt = 0L
    private var size = ceiling

    /** Re-read at most once a second, since each read is a Binder call. */
    fun size(): Long {
        val now = SystemClock.elapsedRealtime()
        if (now - checkedAt >= REFRESH_MS) {
            checkedAt = now
            manager.getMemoryInfo(info)
            size = fit(ceiling, held(), info.availMem - killLine, size)
        }
        return size
    }

    companion object {
        private const val REFRESH_MS = 1_000L
        private const val MIB = 1024L * 1024
        private const val MIN_HEADROOM = 512 * MIB

        /**
         * Android closes other apps as workers grow, so free memory alone never stops a slow hog. An 8 GB phone
         * then ran out of swap and killed the worker at 3.2 GB, but held 2.3 GB.
         */
        private const val CEILING_SHARE = 3

        /** 8 GB phones report a little over 7 GiB, 6 GB phones under 6. */
        private const val LARGE_RAM = 6_656 * MIB

        /**
         * A 4 GB device kills workers at about 1.2 GiB "available", well before
         * [ActivityManager.MemoryInfo.threshold], as most of it is cache it cannot reclaim.
         */
        private const val KILL_LINE = 1_280 * MIB

        /** Enough on an 8 GB phone, which kills workers over used-up swap instead: see [CEILING_SHARE]. */
        private const val LARGE_KILL_LINE = 768 * MIB

        /** The "available" memory to leave for Android. */
        internal fun killLine(totalMem: Long): Long = if (totalMem >= LARGE_RAM) LARGE_KILL_LINE else KILL_LINE

        /**
         * Workers may grow into the [free] memory above the kill line. Below [MIN_HEADROOM] they keep that
         * much room, but [previous] caps it: following a hog's own growth would never cut it off.
         */
        internal fun fit(
            ceiling: Long,
            held: Long,
            free: Long,
            previous: Long,
        ): Long {
            val size = if (free >= MIN_HEADROOM) held + free else minOf(previous, held + MIN_HEADROOM)
            return maxOf(size, MIN_HEADROOM).coerceAtMost(ceiling)
        }
    }
}
