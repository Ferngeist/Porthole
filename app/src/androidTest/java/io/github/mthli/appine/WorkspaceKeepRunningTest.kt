package io.github.mthli.appine

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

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
            runCatching { Machines.withStore(store, wait = false) { it == null && store.deleteRecursively() } }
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
    fun aSpawnReplyTimeoutIsRevokedByKillingItsGeneration() {
        assertTrue(runBlocking { jobs.appCommands.activateForeground() })
        val warmup =
            runBlocking {
                jobs.startFromHost(
                    name,
                    workspaces.existing(name),
                    listOf("/bin/sh", "-c", "echo warm; exec sleep 1000"),
                    "",
                )
            }
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, warmup.code)
        await("the worker to be ready") {
            jobs.list().any { it.jobId == warmup.jobId && it.status.state == WorkspaceJobs.State.RUNNING }
        }
        // The stream keeps the initialized generation alive after the warm-up job stops.
        val reserved = jobs.ports.reserve(name, 17_891)
        try {
            jobs.stopFromHost(checkNotNull(warmup.jobId))
            await("the warm-up job to stop") {
                jobs
                    .list()
                    .single { it.jobId == warmup.jobId }
                    .status
                    .state
                    .terminal
            }
            val entered = CountDownLatch(1)
            val released = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                entered.countDown()
                Thread.sleep(WORKER_START_TIMEOUT_MS + 5_000L)
                released.countDown()
            }
            assertTrue(entered.await(5, SECONDS))
            val stuck =
                runBlocking {
                    jobs.startFromHost(
                        name,
                        workspaces.existing(name),
                        listOf("/bin/sh", "-c", "echo stuck; exec sleep 1000"),
                        "",
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.ACCEPTED, stuck.code)
            val deadline = SystemClock.elapsedRealtime() + WORKER_START_TIMEOUT_MS + 15_000L
            while (jobs.list().none { it.jobId == stuck.jobId && it.status.state == WorkspaceJobs.State.UNREACHABLE }) {
                check(SystemClock.elapsedRealtime() < deadline) { "The spawn reply did not miss its deadline" }
                SystemClock.sleep(50)
            }
            jobs.appCommands.stopWorkspace(name)
            assertTrue(jobs.appCommands.awaitRevocation(name, 15_000L))
            assertEquals(
                WorkspaceJobs.State.INTERRUPTED,
                jobs
                    .list()
                    .single { it.jobId == stuck.jobId }
                    .status
                    .state,
            )
            assertTrue(released.await(15, SECONDS))
        } finally {
            reserved.close()
        }
    }

    @Test
    fun aMissingJobReplySettlesOnlyThatJob() {
        assertTrue(runBlocking { jobs.appCommands.activateForeground() })
        val warm =
            runBlocking {
                jobs.startFromHost(
                    name,
                    workspaces.existing(name),
                    listOf("/bin/sh", "-c", "echo warm; exec sleep 1000"),
                    "",
                )
            }
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, warm.code)
        await("the warm job") {
            jobs.list().any { it.jobId == warm.jobId && it.status.state == WorkspaceJobs.State.RUNNING }
        }
        val worker = checkNotNull(jobs.liveWorkers[name])
        val id = "missing-${UUID.randomUUID().toString().take(8)}"
        @Suppress("UNCHECKED_CAST")
        (privateField(worker.commands, "spawned") as MutableSet<String>).add(id)
        @Suppress("UNCHECKED_CAST")
        val generation = checkNotNull((privateField(jobs, "generations") as Map<*, *>)[name])
        val launch = Class.forName("io.github.mthli.appine.WorkspaceJobs\$Launch")
        val uncertain = checkNotNull(launch.enumConstants).first { it.toString() == "UNCERTAIN" }
        val jobClass = Class.forName("io.github.mthli.appine.WorkspaceJobs\$Job")
        val argv = arrayOf("/bin/sh", "-c", "echo should-not-run")
        val constructor =
            jobClass.getDeclaredConstructor(
                String::class.java,
                String::class.java,
                String::class.java,
                List::class.java,
                String::class.java,
                java.lang.Long.TYPE,
                String::class.java,
                AppOwner::class.java,
            )
        constructor.isAccessible = true
        val fake = constructor.newInstance(id, name, name, argv.toList(), "", System.currentTimeMillis(), null, null)
        setPrivateField(fake, "argv", argv)
        setPrivateField(fake, "launch", uncertain)
        setPrivateField(fake, "generation", generation)
        @Suppress("UNCHECKED_CAST")
        val all = privateField(jobs, "jobs") as MutableMap<Any, Any>
        synchronized(jobs) { all[id] = fake }
        try {
            await("the missing job to settle") {
                jobs.list().any { it.jobId == id && it.status.state == WorkspaceJobs.State.FAILED }
            }
            val warmRow = jobs.list().single { it.jobId == warm.jobId }
            assertEquals(WorkspaceJobs.State.RUNNING, warmRow.status.state)
        } finally {
            synchronized(jobs) { all.remove(id) }
            val history = context.getSharedPreferences("workspace-job-history-v3", Context.MODE_PRIVATE)
            val edit = history.edit()
            edit.remove(id)
            edit.commit()
        }
    }

    private fun privateField(
        target: Any,
        name: String,
    ): Any? {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            try {
                val field = type.getDeclaredField(name)
                field.isAccessible = true
                return field.get(target)
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        error("No field $name on ${target.javaClass.name}")
    }

    private fun setPrivateField(
        target: Any,
        name: String,
        value: Any?,
    ) {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            try {
                val field = type.getDeclaredField(name)
                field.isAccessible = true
                field.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        error("No field $name on ${target.javaClass.name}")
    }

    @Test
    fun aRestartDoesNotSaveOrStartAStoppedKeepRunningCommand() {
        val command =
            KeepRunningCommand(
                "keep-${UUID.randomUUID().toString().take(8)}",
                name,
                listOf("/bin/sh", "-c", "echo resurrected"),
                "",
            )
        assertTrue(KeepRunningStore(context).save(command))
        KeepRunningStore(context).remove(command.id)
        assertTrue(runBlocking { jobs.appCommands.activateForeground() })
        assertEquals(
            WorkspaceJobs.StartCode.STALE,
            jobs.start(name, workspaces.existing(name), command.argv, command.cwd, command, restart = true).code,
        )
        assertNull(KeepRunningStore(context).get(command.id))
        assertTrue(jobs.list().none { it.workspaceName == name })
    }

    @Test
    fun anAdmissionWithAStaleClaimCannotBypassThePendingRetry() {
        val command =
            KeepRunningCommand(
                "keep-${UUID.randomUUID().toString().take(8)}",
                name,
                listOf("/bin/sh", "-c", "echo early"),
                "",
            )
        assertTrue(KeepRunningStore(context).save(command))
        jobs.restarts.schedule(command.id, 0, claim = "previous-run")
        // A resume that passed its outer check before the retry was armed still reaches admission
        // with a null claim; the pending claim must refuse it.
        assertEquals(
            WorkspaceJobs.StartCode.STALE,
            jobs.start(name, workspaces.existing(name), command.argv, command.cwd, command, restart = true).code,
        )
        val rows = jobs.list().filter { it.workspaceName == name }
        assertTrue(rows.any { it.jobId == command.id && it.pending && it.keepRunning })
        assertTrue(rows.none { !it.pending })
        assertEquals(command.id, KeepRunningStore(context).get(command.id)?.id)
    }

    @Test
    fun aTimedRestartIsRefusedWhenItsSavedOwnerNoLongerOwnsTheWorkspace() {
        val owner = AppOwner("com.example.gone", "ab".repeat(32))
        val command =
            KeepRunningCommand(
                "keep-${UUID.randomUUID().toString().take(8)}",
                name,
                listOf("/bin/sh", "-c", "echo resurrected"),
                "",
                owner = owner,
            )
        assertTrue(KeepRunningStore(context).save(command))
        jobs.restarts.schedule(command.id, 0, claim = "previous-run")
        val result =
            jobs.start(
                name,
                workspaces.existing(name),
                command.argv,
                command.cwd,
                command,
                owner,
                restart = true,
                claim = "previous-run",
            )
        assertEquals(WorkspaceJobs.StartCode.STALE, result.code)
        assertTrue(jobs.list().none { it.workspaceName == name })
        assertNull(KeepRunningStore(context).get(command.id))
    }

    @Test
    fun aTimedRestartWithInvalidArgumentsClearsItsClaimAndEntry() {
        val command =
            KeepRunningCommand(
                "keep-${UUID.randomUUID().toString().take(8)}",
                name,
                listOf("/bin/sh"),
                "../outside",
            )
        assertTrue(KeepRunningStore(context).save(command))
        jobs.restarts.schedule(command.id, 0, claim = "previous-run")
        val result =
            jobs.start(
                name,
                workspaces.existing(name),
                command.argv,
                command.cwd,
                command,
                restart = true,
                claim = "previous-run",
            )
        assertEquals(WorkspaceJobs.StartCode.INVALID_ARGUMENT, result.code)
        assertTrue(jobs.list().none { it.workspaceName == name })
        assertNull(KeepRunningStore(context).get(command.id))
    }

    @Test
    fun aSecondRestartForALiveKeepRunningCommandIsIgnored() {
        val command =
            KeepRunningCommand(
                "keep-${UUID.randomUUID().toString().take(8)}",
                name,
                listOf("/bin/sh", "-c", "echo up; exec sleep 1000"),
                "",
            )
        assertTrue(runBlocking { jobs.appCommands.activateForeground() })
        assertTrue(KeepRunningStore(context).save(command))
        // The service's own resume and this explicit resume may race to start it once.
        jobs.restarts.resume()
        await("the live run") {
            jobs.list().any { it.workspaceName == name && it.status.state == WorkspaceJobs.State.RUNNING }
        }
        assertEquals(1, jobs.list().count { it.workspaceName == name })
        assertEquals(
            WorkspaceJobs.StartCode.STALE,
            jobs.start(name, workspaces.existing(name), command.argv, command.cwd, command, restart = true).code,
        )
        assertEquals(1, jobs.list().count { it.workspaceName == name })
        assertEquals(1, KeepRunningStore(context).all().count { it.workspaceId == name })
    }

    @Test
    fun anAppCommandIsNotAdmittedWhenItsOwnerNoLongerOwnsTheWorkspace() {
        assertTrue(runBlocking { jobs.appCommands.activateForeground() })
        val caller = AppCaller("com.example.gateway", -1, "ab".repeat(32), "Gateway")
        val start =
            runBlocking {
                jobs.appCommands.startFromApp(
                    name,
                    workspaces.existing(name),
                    listOf("/bin/sh", "-c", "echo up; exec sleep 1000"),
                    "",
                    keepRunning = true,
                    caller = caller,
                )
            }
        assertEquals(WorkspaceJobs.StartCode.NOT_GRANTED, start.code)
        assertTrue(jobs.list().none { it.workspaceName == name })
        assertTrue(KeepRunningStore(context).all().none { it.workspaceId == name })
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

    @Test
    fun stopOfThePreviouslyDisplayedRunIdStopsTheRestartedKeepRunningCommand() {
        assertTrue(runBlocking { jobs.appCommands.activateForeground() })
        val command =
            listOf(
                "/bin/sh",
                "-c",
                "if [ ! -f /workspace/ran ]; then touch /workspace/ran; echo marker; exit 0; fi; " +
                    "echo marker; exec sleep 1000",
            )
        val keep = KeepRunningCommand("keep-${UUID.randomUUID().toString().take(8)}", name, command, "")
        val first = jobs.start(name, workspaces.existing(name), command, "", keep)
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, first.code)
        await("first run displayed") {
            jobs.list().any { it.jobId == first.jobId && "marker" in it.output }
        }
        val displayed = jobs.list().first { it.jobId == first.jobId }
        assertTrue(displayed.keepRunning)
        assertEquals(keep.id, displayed.keepId)

        // The first run exits; its saved command is restarted as a replacement run.
        await("replacement run") {
            jobs.list().any {
                it.workspaceName == name &&
                    it.jobId != first.jobId &&
                    it.status.state == WorkspaceJobs.State.RUNNING
            }
        }
        // Stop still targets the run id the user saw before the restart was admitted.
        jobs.stopFromHost(displayed.jobId)
        assertNull(KeepRunningStore(context).get(keep.id))
        await("replacement stopped") {
            jobs.list().none { it.workspaceName == name && !it.status.state.terminal }
        }
        val rowsBefore =
            jobs
                .list()
                .filter { it.workspaceName == name }
                .map { it.jobId }
                .toSet()
        context.stopService(Intent(context, WorkspaceJobService::class.java))
        await("service stopped") { !jobs.isActive }
        assertTrue(runBlocking { jobs.appCommands.activateForeground() })
        jobs.restarts.resume()
        SystemClock.sleep(2_000)
        assertEquals(
            rowsBefore,
            jobs
                .list()
                .filter { it.workspaceName == name }
                .map { it.jobId }
                .toSet(),
        )
        assertNull(KeepRunningStore(context).get(keep.id))
    }

    private fun start(command: String) {
        assertTrue(runBlocking { jobs.appCommands.activateForeground() })
        val argv = listOf("/bin/sh", "-c", command)
        val keep = KeepRunningCommand(UUID.randomUUID().toString(), name, argv, "")
        val start = jobs.start(name, workspaces.existing(name), argv, "", keep)
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, start.code)
    }

    private fun runs() = jobs.list().count { it.workspaceName == name }

    // Reading to EOF waits for the command; closing alone lets a teardown race the next setUp.
    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use {
            it.readBytes()
        }
    }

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
