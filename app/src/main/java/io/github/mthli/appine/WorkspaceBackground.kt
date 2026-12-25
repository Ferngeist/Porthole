package io.github.mthli.appine

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.net.toUri

// ApplicationExitInfo reasons added after minSdk 30; the values are fixed by the platform.
private const val REASON_USER_STOPPED = 11
private const val REASON_FREEZER = 14
private const val REASON_PACKAGE_UPDATED = 16
private const val EXIT_RECORDS = 16
private const val SIGKILL = 9
private const val SHELL_SIGNAL = 128
private const val MIB = 1024 * 1024

internal fun memoryText(bytes: Long): String = "${bytes / MIB} MB"

/**
 * The workspace's OOM killer ends a program with SIGKILL: the worker reports that as -9, or as 137
 * when a shell around it exits with its child's status.
 */
internal fun killedReason(
    exit: Int,
    memoryPool: Long,
): String? =
    if (exit == -SIGKILL || exit == SHELL_SIGNAL + SIGKILL) {
        "Killed. If it ran out of memory, workspaces share ${memoryText(memoryPool)}."
    } else {
        null
    }

/** Why Android ended a Porthole process, in words a user can act on. */
internal fun exitReasonText(reason: Int): String =
    when (reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Android ran out of memory."
        ApplicationExitInfo.REASON_SIGNALED,
        ApplicationExitInfo.REASON_OTHER,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        REASON_FREEZER,
        -> "The phone stopped Porthole in the background."
        ApplicationExitInfo.REASON_USER_REQUESTED, REASON_USER_STOPPED -> "Stopped from Android settings."
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_ANR,
        -> "Porthole crashed."
        REASON_PACKAGE_UPDATED -> "Porthole was updated."
        else -> "Stopped by Android (reason $reason)."
    }

/**
 * The newest exit record for a process of [realUid] that ended at or after [since], skipping
 * [livePid]; null when Android has not published one (it can lag the death).
 */
internal fun exitReason(
    context: Context,
    realUid: Int,
    since: Long,
    livePid: Int = 0,
): Int? =
    requireNotNull(context.getSystemService(ActivityManager::class.java))
        .getHistoricalProcessExitReasons(context.packageName, 0, EXIT_RECORDS)
        .firstOrNull { it.realUid == realUid && it.timestamp >= since && it.pid != livePid }
        ?.reason

/** OEM battery managers have no API; these are the settings each one names. */
internal fun backgroundGuidance(manufacturer: String): String =
    when (manufacturer.lowercase()) {
        "samsung" -> "In Settings › Battery › Background usage limits, add Porthole to Never sleeping apps."
        "xiaomi", "redmi", "poco" ->
            "In Porthole's app settings, turn on Autostart and set Battery saver to No restrictions."
        "oneplus", "oppo", "realme" ->
            "In Porthole's app settings, open Battery and turn on Allow background activity."
        "huawei", "honor" ->
            "In Settings › Battery › App launch, set Porthole to Manage manually and allow all three options."
        else -> "If your phone has its own battery manager, let Porthole run in the background there."
    }

internal fun ignoresBatteryOptimizations(context: Context): Boolean =
    requireNotNull(context.getSystemService(PowerManager::class.java))
        .isIgnoringBatteryOptimizations(context.packageName)

/** Sideload-only: Play restricts this permission to apps whose core function needs it. */
@SuppressLint("BatteryLife") // Long guest jobs in the background are the app's core function.
internal fun batteryExemptionRequest(context: Context): Intent =
    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())

internal fun applicationSettings(context: Context): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())

internal fun appSettings(context: Context): Intent =
    applicationSettings(context)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

/**
 * Keeps the CPU awake while jobs run. Held by the main process, which runs the foreground service,
 * so Doze leaves it enabled; the timeout bounds a wedged process.
 */
internal class JobWakeLock(
    context: Context,
) {
    private val lock =
        requireNotNull(context.getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "porthole:jobs")
            .apply { setReferenceCounted(false) }
    private var refreshed = 0L

    /** Refreshes the timed lock at most once a minute; cheap enough to call on every job tick. */
    fun keep() {
        val now = SystemClock.elapsedRealtime()
        if (!lock.isHeld || now - refreshed >= REFRESH_MS) {
            lock.acquire(TIMEOUT_MS)
            refreshed = now
        }
    }

    fun release() {
        if (lock.isHeld) lock.release()
    }

    private companion object {
        const val TIMEOUT_MS = 10 * 60_000L
        const val REFRESH_MS = 60_000L
    }
}
