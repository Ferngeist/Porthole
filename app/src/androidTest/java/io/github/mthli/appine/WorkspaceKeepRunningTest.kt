package io.github.mthli.appine

import android.Manifest
import android.os.Build
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

class WorkspaceKeepRunningTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val jobs = WorkspaceJobs.get(context)
    private val workspaces = LocalWorkspace(context)
    private val name = "keep-${UUID.randomUUID().toString().take(8)}"
    private var wasExempt = true

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        wasExempt = ignoresBatteryOptimizations(context)
        if (!wasExempt) shell("dumpsys deviceidle whitelist +${context.packageName}")
        assertTrue(workspaces.create(name))
    }

    @After
    fun tearDown() {
        KeepRunningStore(
            context,
        ).all().filter { it.workspaceId == name }.forEach { KeepRunningStore(context).remove(it.id) }
        jobs.list().filter { it.workspaceName == name && !it.status.state.terminal }.forEach {
            jobs.stopFromHost(
                it.jobId,
            )
        }
        await("jobs to end") { jobs.list().none { it.workspaceName == name && !it.status.state.terminal } }
        if (!wasExempt) shell("dumpsys deviceidle whitelist -${context.packageName}")
        val store = workspaces.existing(name)
        await("workspace worker to release its store") {
            runCatching { WorkspaceWorker.withStore(store, wait = false) { it == null && store.deleteRecursively() } }
                .getOrDefault(false)
        }
    }

    @Test
    fun aKeepRunningCommandThatExitsIsStartedAgain() {
        start("echo up; exit 3")
        // A run's row exists before the run has written, so wait for every run's output.
        await("each run's output") {
            val rows = jobs.list().filter { it.workspaceName == name }
            rows.size >= 2 && rows.all { "up" in it.output }
        }
    }

    @Test
    fun aKeepRunningCommandWhoseWorkerDiesIsStartedAgain() {
        start("echo up; exec sleep 1000")
        await("the first run") {
            jobs.list().any {
                it.workspaceName == name &&
                    it.status.state == WorkspaceJobs.State.RUNNING
            }
        }
        jobs.liveWorkers[name]?.close()
        await("a second run") { runs() >= 2 }
        await("the new run") {
            jobs.list().any {
                it.workspaceName == name &&
                    it.status.state == WorkspaceJobs.State.RUNNING
            }
        }
    }

    @Test
    fun stopEndsAKeepRunningCommandForGood() {
        start("echo up; exec sleep 1000")
        await("the first run") {
            jobs.list().any {
                it.workspaceName == name &&
                    it.status.state == WorkspaceJobs.State.RUNNING
            }
        }
        jobs.stopFromHost(jobs.list().first { it.workspaceName == name }.jobId)
        await("it to stop") { jobs.list().all { it.workspaceName != name || it.status.state.terminal } }
        SystemClock.sleep(3_000)
        assertEquals(1, runs())
        assertTrue(KeepRunningStore(context).all().none { it.workspaceId == name })
    }

    private fun start(command: String) {
        val code =
            jobs
                .start(
                    name,
                    workspaces.existing(name),
                    listOf("/bin/sh", "-c", command),
                    "",
                    keepRunning = true,
                ).code
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, code)
    }

    private fun runs() = jobs.list().count { it.workspaceName == name }

    private fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).close()

    private fun await(
        label: String,
        ready: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(50)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
    }
}
