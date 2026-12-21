package io.github.mthli.appine

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

class WorkspaceRestrictionsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val jobs = WorkspaceJobs.get(context)
    private val appWorkspaces = AppWorkspaces.get(context)
    private val local = LocalWorkspace(context)
    private val owners = WorkspaceOwners(context)
    private val keep = KeepRunningStore(context)
    private val caller =
        checkNotNull(
            PackageIdentity.resolveCaller(context.packageManager, context.packageName, Process.myUid()),
        )
    private val workspaces = mutableListOf<String>()
    private var wasExempt = true

    @Before
    fun setUp() {
        wasExempt = ignoresBatteryOptimizations(context)
        if (wasExempt) shell("dumpsys deviceidle whitelist -${context.packageName}")
        await("battery not exempt") { !ignoresBatteryOptimizations(context) }
    }

    @After
    fun tearDown() {
        grantNotifications()
        if (wasExempt) {
            shell("dumpsys deviceidle whitelist +${context.packageName}")
        } else {
            shell("dumpsys deviceidle whitelist -${context.packageName}")
        }
        workspaces.forEach(::cleanup)
        await("battery exemption restored") { ignoresBatteryOptimizations(context) == wasExempt }
    }

    @Test
    fun notificationDenialCreatesNothingAndRecoveryStartsOnce() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        // Revoking POST_NOTIFICATIONS kills the instrumentation process. Run this test with the
        // permission revoked before instrumentation starts:
        // `adb shell pm revoke <app> android.permission.POST_NOTIFICATIONS`, then `am instrument`.
        assumeTrue(
            "requires POST_NOTIFICATIONS revoked before instrumentation starts",
            !WorkspaceJobService.notificationsEnabled(context),
        )
        val workspace = prepare("notify")
        val owned = prepare("notify-owner")
        val denied =
            runBlocking {
                jobs.appCommands.startFromApp(
                    workspace,
                    local.existing(workspace),
                    listOf("/bin/sh", "-c", "echo notify-ok"),
                    "",
                    keepRunning = true,
                    caller = caller,
                )
            }
        assertEquals(WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED, denied.code)
        assertTrue(jobs.list().none { it.workspaceName == workspace })
        assertTrue(keep.all().none { it.workspaceId == workspace })

        val ownerDenied =
            runBlocking {
                jobs.appCommands.startFromApp(
                    owned,
                    local.existing(owned),
                    listOf("/bin/sh", "-c", "echo owner-denied"),
                    "",
                    keepRunning = false,
                    caller = caller,
                )
            }
        assertEquals(WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED, ownerDenied.code)
        assertTrue(appWorkspaces.detach(owned))

        grantNotifications()
        shell("dumpsys deviceidle whitelist +${context.packageName}")
        await("battery exempt for keep-running") { ignoresBatteryOptimizations(context) }
        ActivityScenario.launch(PortholeActivity::class.java).use {
            val accepted =
                runBlocking {
                    jobs.appCommands.startFromApp(
                        workspace,
                        local.existing(workspace),
                        listOf("/bin/sh", "-c", "echo notify-ok"),
                        "",
                        keepRunning = true,
                        caller = caller,
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.ACCEPTED, accepted.code)
            await("notification recovery job") {
                jobs.list().any { it.jobId == accepted.jobId && it.status.state.terminal }
            }
            val forbidden =
                runBlocking {
                    jobs.appCommands.startFromApp(
                        owned,
                        File(LocalWorkspace.directory(context), owned),
                        listOf("/bin/sh", "-c", "echo bypass"),
                        "",
                        keepRunning = false,
                        caller = caller,
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.NOT_GRANTED, forbidden.code)
        }
        val rows = jobs.list().filter { it.workspaceName == workspace }
        assertEquals(1, rows.size)
        assertEquals("notify-ok", rows.single().output.trim())
        assertEquals(1, keep.all().count { it.workspaceId == workspace })
        assertTrue(jobs.list().none { it.workspaceName == owned })
        assertTrue(keep.all().none { it.workspaceId == owned })
    }

    @Test
    fun batteryExemptionDenialCreatesNoKeepRunningCommandAndRecoveryAdmitsOnce() {
        grantNotifications()
        val workspace = prepare("battery")
        val owned = prepare("battery-owner")
        val denied =
            runBlocking {
                jobs.appCommands.startFromApp(
                    workspace,
                    local.existing(workspace),
                    listOf("/bin/sh", "-c", "echo battery-ok"),
                    "",
                    keepRunning = true,
                    caller = caller,
                )
            }
        assertEquals(WorkspaceJobs.StartCode.BATTERY_EXEMPTION_REQUIRED, denied.code)
        assertTrue(jobs.list().none { it.workspaceName == workspace })
        assertTrue(keep.all().none { it.workspaceId == workspace })

        val ownerDenied =
            runBlocking {
                jobs.appCommands.startFromApp(
                    owned,
                    local.existing(owned),
                    listOf("/bin/sh", "-c", "echo owner-denied"),
                    "",
                    keepRunning = true,
                    caller = caller,
                )
            }
        assertEquals(WorkspaceJobs.StartCode.BATTERY_EXEMPTION_REQUIRED, ownerDenied.code)
        assertTrue(appWorkspaces.detach(owned))

        shell("dumpsys deviceidle whitelist +${context.packageName}")
        await("battery exemption granted") { ignoresBatteryOptimizations(context) }
        ActivityScenario.launch(PortholeActivity::class.java).use {
            val accepted =
                runBlocking {
                    jobs.appCommands.startFromApp(
                        workspace,
                        local.existing(workspace),
                        listOf("/bin/sh", "-c", "echo battery-ok"),
                        "",
                        keepRunning = true,
                        caller = caller,
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.ACCEPTED, accepted.code)
            await("battery recovery job") {
                jobs.list().any { it.jobId == accepted.jobId && it.status.state.terminal }
            }
            val forbidden =
                runBlocking {
                    jobs.appCommands.startFromApp(
                        owned,
                        File(LocalWorkspace.directory(context), owned),
                        listOf("/bin/sh", "-c", "echo bypass"),
                        "",
                        keepRunning = false,
                        caller = caller,
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.NOT_GRANTED, forbidden.code)
        }
        val rows = jobs.list().filter { it.workspaceName == workspace }
        assertEquals(1, rows.size)
        assertEquals("battery-ok", rows.single().output.trim())
        assertEquals(1, keep.all().count { it.workspaceId == workspace })
        assertTrue(jobs.list().none { it.workspaceName == owned })
        assertTrue(keep.all().none { it.workspaceId == owned })
    }

    @Test
    fun foregroundActivationDenialCreatesNothingAndRecoveryChecksOwnership() {
        grantNotifications()
        val workspace = prepare("foreground")
        val owned = prepare("foreground-owner")
        stopServiceAndAwaitIdle()
        val denied =
            runBlocking {
                startOwn(workspace)
            }
        val ownerDenied =
            runBlocking {
                startOwn(owned)
            }
        if (denied.code == WorkspaceJobs.StartCode.ACCEPTED) {
            await("background start allowed job") {
                jobs.list().all { it.workspaceName != workspace || it.status.state.terminal }
            }
            assumeTrue("Android allowed a background service start", false)
        }
        assertTrue(
            "expected an activation restriction, got ${denied.code}",
            denied.code == WorkspaceJobs.StartCode.SERVICE_UNAVAILABLE ||
                denied.code == WorkspaceJobs.StartCode.ACTIVATION_REQUIRED,
        )
        assertEquals(denied.code, ownerDenied.code)
        assertTrue(jobs.list().none { it.workspaceName == workspace })
        assertTrue(jobs.list().none { it.workspaceName == owned })
        assertTrue(appWorkspaces.detach(owned))

        ActivityScenario.launch(PortholeActivity::class.java).use {
            val accepted =
                runBlocking {
                    startOwn(workspace)
                }
            assertEquals(WorkspaceJobs.StartCode.ACCEPTED, accepted.code)
            await("foreground recovery job") {
                jobs.list().any { it.jobId == accepted.jobId && it.status.state.terminal }
            }
            val forbidden =
                runBlocking {
                    startOwn(owned)
                }
            assertEquals(WorkspaceJobs.StartCode.NOT_GRANTED, forbidden.code)
        }
        val rows = jobs.list().filter { it.workspaceName == workspace }
        assertEquals(1, rows.size)
        assertEquals("foreground-ok", rows.single().output.trim())
        assertTrue(jobs.list().none { it.workspaceName == owned })
    }

    private fun prepare(prefix: String): String {
        val workspace = "$prefix-${UUID.randomUUID().toString().take(8)}"
        val key = "$prefix-key-${UUID.randomUUID().toString().take(8)}"
        assertTrue(local.create(workspace))
        assertTrue(owners.save(WorkspaceOwnerRecord(workspace, key, caller.owner())))
        workspaces.add(workspace)
        return workspace
    }

    private suspend fun startOwn(workspace: String): WorkspaceJobs.Start =
        jobs.appCommands.startFromApp(
            workspace,
            File(LocalWorkspace.directory(context), workspace),
            listOf("/bin/sh", "-c", "echo foreground-ok"),
            "",
            keepRunning = false,
            caller = caller,
        )

    private fun grantNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        assertTrue(WorkspaceJobService.notificationsEnabled(context))
    }

    private fun stopServiceAndAwaitIdle() {
        if (!jobs.isActive) return
        context.stopService(Intent(context, WorkspaceJobService::class.java))
        await("job service to stop") { !jobs.isActive }
    }

    private fun cleanup(workspace: String) {
        val store = File(LocalWorkspace.directory(context), workspace)
        runCatching { appWorkspaces.delete(workspace) }.getOrDefault(false)
        owners.remove(workspace)
        KeepRunningStore(context).all().filter { it.workspaceId == workspace }.forEach {
            KeepRunningStore(context).remove(it.id)
        }
        jobs.list().filter { it.workspaceName == workspace && !it.status.state.terminal }.forEach {
            jobs.stopFromHost(it.jobId)
        }
        await("workspace $workspace release") {
            runCatching { Machines.whileIdle(store) { store.deleteRecursively() } }.getOrDefault(false)
        }
        assertNull(appWorkspaces.ownerOf(workspace))
    }

    private fun shell(command: String) {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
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
        const val TIMEOUT_MS = 60_000L
    }
}
