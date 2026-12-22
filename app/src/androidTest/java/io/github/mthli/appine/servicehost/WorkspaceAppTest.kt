package io.github.mthli.appine.servicehost

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.tamimarafat.porthole.api.WorkspaceApi
import io.github.mthli.appine.AppOwner
import io.github.mthli.appine.AppWorkspaces
import io.github.mthli.appine.KeepRunningCommand
import io.github.mthli.appine.KeepRunningStore
import io.github.mthli.appine.LocalWorkspace
import io.github.mthli.appine.Machines
import io.github.mthli.appine.PackageIdentity
import io.github.mthli.appine.PortholeActivity
import io.github.mthli.appine.WorkspaceJobs
import io.github.mthli.appine.WorkspaceNetworkSwitch
import io.github.mthli.appine.WorkspaceOwnerRecord
import io.github.mthli.appine.WorkspaceOwners
import io.github.mthli.appine.guestListener
import io.github.mthli.appine.ignoresBatteryOptimizations
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/** The installed client owns a real workspace through the provider until the user detaches it. */
class WorkspaceAppTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val key = "ui-${UUID.randomUUID().toString().take(8)}"
    private val listener =
        guestListener(
            GUEST_PORT,
            "/bin/sh -c 'printf \"HTTP/1.0 200 OK\\r\\n\\r\\nready\\n\"; sleep 60'",
        ) + " & sleep 1; echo listener-ready; wait"
    private var workspace: String? = null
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
    }

    @After
    fun tearDown() {
        val registry = AppWorkspaces.get(context)
        val ws =
            workspace
                ?: registry
                    .owners()
                    .entries
                    .firstOrNull { it.value.owner.packageName == CLIENT && it.value.key == key }
                    ?.key
        if (ws != null) {
            workspace = ws
            registry.detach(ws)
            WorkspaceJobs.get(context).appCommands.stopWorkspace(ws)
            val store = File(LocalWorkspace.directory(context), ws)
            runCatching {
                await("workspace worker release") {
                    runCatching { Machines.whileIdle(store) { store.deleteRecursively() } }.getOrDefault(false)
                }
            }
            File(LocalWorkspace.directory(context), "$ws.owner").delete()
        }
        if (!wasExempt) shell("dumpsys deviceidle whitelist -${context.packageName}")
    }

    @Test
    fun stopFindsASavedKeepRunningCommandBeforeItsJobExists() {
        val ws = "keep-${UUID.randomUUID().toString().take(8)}"
        val k = "keep-${UUID.randomUUID().toString().take(8)}"
        workspace = ws
        val owner = createOwnedByPorthole(ws, k)
        val id = "keep-${UUID.randomUUID().toString().take(8)}"
        val saved =
            KeepRunningCommand(
                id,
                ws,
                listOf("/bin/sh", "-c", "true"),
                "",
                owner = AppOwner("com.example.other", "cd".repeat(32)),
            )
        assertTrue(KeepRunningStore(context).save(saved))
        val handler = WorkspaceApiHandler(context)
        val stop = Bundle().apply { putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION) }
        val foreign = handler.call(WorkspaceApi.STOP, id, stop, context.packageName)
        assertEquals(WorkspaceApi.STATE_GONE, checkNotNull(foreign).getString(WorkspaceApi.STATE))
        assertNotNull(KeepRunningStore(context).get(id))
        KeepRunningStore(context).remove(id)
        assertTrue(KeepRunningStore(context).save(saved.copy(owner = owner)))
        val reply = handler.call(WorkspaceApi.STOP, id, stop, context.packageName)
        assertEquals(WorkspaceApi.STATE_CANCELLED, checkNotNull(reply).getString(WorkspaceApi.STATE))
        assertNull(KeepRunningStore(context).get(id))
    }

    private fun createOwnedByPorthole(
        workspaceName: String,
        key: String,
    ): AppOwner {
        assertTrue(LocalWorkspace(context).create(workspaceName))
        val owner = checkNotNull(PackageIdentity.installedOwner(context.packageManager, context.packageName))
        assertTrue(WorkspaceOwners(context).save(WorkspaceOwnerRecord(workspaceName, key, owner)))
        return owner
    }

    @Test
    fun changedCertificateOwnerIsDroppedAndWorkspaceBecomesUsers() {
        val ws = "gone-${UUID.randomUUID().toString().take(8)}"
        workspace = ws
        assertTrue(LocalWorkspace(context).create(ws))
        val owners = WorkspaceOwners(context)
        val stale = AppOwner(context.packageName, "00".repeat(32))
        assertTrue(owners.save(WorkspaceOwnerRecord(ws, key, stale)))
        assertEquals(stale, owners.record(ws)?.owner)

        assertNull(AppWorkspaces.get(context).ownerOf(ws))
        assertNull(owners.record(ws))
        assertTrue(LocalWorkspace(context).contains(ws))
    }

    @Test
    fun clientOwnsWorkspaceUntilHostDetachesIt() {
        launchClient()
        val device = UiDevice.getInstance(instrumentation)
        device.expectText("Request workspace")

        device.clickText("Request workspace")
        device.expectText("Allow workspace access?")
        device.expectText("Porthole Client", partial = true)
        device.expectText(clientOwner()!!.certDigest, partial = true)
        device.expectText("Network: allow this workspace", partial = true)
        device.clickText("Allow access")
        device.expectText("Workspace access granted.")

        await("owner record") {
            workspace =
                AppWorkspaces
                    .get(context)
                    .owners()
                    .entries
                    .firstOrNull { it.value.owner == clientOwner() && it.value.key == key }
                    ?.key
            workspace != null
        }
        val ws = checkNotNull(workspace)
        assertEquals(clientOwner(), checkNotNull(AppWorkspaces.get(context).ownerOf(ws)).owner)
        assertTrue(WorkspaceNetworkSwitch(context).enabled(ws))

        assertCrossOwnerDenied(ws)

        device.clickText("Run setup")
        device.expectText("[exited 0]", partial = true)
        device.clickText("Start listener")
        device.expectText("[running]", partial = true)
        SystemClock.sleep(LISTENER_BIND_MS)

        val jobs = WorkspaceJobs.get(context)
        val before =
            jobs
                .list()
                .filter { it.workspaceName == ws && "listener-ready" in it.output }
                .map { it.jobId }
                .toSet()
        val worker = jobs.liveWorkers[ws]
        worker?.close()
        try {
            await("keep-running listener after machine restart") {
                val listeners =
                    jobs.list().filter {
                        it.workspaceName == ws && it.jobId !in before && "listener-ready" in it.output
                    }
                listeners.any { it.status.state == WorkspaceJobs.State.RUNNING } && listeners.isNotEmpty()
            }
        } catch (error: IllegalStateException) {
            val rows =
                jobs.list().filter { it.workspaceName == ws }.map {
                    "${it.jobId.take(8)} ${it.status.state} ${it.output}"
                }
            error("$error; worker=${worker != null}; before=$before; rows=$rows")
        }
        device.clickText("Reconnect")
        device.expectText("Reconnected:", partial = true)
        device.expectText("listener-ready", partial = true)
        SystemClock.sleep(LISTENER_BIND_MS)

        device.clickText("Connect")
        SystemClock.sleep(STREAM_OPEN_MS)
        ActivityScenario.launch(PortholeActivity::class.java).use {
            device.clickText(ws)
            device.expectText("Detach")
            device.clickText("Detach")
            await("owner removed") { AppWorkspaces.get(context).ownerOf(ws) == null }
            await("app commands stopped") {
                jobs.list().none { it.workspaceName == ws && !it.status.state.terminal }
            }
        }
        assertTrue("Detached workspace becomes the user's", LocalWorkspace(context).contains(ws))
        assertNull(AppWorkspaces.get(context).ownerOf(ws))

        device.expectText("ready", partial = true)
        device.expectText("[closed]", partial = true)
        device.clickText("Connect")
        device.expectText("Workspace connection unavailable.")
        device.clickText("Reconnect")
        device.expectText("Workspace access not granted.")
        device.clickText("Run setup")
        device.expectText("notGranted", partial = true)
    }

    private fun assertCrossOwnerDenied(workspaceKey: String) {
        val resolver = context.contentResolver
        val extras =
            Bundle().apply {
                putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
                putString(WorkspaceApi.KEY, workspaceKey)
            }
        val status =
            checkNotNull(
                resolver.call(WorkspaceApi.URI, WorkspaceApi.WORKSPACE, workspaceKey, extras),
            )
        assertEquals(WorkspaceApi.VERSION, status.getInt(WorkspaceApi.CONTRACT))
        assertFalse(status.getBoolean(WorkspaceApi.GRANTED))
        assertEquals(WorkspaceApi.NOT_GRANTED, status.getString(WorkspaceApi.REASON))

        val run =
            checkNotNull(
                resolver.call(
                    WorkspaceApi.URI,
                    WorkspaceApi.RUN,
                    workspaceKey,
                    Bundle().apply {
                        putAll(extras)
                        putStringArray(WorkspaceApi.ARGV, arrayOf("sh", "-c", "true"))
                    },
                ),
            )
        assertEquals(WorkspaceApi.NOT_GRANTED, run.getString(WorkspaceApi.REASON))

        assertThrows(FileNotFoundException::class.java) {
            resolver.openFileDescriptor(WorkspaceApi.streamUri(workspaceKey, GUEST_PORT), "rw")
        }
    }

    private fun launchClient() {
        context.startActivity(
            Intent(Intent.ACTION_MAIN)
                .setClassName(CLIENT, "$CLIENT.WorkspaceClientActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra("workspaceKey", key)
                .putExtra("setupCommand", "echo setup-ok")
                .putExtra("listenerCommand", listener)
                .putExtra("port", GUEST_PORT.toString())
                .putExtra("network", true),
        )
    }

    private fun clientOwner() = PackageIdentity.installedOwner(context.packageManager, CLIENT)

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

    private fun UiDevice.clickText(text: String) {
        val selector = By.text(text)

        fun poll(ms: Long): UiObject2? {
            val deadline = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < deadline) {
                runCatching { findObjects(selector).lastOrNull() }.getOrNull()?.let { return it }
                SystemClock.sleep(50)
            }
            return null
        }
        var node = poll(2_000)
        if (node == null) {
            repeat(6) {
                if (node == null) {
                    runCatching { findObject(By.scrollable(true))?.scroll(Direction.DOWN, 0.5f) }
                    SystemClock.sleep(200)
                    node = poll(800)
                }
            }
        }
        if (node == null) node = poll(UI_TIMEOUT)
        checkNotNull(node) { "Missing button: $text" }.click()
    }

    private fun UiDevice.expectText(
        text: String,
        partial: Boolean = false,
    ) {
        val selector = if (partial) By.textContains(text) else By.text(text)
        assertTrue("Missing text: $text", wait(Until.hasObject(selector), UI_TIMEOUT))
    }

    private companion object {
        const val CLIENT = "com.tamimarafat.porthole.client"
        const val GUEST_PORT = 17896
        const val UI_TIMEOUT = 20_000L
        const val TIMEOUT_MS = 60_000L
        const val LISTENER_BIND_MS = 1_500L
        const val STREAM_OPEN_MS = 2_000L
    }
}
