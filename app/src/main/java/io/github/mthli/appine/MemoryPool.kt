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
            size = fit(ceiling, held(), info.availMem - info.threshold)
        }
        return size
    }

    companion object {
        private const val REFRESH_MS = 1_000L
        private const val MIN_HEADROOM = 256L * 1024 * 1024

        /** Room to grow is what is free beyond Android's low-memory line, but never less than [MIN_HEADROOM]. */
        internal fun fit(
            ceiling: Long,
            held: Long,
            free: Long,
        ): Long = (held + headroom(free)).coerceAtMost(ceiling)

        private fun headroom(free: Long) = maxOf(free, MIN_HEADROOM)
    }
}
