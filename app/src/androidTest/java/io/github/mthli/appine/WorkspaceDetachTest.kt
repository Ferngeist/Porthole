package io.github.mthli.appine

import android.Manifest
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

class WorkspaceDetachTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val jobs = WorkspaceJobs.get(context)
    private val appWorkspaces = AppWorkspaces.get(context)
    private val local = LocalWorkspace(context)
    private val owners = WorkspaceOwners(context)
    private val network = WorkspaceNetworkSwitch(context)
    private val workspace = "detach-${UUID.randomUUID().toString().take(8)}"
    private val key = "detach-key-${UUID.randomUUID().toString().take(8)}"
    private lateinit var caller: AppCaller
    private var wasExempt = true
    private var pendingToken: String? = null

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
        caller =
            checkNotNull(
                PackageIdentity.resolveCaller(context.packageManager, context.packageName, Process.myUid()),
            )
        assertTrue(local.create(workspace))
        assertTrue(owners.save(WorkspaceOwnerRecord(workspace, key, caller.owner())))
        assertTrue(network.set(workspace, true))
    }

    @After
    fun tearDown() {
        pendingToken?.let { appWorkspaces.decide(it, allow = false) }
        owners.remove(workspace)
        network.set(workspace, false)
        KeepRunningStore(context).all().filter { it.workspaceId == workspace }.forEach {
            KeepRunningStore(context).remove(it.id)
        }
        jobs.list().filter { it.workspaceName == workspace && !it.status.state.terminal }.forEach {
            jobs.stopFromHost(it.jobId)
        }
        appWorkspaces.detach(workspace)
        val store = File(LocalWorkspace.directory(context), workspace)
        await("workspace worker release") {
            runCatching {
                Machines.whileIdle(store) { store.deleteRecursively() }
            }.getOrDefault(false)
        }
        if (!wasExempt) shell("dumpsys deviceidle whitelist -${context.packageName}")
    }

    @Test
    fun detachClosesStreamsStopsCommandsRevokesNetworkAndKeepsData() {
        assertTrue(runBlocking { jobs.appCommands.activateForeground() })
        val store = local.existing(workspace)
        val write =
            runBlocking {
                jobs.appCommands.startFromApp(
                    workspace,
                    store,
                    listOf("/bin/sh", "-c", "echo kept-data > /workspace/kept.txt"),
                    "",
                    keepRunning = false,
                    caller = caller,
                )
            }
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, write.code)
        await("data write") {
            jobs.list().any { it.jobId == write.jobId && it.status.state.terminal }
        }

        val listener =
            runBlocking {
                jobs.appCommands.startFromApp(
                    workspace,
                    store,
                    listOf(
                        "/bin/sh",
                        "-c",
                        "echo listening; /bin/busybox nc -l -p $PORT -s 127.0.0.1 -e /bin/cat",
                    ),
                    "",
                    keepRunning = true,
                    caller = caller,
                )
            }
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, listener.code)
        await("listener ready") {
            jobs.list().any { it.jobId == listener.jobId && "listening" in it.output }
        }
        SystemClock.sleep(LISTENER_BIND_MS)
        val stream = appWorkspaces.openStream(caller, key, PORT)
        FileOutputStream(stream.fileDescriptor).write("ping\n".toByteArray())
        assertEquals("ping\n", readExactly(stream, 5))

        assertTrue(appWorkspaces.detach(workspace))
        assertEquals(-1, readByte(stream))
        stream.close()
        await("owned command terminated") {
            jobs.list().none { it.workspaceName == workspace && !it.status.state.terminal }
        }
        assertTrue(KeepRunningStore(context).all().none { it.workspaceId == workspace })
        assertFalse(network.enabled(workspace))
        assertNull(appWorkspaces.resolve(caller, key))
        assertNull(appWorkspaces.ownerOf(workspace))
        assertFalse(appWorkspaces.owns(caller, workspace))
        assertTrue(local.contains(workspace))
        assertEquals(
            "kept-data",
            NativeStore.readFile(store.path, "/workspace/kept.txt")?.toString(Charsets.UTF_8)?.trim(),
        )

        val denied =
            runBlocking {
                jobs.appCommands.startFromApp(
                    workspace,
                    store,
                    listOf("/bin/sh", "-c", "echo denied"),
                    "",
                    keepRunning = false,
                    caller = caller,
                )
            }
        assertEquals(WorkspaceJobs.StartCode.NOT_GRANTED, denied.code)
        val other = caller.copy(certDigest = "00".repeat(32))
        val crossApp =
            runBlocking {
                jobs.appCommands.startFromApp(
                    workspace,
                    store,
                    listOf("/bin/sh", "-c", "echo denied"),
                    "",
                    keepRunning = false,
                    caller = other,
                )
            }
        assertEquals(WorkspaceJobs.StartCode.NOT_GRANTED, crossApp.code)

        val diagnostic =
            runBlocking {
                jobs.startFromHost(
                    workspace,
                    store,
                    listOf("/bin/sh", "-c", "echo user-diagnostic"),
                    "",
                )
            }
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, diagnostic.code)
        await("user diagnostic") {
            jobs.list().any { it.jobId == diagnostic.jobId && it.status.state.terminal }
        }
        val row = jobs.list().single { it.jobId == diagnostic.jobId }
        assertEquals("user-diagnostic", row.output.trim())
        assertNull(row.owner)

        val reassign = appWorkspaces.request(caller, key, network = true)
        pendingToken = reassign.approval
        assertFalse(reassign.granted)
        assertNotNull(reassign.approval)
        assertNotEquals(workspace, reassign.workspace)
        assertTrue(local.contains(workspace))
        assertNull(appWorkspaces.ownerOf(workspace))
    }

    private fun readExactly(
        stream: ParcelFileDescriptor,
        size: Int,
    ): String {
        val bytes = ByteArray(size)
        var read = 0
        while (read < size) {
            awaitReadable(stream)
            val count = FileInputStream(stream.fileDescriptor).read(bytes, read, size - read)
            check(count > 0) { "Stream ended after $read bytes" }
            read += count
        }
        return bytes.decodeToString()
    }

    private fun readByte(stream: ParcelFileDescriptor): Int {
        awaitReadable(stream)
        return FileInputStream(stream.fileDescriptor).read()
    }

    private fun awaitReadable(stream: ParcelFileDescriptor) {
        val poll =
            StructPollfd().apply {
                fd = stream.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
        check(Os.poll(arrayOf(poll), TIMEOUT.toInt()) == 1) { "Timed out waiting for the stream" }
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use {
            it.readBytes()
        }
    }

    private fun await(
        label: String,
        ready: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(50)
        }
    }

    private companion object {
        const val PORT = 17_892
        const val LISTENER_BIND_MS = 1_500L
        const val TIMEOUT = 60_000L
    }
}
