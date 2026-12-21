package io.github.mthli.appine

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.util.UUID

class WorkspaceJobStartTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val jobs = WorkspaceJobs.get(context)

    @Test
    fun runStartsACommandWithTheJobServiceInactive() {
        grantNotifications()
        assertTrue("Workspace jobs notifications must be enabled", WorkspaceJobService.notificationsEnabled(context))
        stopJobServiceAndAwaitIdle()
        val workspace = createWorkspace()
        try {
            runFromWorkspaceUi(workspace, "echo cold-start-ok")
            assertSingleExitedJob(workspace, "cold-start-ok")
        } finally {
            removeWorkspace(workspace)
        }
    }

    @Test
    fun runStartsACommandWhileTheServiceIsWarmAndIdle() {
        grantNotifications()
        assertTrue("Workspace jobs notifications must be enabled", WorkspaceJobService.notificationsEnabled(context))
        stopJobServiceAndAwaitIdle()
        val warm = createWorkspace()
        val workspace = createWorkspace()
        try {
            val start =
                kotlinx.coroutines.runBlocking {
                    jobs.startFromHost(
                        warm,
                        LocalWorkspace(context).existing(warm),
                        listOf("/bin/sh", "-c", "echo warm-up"),
                        "",
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.ACCEPTED, start.code)
            await("warm-up job") {
                jobs.list().any { it.jobId == start.jobId && it.status.state.terminal }
            }
            assertTrue("service should stay idle-active after a job", jobs.isActive)
            runFromWorkspaceUi(workspace, "echo warm-idle-ok")
            assertSingleExitedJob(workspace, "warm-idle-ok")
        } finally {
            removeWorkspace(warm)
            removeWorkspace(workspace)
            stopJobServiceAndAwaitIdle()
        }
    }

    @Test
    fun notificationGuidanceRetriesTheSameSubmissionOnlyOnce() {
        // Revoking POST_NOTIFICATIONS kills the instrumentation process. Run this test with the
        // permission revoked before instrumentation starts:
        // `adb shell pm revoke <app> android.permission.POST_NOTIFICATIONS`, then `am instrument`.
        assumeFalse(
            "requires POST_NOTIFICATIONS revoked before instrumentation starts",
            WorkspaceJobService.notificationsEnabled(context),
        )
        val workspace = createWorkspace()
        val viewModel =
            PortholeViewModel(
                context.applicationContext as Application,
                SavedStateHandle(),
            )
        try {
            viewModel.openWorkspace(workspace)
            await("workspace opened") { viewModel.state.value.workspace != null }
            viewModel.onCommandChange("echo once-after-grant")
            viewModel.runCommand()
            await("notification guidance") {
                val current = viewModel.state.value.workspace
                current != null && current.blockedRun == WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED
            }
            assertTrue(jobs.list().none { it.workspaceName == workspace })
            grantNotifications()
            viewModel.retryBlockedRun()
            viewModel.retryBlockedRun()
            await("single retried submission") {
                val rows = jobs.list().filter { it.workspaceName == workspace }
                val only = rows.singleOrNull()
                only != null && only.status.state.terminal
            }
            val row = jobs.list().single { it.workspaceName == workspace }
            assertEquals(WorkspaceJobs.State.EXITED, row.status.state)
            assertEquals("once-after-grant", row.output.trim())
            assertNull(row.owner)
            assertEquals(1, jobs.list().count { it.workspaceName == workspace })
        } finally {
            grantNotifications()
            removeWorkspace(workspace)
        }
    }

    private fun grantNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        assertTrue(WorkspaceJobService.notificationsEnabled(context))
    }

    private fun createWorkspace(): String {
        val workspace = "cold-job-${UUID.randomUUID().toString().take(8)}"
        assertTrue(LocalWorkspace(context).create(workspace))
        return workspace
    }

    private fun runFromWorkspaceUi(
        workspace: String,
        command: String,
    ) {
        ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
            lateinit var viewModel: PortholeViewModel
            scenario.onActivity {
                viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
                viewModel.openWorkspace(workspace)
            }
            await("workspace details") { viewModel.state.value.workspace != null }
            scenario.onActivity { viewModel.onCommandChange(command) }
            await("workspace screen") {
                val current = viewModel.state.value.workspace
                current != null && current.command == command
            }
            val device = UiDevice.getInstance(instrumentation)
            checkNotNull(device.wait(Until.findObject(By.text("Run")), UI_TIMEOUT)).click()
            await("command to finish") {
                jobs.list().any { it.workspaceName == workspace && it.status.state.terminal }
            }
        }
    }

    private fun assertSingleExitedJob(
        workspace: String,
        output: String,
    ) {
        val row = jobs.list().single { it.workspaceName == workspace }
        assertEquals(WorkspaceJobs.State.EXITED, row.status.state)
        assertEquals(output, row.output.trim())
        assertNull(row.owner)
    }

    private fun stopJobServiceAndAwaitIdle() {
        if (!jobs.isActive) return
        context.stopService(Intent(context, WorkspaceJobService::class.java))
        await("job service to stop") { !jobs.isActive }
    }

    private fun removeWorkspace(workspace: String) {
        val store = LocalWorkspace(context).existing(workspace)
        await("workspace worker to release its store") {
            runCatching {
                Machines.withStore(store, wait = false) { it == null && store.deleteRecursively() }
            }.getOrDefault(false)
        }
    }

    private fun await(
        label: String,
        ready: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + JOB_TIMEOUT
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(50)
        }
    }

    private companion object {
        const val UI_TIMEOUT = 10_000L
        const val JOB_TIMEOUT = 60_000L
    }
}
