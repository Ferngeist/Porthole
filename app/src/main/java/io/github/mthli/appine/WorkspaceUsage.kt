package io.github.mthli.appine

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val USAGE_REFRESH_MS = 1_000L
private const val MIB = 1024L * 1024
private const val NOTIFICATION_STEP = 100 * MIB

/** What one workspace is doing now and the memory its worker holds for it. */
internal data class WorkspaceUsage(
    val workspaceId: String,
    val running: Int,
    /** Keep-running commands between runs. */
    val waiting: Int,
    /** An app's open connection keeps the worker and its memory after the last command ends. */
    val connected: Boolean,
    val memoryUsed: Long,
) {
    fun statusText(): String =
        listOfNotNull(
            "$running running".takeIf { running > 0 },
            "App connected".takeIf { running == 0 && connected },
            memoryText(memoryUsed).takeIf { memoryUsed > 0 },
            "$waiting restarting".takeIf { waiting > 0 },
        ).joinToString(" · ")
}

/** Every active workspace, and the memory they may use between them. */
internal data class JobsUsage(
    val workspaces: List<WorkspaceUsage> = emptyList(),
    val memoryPool: Long = 0,
) {
    fun running(): Int = workspaces.sumOf { it.running }

    fun memoryUsed(): Long = workspaces.sumOf { it.memoryUsed }

    fun memoryOfPool(): String = "${memoryUsed() / MIB} of ${memoryText(memoryPool)}"

    /** The part of the pool in use, or 0 while either side is unknown. */
    fun memoryShare(): Float = if (memoryPool > 0) (memoryUsed().toFloat() / memoryPool).coerceIn(0f, 1f) else 0f

    fun headline(): String {
        val running = running()
        val waiting = workspaces.sumOf { it.waiting }
        return when {
            running > 0 -> "${commands(running)} running"
            waiting > 0 -> "${commands(waiting)} waiting to restart"
            workspaces.isNotEmpty() -> "App connected"
            else -> "Nothing running"
        }
    }

    /** Memory in coarse steps, so ordinary jitter does not repost the notification. */
    fun notificationText(): String {
        if (workspaces.isEmpty()) return "Tap to view jobs"
        val memory = (memoryUsed() + NOTIFICATION_STEP / 2) / NOTIFICATION_STEP * NOTIFICATION_STEP
        return listOfNotNull(
            workspaces.joinToString { it.workspaceId },
            "about ${memoryText(memory)}".takeIf { memory > 0 },
        ).joinToString(" · ")
    }

    private fun commands(count: Int) = if (count == 1) "1 command" else "$count commands"
}

private val ENV_ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=.*", RegexOption.DOT_MATCHES_ALL)

/** The command as its author wrote it, without the `env NAME=value` and `sh -c` most callers wrap it in. */
internal fun commandText(argv: List<String>): String {
    if (argv.firstOrNull()?.substringAfterLast('/') == "env") {
        val command = argv.drop(1).dropWhile(ENV_ASSIGNMENT::matches)
        if (command.isNotEmpty() && !command[0].startsWith("-")) return commandText(command)
    }
    val shell = argv.size == 3 && argv[0].endsWith("sh") && argv[1] in setOf("-c", "-lc")
    return if (shell) argv[2].trim() else argv.joinToString(" ")
}

/** Follows [WorkspaceJobs.usage] while the screen is visible. */
@Composable
internal fun rememberJobsUsage(): State<JobsUsage> {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(JobsUsage(), context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = withContext(Dispatchers.IO) { WorkspaceJobs.get(context).usage }
                delay(USAGE_REFRESH_MS)
            }
        }
    }
}
