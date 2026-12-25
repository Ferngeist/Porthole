package io.github.mthli.appine

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val RESULT_REFRESH_MS = 500L

/** The command just run from this screen, live and with its output open, right where it was started. */
@Composable
internal fun WorkspaceRunResult(jobId: String) {
    key(jobId) {
        val current by rememberRun(jobId)
        current?.let { run -> RunCard(run) }
    }
}

@Composable
private fun RunCard(run: RunSnapshot) {
    val context = LocalContext.current
    val jobs = remember(context) { WorkspaceJobs.get(context) }
    val view = remember { BringIntoViewRequester() }
    val row = run.row
    // Once when the card appears and once when output does, so later output never moves a reader's place.
    LaunchedEffect(row.output.isEmpty()) {
        withFrameNanos { }
        view.bringIntoView()
    }
    JobCard(
        row,
        jobTiming(row, run.now),
        onStop = { jobs.stopFromHost(row.jobId) },
        onCopy = { copyOutput(context, jobs.retainedOutput(row.jobId)) },
        modifier = Modifier.bringIntoViewRequester(view),
        standalone = true,
    )
}

/** The time is part of the snapshot so a silent command's running time still moves on. */
private data class RunSnapshot(
    val row: WorkspaceJobs.Row,
    val now: Long,
)

/** Follows one job while the screen is visible. */
@Composable
private fun rememberRun(jobId: String): State<RunSnapshot?> {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState<RunSnapshot?>(null, context, lifecycle, jobId) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val row =
                    withContext(Dispatchers.IO) {
                        WorkspaceJobs.get(context).list().find { it.jobId == jobId }
                    }
                value = row?.let { RunSnapshot(it, System.currentTimeMillis()) }
                delay(RESULT_REFRESH_MS)
            }
        }
    }
}
