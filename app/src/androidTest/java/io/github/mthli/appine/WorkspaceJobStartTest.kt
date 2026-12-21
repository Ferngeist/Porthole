package io.github.mthli.appine

import android.Manifest
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class WorkspaceJobStartTest {
    @Test
    fun runStartsACommandWithTheJobServiceInactive() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        val jobs = WorkspaceJobs.get(context)
        assertTrue("Workspace jobs notifications must be enabled", WorkspaceJobService.notificationsEnabled(context))
        assertFalse(jobs.isActive)
        val workspace = "cold-job-${UUID.randomUUID().toString().take(8)}"
        val workspaces = LocalWorkspace(context)
        assertTrue(workspaces.create(workspace))
        val store = workspaces.existing(workspace)

        try {
            ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
                lateinit var viewModel: PortholeViewModel
                scenario.onActivity {
                    viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
                    viewModel.openWorkspace(workspace)
                }
                await("workspace editor") { viewModel.state.value.workspace != null }
                scenario.onActivity { viewModel.onCommandChange("echo cold-start-ok") }
                val device = UiDevice.getInstance(instrumentation)
                checkNotNull(device.wait(Until.findObject(By.text("Run")), UI_TIMEOUT)).click()
                await("command to finish") {
                    jobs.list().any { it.workspaceName == workspace && it.status.state.terminal }
                }
                val job = jobs.list().single { it.workspaceName == workspace }
                assertEquals(WorkspaceJobs.State.EXITED, job.status.state)
                assertEquals("cold-start-ok", job.output.trim())
            }
        } finally {
            await("workspace worker to release its store") {
                runCatching {
                    Machines.withStore(store, wait = false) { it == null && store.deleteRecursively() }
                }.getOrDefault(false)
            }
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
