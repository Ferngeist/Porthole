package io.github.mthli.appine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Started only by an explicit interaction in the visible host activity. */
class WorkspaceJobService : Service() {
    private val jobs by lazy { WorkspaceJobs.get(this) }
    private val main = Handler(Looper.getMainLooper())
    internal var latestStartId = 0
        private set
    private var started = false
    private val idleCheck =
        object : Runnable {
            override fun run() {
                jobs.stopWhenIdle(this@WorkspaceJobService)
                if (started) main.postDelayed(this, 500)
            }
        }
    private var shownUsage: Pair<String, String>? = null
    private val statusUpdate =
        object : Runnable {
            override fun run() {
                updateNotification()
                if (started) main.postDelayed(this, STATUS_UPDATE_MS)
            }
        }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        latestStartId = startId
        if (!notificationsEnabled(this)) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val notification = notification(jobs.usage)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION, notification)
        }
        jobs.foregroundStarted(this)
        jobs.restarts.resume()
        if (!started) {
            started = true
            main.post(idleCheck)
            main.postDelayed(statusUpdate, STATUS_UPDATE_MS)
        }
        // Android restarts the service with a null intent, which brings keep-running commands back.
        return if (KeepRunningStore(this).all().isEmpty()) START_NOT_STICKY else START_STICKY
    }

    override fun onDestroy() {
        started = false
        main.removeCallbacks(idleCheck)
        main.removeCallbacks(statusUpdate)
        jobs.foregroundDestroyed(this)
        super.onDestroy()
    }

    private fun notification(usage: JobsUsage): Notification {
        val (title, text) = usage.headline() to usage.notificationText()
        shownUsage = title to text
        val builder =
            Notification
                .Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.porthole_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(jobs.openJobs())
                .setOnlyAlertOnce(true)
                .setOngoing(true)
        // Android 12 and later otherwise hide it for the first ten seconds.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    /** Reposts only on a visible change, and never brings back a notification the user swiped away. */
    private fun updateNotification() {
        val usage = jobs.usage
        if (usage.headline() to usage.notificationText() == shownUsage) return
        val manager = requireNotNull(getSystemService(NotificationManager::class.java))
        if (manager.activeNotifications.none { it.id == NOTIFICATION }) return
        manager.notify(NOTIFICATION, notification(usage))
    }

    internal companion object {
        private const val CHANNEL = "workspace-jobs"
        private const val NOTIFICATION = 7021
        private const val FOREGROUND_TIMEOUT_MS = 5_000L
        private const val STATUS_UPDATE_MS = 1_000L

        /** Starts the service from a visible Porthole screen; failures leave the guidance card in place. */
        fun requestForegroundFromVisible(context: Context) {
            try {
                context.startForegroundService(Intent(context, WorkspaceJobService::class.java))
            } catch (_: IllegalStateException) {
                // The Jobs screen keeps showing the foreground guidance until the user retries.
            }
        }

        suspend fun requestForeground(
            context: Context,
            foreground: StateFlow<WorkspaceJobService?>,
        ): Boolean {
            try {
                context.startForegroundService(Intent(context, WorkspaceJobService::class.java))
            } catch (_: IllegalStateException) {
                return false
            }
            return withTimeoutOrNull(FOREGROUND_TIMEOUT_MS) { foreground.first { it != null } } != null
        }

        /** Brings the service up for saved keep-running commands: at boot and when Porthole opens. */
        fun resumeKeepRunning(context: Context) {
            if (!notificationsEnabled(context)) return
            if (KeepRunningStore(context).all().isEmpty()) return
            try {
                context.startForegroundService(Intent(context, WorkspaceJobService::class.java))
            } catch (_: IllegalStateException) {
                // Android refused a background start: the user's next visit to Porthole retries.
            }
        }

        fun notificationsEnabled(context: Context): Boolean {
            val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Workspace jobs", NotificationManager.IMPORTANCE_LOW),
            )
            val channel = manager.getNotificationChannel(CHANNEL) ?: return false
            return manager.areNotificationsEnabled() && channel.importance != NotificationManager.IMPORTANCE_NONE
        }
    }
}
