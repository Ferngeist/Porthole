package io.github.mthli.appine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts the job service after a reboot when keep-running commands are saved. */
class KeepRunningBootReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) WorkspaceJobService.resumeKeepRunning(context)
    }
}
