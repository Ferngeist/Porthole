package io.github.mthli.appine

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock

/**
 * Half the RAM at most, shared by all workers (the kernel's per-worker default does not compose), cut
 * to what other apps leave free so the guest OOM killer acts before Android's does. [held] is what
 * the workers use now; callers serialise [size].
 */
class MemoryPool(
    context: Context,
    private val held: () -> Long,
) {
    private val manager = context.getSystemService(ActivityManager::class.java)
    private val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
    val ceiling = info.totalMem / 2
    private var checkedAt = 0L
    private var size = ceiling

    /** Re-read at most once a second, since each read is a Binder call. */
    fun size(): Long {
        val now = SystemClock.elapsedRealtime()
        if (now - checkedAt >= REFRESH_MS) {
            checkedAt = now
            manager.getMemoryInfo(info)
            size = fit(ceiling, held(), info.availMem - maxOf(info.threshold, KILL_LINE), size)
        }
        return size
    }

    companion object {
        private const val REFRESH_MS = 1_000L
        private const val MIB = 1024L * 1024
        private const val MIN_HEADROOM = 512 * MIB

        /**
         * Android kills workers well before free memory reaches [ActivityManager.MemoryInfo.threshold]:
         * at about 1.2 GiB "available" on a 4 GB device, most of it cache it cannot reclaim.
         */
        private const val KILL_LINE = 1280 * MIB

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
