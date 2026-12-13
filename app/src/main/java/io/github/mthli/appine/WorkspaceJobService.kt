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
        val notification =
            Notification
                .Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle("Porthole workspace jobs")
                .setContentText("Open to view or stop workspace jobs")
                .setContentIntent(jobs.activation())
                .setOngoing(true)
                .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION, notification)
        }
        jobs.foregroundStarted(this)
        if (!started) {
            started = true
            main.post(idleCheck)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        started = false
        main.removeCallbacks(idleCheck)
        jobs.foregroundDestroyed(this)
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "workspace-jobs"
        private const val NOTIFICATION = 7021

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
