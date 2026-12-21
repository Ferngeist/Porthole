package io.github.mthli.appine

import android.os.Bundle
import androidx.activity.ComponentActivity
import kotlinx.coroutines.runBlocking

/** Launched by an app's activation PendingIntent while Porthole is visible, to start the job service. */
class WorkspaceActivationActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        Thread({
            val active = runBlocking { WorkspaceJobs.get(applicationContext).appCommands.activateForeground() }
            runOnUiThread {
                setResult(if (active) RESULT_OK else RESULT_CANCELED)
                finish()
            }
        }, "porthole-activation").start()
    }
}
