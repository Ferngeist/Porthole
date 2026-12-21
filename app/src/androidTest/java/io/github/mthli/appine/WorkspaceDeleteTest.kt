package io.github.mthli.appine

import android.Manifest
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import kotlinx.coroutines.runBlocking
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
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class WorkspaceDeleteTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val jobs = WorkspaceJobs.get(context)
    private val appWorkspaces = AppWorkspaces.get(context)
    private val local = LocalWorkspace(context)
    private val owners = WorkspaceOwners(context)
    private val network = WorkspaceNetworkSwitch(context)
    private var wasExempt = true

    @Before
    fun setUp() {
        wasExempt = ignoresBatteryOptimizations(context)
        if (!wasExempt) shell("dumpsys deviceidle whitelist +${context.packageName}")
        await("battery exempt") { ignoresBatteryOptimizations(context) }
    }

    @After
    fun tearDown() {
        if (!wasExempt) shell("dumpsys deviceidle whitelist -${context.packageName}")
        await("battery exemption restored") { ignoresBatteryOptimizations(context) == wasExempt }
    }

    private fun shell(command: String) {
        android.os.ParcelFileDescriptor
            .AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(command),
            ).use { it.readBytes() }
    }

    @Test
    fun activeDeleteStopsEveryRunCancelsRestartsClosesStreamsAndRemovesStore() {
        val env = prepare(keepNetworkOn = true)
        var stream: ParcelFileDescriptor? = null
        var pendingToken: String? = null
        try {
            val store = local.existing(env.workspace)
            val write =
                runBlocking {
                    jobs.appCommands.startFromApp(
                        env.workspace,
                        store,
                        listOf("/bin/sh", "-c", "echo kept > /workspace/kept.txt"),
                        "",
                        keepRunning = false,
                        caller = env.caller,
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.ACCEPTED, write.code)
            await("data write") {
                jobs.list().any { it.jobId == write.jobId && it.status.state.terminal }
            }
            val user =
                runBlocking {
                    jobs.startFromHost(
                        env.workspace,
                        store,
                        listOf("/bin/sh", "-c", "echo user-running; exec sleep 1000"),
                        "",
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.ACCEPTED, user.code)
            val listener =
                runBlocking {
                    jobs.appCommands.startFromApp(
                        env.workspace,
                        store,
                        listOf(
                            "/bin/sh",
                            "-c",
                            "echo listening; /bin/busybox nc -l -p $PORT -s 127.0.0.1 -e /bin/cat",
                        ),
                        "",
                        keepRunning = true,
                        caller = env.caller,
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.ACCEPTED, listener.code)
            await("listener ready") {
                jobs.list().any { it.jobId == listener.jobId && "listening" in it.output }
            }
            SystemClock.sleep(LISTENER_BIND_MS)
            stream = appWorkspaces.openStream(env.caller, env.key, PORT)
            FileOutputStream(stream.fileDescriptor).write("ping\n".toByteArray())
            assertEquals("ping\n", readExactly(stream, 5))
            val pending = KeepRunningCommand("pending-${UUID.randomUUID()}", env.workspace, listOf("/bin/sh"), "")
            assertTrue(KeepRunningStore(context).save(pending))

            assertTrue(appWorkspaces.delete(env.workspace))

            assertEquals(-1, readByte(stream))
            stream.close()
            stream = null
            await("all commands stopped") {
                jobs.list().none { it.workspaceName == env.workspace && !it.status.state.terminal }
            }
            assertFalse(File(LocalWorkspace.directory(context), env.workspace).exists())
            assertNull(appWorkspaces.ownerOf(env.workspace))
            assertNull(appWorkspaces.resolve(env.caller, env.key))
            assertNull(jobs.liveWorkers[env.workspace])
            assertFalse(network.enabled(env.workspace))
            assertTrue(
                KeepRunningStore(context)
                    .all()
                    .none { it.workspaceId == env.workspace },
            )
            assertThrows(FileNotFoundException::class.java) {
                appWorkspaces.openStream(env.caller, env.key, PORT)
            }
            val denied =
                runBlocking {
                    jobs.appCommands.startFromApp(
                        env.workspace,
                        store,
                        listOf("/bin/sh", "-c", "echo denied"),
                        "",
                        keepRunning = false,
                        caller = env.caller,
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.NOT_GRANTED, denied.code)
            val request = appWorkspaces.request(env.caller, env.key, network = false)
            pendingToken = request.approval
            assertFalse(request.granted)
            assertNotNull(request.approval)
            if (request.workspace != null) {
                assertFalse(local.contains(request.workspace))
            }
        } finally {
            pendingToken?.let { appWorkspaces.decide(it, allow = false) }
            stream?.close()
            cleanup(env.workspace)
        }
    }

    @Test
    fun interruptedCleanupKeepsAccessRevokedAndRetriesToCompletion() {
        val env = prepare(keepNetworkOn = true)
        val store = local.existing(env.workspace)
        val marker = File(store, "marker.txt").apply { writeText("kept") }
        Os.chmod(store.path, 0b101_000_000)
        var pendingToken: String? = null
        try {
            assertFalse(appWorkspaces.delete(env.workspace))
            assertTrue(store.isDirectory)
            assertTrue(marker.isFile)
            assertNull(appWorkspaces.ownerOf(env.workspace))
            assertNull(appWorkspaces.resolve(env.caller, env.key))
            assertFalse(network.enabled(env.workspace))
            assertTrue(
                KeepRunningStore(context)
                    .all()
                    .none { it.workspaceId == env.workspace },
            )
            val blocked =
                jobs.start(
                    env.workspace,
                    store,
                    listOf("/bin/sh", "-c", "echo blocked"),
                    "",
                )
            assertEquals(WorkspaceJobs.StartCode.BUSY, blocked.code)
            val denied =
                runBlocking {
                    jobs.appCommands.startFromApp(
                        env.workspace,
                        store,
                        listOf("/bin/sh", "-c", "echo denied"),
                        "",
                        keepRunning = false,
                        caller = env.caller,
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.NOT_GRANTED, denied.code)

            Os.chmod(store.path, 0b111_101_101)
            assertTrue(appWorkspaces.delete(env.workspace))
            assertFalse(File(LocalWorkspace.directory(context), env.workspace).exists())
            assertNull(appWorkspaces.resolve(env.caller, env.key))
            assertNull(appWorkspaces.ownerOf(env.workspace))
            val request = appWorkspaces.request(env.caller, env.key, network = false)
            pendingToken = request.approval
            assertFalse(request.granted)
            assertNull(appWorkspaces.resolve(env.caller, env.key))
        } finally {
            pendingToken?.let { appWorkspaces.decide(it, allow = false) }
            if (store.exists()) runCatching { Os.chmod(store.path, 0b111_101_101) }
            cleanup(env.workspace)
        }
    }

    @Test
    fun deletingNameStaysReservedUntilCleanupCompletesWithoutRevokingReplacement() {
        val suffix = UUID.randomUUID().toString().take(8)
        val env = prepare(keepNetworkOn = true, label = "Deletecollision $suffix")
        val store = local.existing(env.workspace)
        var replacement: String? = null
        var pendingToken: String? = null
        Os.chmod(store.path, 0b101_000_000)
        try {
            assertFalse(appWorkspaces.delete(env.workspace))
            assertTrue(appWorkspaces.isDeleting(env.workspace))
            // Simulate cleanup interrupted after storage was removed but before metadata cleanup.
            Os.chmod(store.path, 0b111_101_101)
            assertTrue(store.deleteRecursively())
            assertFalse(local.contains(env.workspace))

            val request = appWorkspaces.request(env.caller, env.key, network = true)
            pendingToken = request.approval
            assertFalse(request.granted)
            val candidate = checkNotNull(request.workspace)
            assertTrue(candidate != env.workspace)
            assertTrue(appWorkspaces.decide(checkNotNull(pendingToken), allow = true))
            pendingToken = null
            replacement = candidate
            assertEquals(candidate, appWorkspaces.resolve(env.caller, env.key)?.workspace)
            assertEquals(env.key, appWorkspaces.ownerOf(candidate)?.key)
            assertTrue(network.enabled(candidate))

            // Finishing the old cleanup must leave the replacement's grant and settings intact.
            assertTrue(appWorkspaces.delete(env.workspace))
            assertFalse(appWorkspaces.isDeleting(env.workspace))
            assertFalse(File(LocalWorkspace.directory(context), env.workspace).exists())
            assertEquals(env.key, appWorkspaces.ownerOf(candidate)?.key)
            assertTrue(network.enabled(candidate))

            val reuse = appWorkspaces.request(env.caller, env.key + "-reuse", network = false)
            pendingToken = reuse.approval
            assertEquals(env.workspace, reuse.workspace)
        } finally {
            pendingToken?.let { appWorkspaces.decide(it, allow = false) }
            if (store.exists()) runCatching { Os.chmod(store.path, 0b111_101_101) }
            replacement?.let(::cleanup)
            runCatching { AppWorkspaces.get(context).delete(env.workspace) }
            cleanup(env.workspace)
        }
    }

    @Test
    fun overlappingDeletesCannotRemoveAReprovisionedWorkspace() {
        val suffix = UUID.randomUUID().toString().take(8)
        val env = prepare(keepNetworkOn = true, label = "Deleteoverlap $suffix")
        var replacement: String? = null
        var pendingToken: String? = null
        val releaseFirst = CountDownLatch(1)
        var first: Thread? = null
        try {
            // First delete generation pauses after marking its tombstone; a concurrent delete
            // takes over and completes cleanup before the first resumes final cleanup.
            val staleToken = markDelete(env.workspace)
            val resumedFirst = AtomicReference<Boolean>()
            first =
                Thread(
                    {
                        releaseFirst.await()
                        resumedFirst.set(finishDelete(env.workspace, staleToken))
                    },
                    "stale-delete",
                ).apply { start() }
            val secondResult = AtomicReference<Boolean>()
            val second =
                Thread(
                    { secondResult.set(appWorkspaces.delete(env.workspace)) },
                    "overlapping-delete",
                ).apply { start() }
            second.join(30_000)
            assertFalse(second.isAlive)
            assertTrue(checkNotNull(secondResult.get()))

            val request = appWorkspaces.request(env.caller, env.key, network = true)
            pendingToken = request.approval
            assertFalse(request.granted)
            val candidate = checkNotNull(request.workspace)
            assertEquals(env.workspace, candidate)
            assertTrue(appWorkspaces.decide(checkNotNull(pendingToken), allow = true))
            pendingToken = null
            replacement = candidate

            releaseFirst.countDown()
            val firstThread = checkNotNull(first)
            firstThread.join(30_000)
            assertFalse(firstThread.isAlive)
            assertFalse(checkNotNull(resumedFirst.get()))
            assertEquals(env.key, appWorkspaces.ownerOf(candidate)?.key)
            assertTrue(network.enabled(candidate))
            assertTrue(local.contains(candidate))
        } finally {
            releaseFirst.countDown()
            first?.join(30_000)
            pendingToken?.let { appWorkspaces.decide(it, allow = false) }
            replacement?.let(::cleanup)
            runCatching { appWorkspaces.delete(env.workspace) }
            cleanup(env.workspace)
        }
    }

    @Test
    fun approvalCannotEnableNetworkOnADeletingWorkspace() {
        val env = prepare(keepNetworkOn = false)
        val request = appWorkspaces.request(env.caller, env.key, network = true)
        val token = checkNotNull(request.approval)
        val root = LocalWorkspace.directory(context)
        Os.chmod(root.path, 0b101_000_000)
        try {
            // Owner removal fails, leaving the owner record while the tombstone is durable.
            assertFalse(appWorkspaces.delete(env.workspace))
            assertTrue(appWorkspaces.isDeleting(env.workspace))
            assertNotNull(appWorkspaces.ownerOf(env.workspace))

            assertFalse(appWorkspaces.decide(token, allow = true))
            assertFalse(network.enabled(env.workspace))
            assertNotNull(appWorkspaces.ownerOf(env.workspace))
        } finally {
            osChmodRoot(root)
            runCatching { appWorkspaces.decide(token, allow = false) }
            runCatching { appWorkspaces.delete(env.workspace) }
            cleanup(env.workspace)
        }
    }

    @Test
    fun restartKeepsTombstonedWorkspaceRevokedBlockedAndRetryable() {
        val env = prepare(keepNetworkOn = true)
        val store = local.existing(env.workspace)
        File(store, "marker.txt").writeText("kept")
        Os.chmod(store.path, 0b101_000_000)
        try {
            assertFalse(appWorkspaces.delete(env.workspace))
            assertTrue(appWorkspaces.isDeleting(env.workspace))

            // Simulate host death before revocation completed: the old grant and switch remain
            // durable, and the restarted host must re-apply the tombstone during startup.
            assertTrue(owners.save(WorkspaceOwnerRecord(env.workspace, env.key, env.caller.owner())))
            assertTrue(network.set(env.workspace, true))
            @Suppress("UNCHECKED_CAST")
            val blocked = privateField(jobs, "blockedWorkspaces") as MutableSet<String>
            synchronized(jobs) { blocked.remove(env.workspace) }
            resetRegistry()
            val registry = AppWorkspaces.get(context)

            assertNull(registry.ownerOf(env.workspace))
            assertNull(registry.resolve(env.caller, env.key))
            assertFalse(network.enabled(env.workspace))
            assertTrue(registry.isDeleting(env.workspace))
            assertEquals(
                WorkspaceJobs.StartCode.BUSY,
                jobs.start(env.workspace, store, listOf("/bin/sh", "-c", "echo blocked"), "").code,
            )
            val denied =
                runBlocking {
                    jobs.appCommands.startFromApp(
                        env.workspace,
                        store,
                        listOf("/bin/sh", "-c", "echo denied"),
                        "",
                        keepRunning = false,
                        caller = env.caller,
                    )
                }
            assertEquals(WorkspaceJobs.StartCode.NOT_GRANTED, denied.code)

            ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
                lateinit var viewModel: PortholeViewModel
                scenario.onActivity {
                    viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
                    viewModel.openWorkspace(env.workspace)
                }
                await("retry offered after restart") {
                    val current = viewModel.state.value.workspace
                    current != null && current.name == env.workspace && current.deleteError != null
                }
            }

            Os.chmod(store.path, 0b111_101_101)
            assertTrue(registry.delete(env.workspace))
            assertFalse(registry.isDeleting(env.workspace))
            assertFalse(store.exists())
            assertNull(registry.resolve(env.caller, env.key))
        } finally {
            runCatching { Os.chmod(store.path, 0b111_101_101) }
            runCatching {
                val registry = AppWorkspaces.get(context)
                if (registry.isDeleting(env.workspace)) registry.delete(env.workspace)
            }
            cleanup(env.workspace)
        }
    }

    @Test
    fun failedRevocationDoesNotClaimAccessWasRevoked() {
        val env = prepare(keepNetworkOn = true)
        val root = LocalWorkspace.directory(context)
        Os.chmod(root.path, 0b101_000_000)
        try {
            ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
                lateinit var viewModel: PortholeViewModel
                scenario.onActivity {
                    viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
                    viewModel.openWorkspace(env.workspace)
                }
                await("workspace details") {
                    val current = viewModel.state.value.workspace
                    current != null && current.name == env.workspace
                }
                val device = UiDevice.getInstance(instrumentation)
                device.clickText("Delete workspace")
                device.clickText("Delete")
                await("delete failure reported") {
                    val current = viewModel.state.value.workspace
                    current != null && current.deleteError != null
                }
                val failure = viewModel.state.value.workspace
                val error = checkNotNull(failure?.deleteError)
                assertFalse("Access is revoked" in error)
                assertNotNull(failure?.owner)
                assertNotNull(appWorkspaces.ownerOf(env.workspace))
                assertTrue(network.enabled(env.workspace))
            }
        } finally {
            Os.chmod(root.path, 0b111_000_000)
            runCatching { appWorkspaces.delete(env.workspace) }
            cleanup(env.workspace)
        }
    }

    @Test
    fun deleteConfirmationCancellationPreservesDataAndConfirmRemovesIt() {
        val env = prepare(keepNetworkOn = false)
        val marker = File(local.existing(env.workspace), "marker.txt").apply { writeText("kept") }
        var deleted = false
        try {
            ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
                lateinit var viewModel: PortholeViewModel
                scenario.onActivity {
                    viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
                    viewModel.openWorkspace(env.workspace)
                }
                await("workspace details") {
                    val current = viewModel.state.value.workspace
                    current != null && current.name == env.workspace
                }
                val device = UiDevice.getInstance(instrumentation)
                device.clickText("Delete workspace")
                device.expectText("Delete \"${env.workspace}\"?")
                device.expectText("cannot be undone", partial = true)
                device.clickText("Cancel")
                assertTrue(marker.isFile)
                assertTrue(local.contains(env.workspace))

                device.clickText("Delete workspace")
                device.clickText("Delete")
                await("workspace deleted") { viewModel.state.value.workspace == null }
                assertFalse(File(LocalWorkspace.directory(context), env.workspace).exists())
                deleted = true
            }
        } finally {
            if (!deleted) cleanup(env.workspace)
        }
    }

    @Test
    fun failedCleanupShowsRetryInDetailsAndSucceedsAfterRetry() {
        val env = prepare(keepNetworkOn = false)
        val store = local.existing(env.workspace)
        File(store, "marker.txt").writeText("kept")
        Os.chmod(store.path, 0b101_000_000)
        var deleted = false
        try {
            ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
                lateinit var viewModel: PortholeViewModel
                scenario.onActivity {
                    viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
                    viewModel.openWorkspace(env.workspace)
                }
                await("workspace details") {
                    val current = viewModel.state.value.workspace
                    current != null && current.name == env.workspace
                }
                val device = UiDevice.getInstance(instrumentation)
                device.clickText("Delete workspace")
                device.clickText("Delete")
                await("delete failure reported") {
                    val current = viewModel.state.value.workspace
                    current != null && current.deleteError != null
                }
                device.expectText("Couldn't delete workspace")
                assertTrue(store.isDirectory)
                Os.chmod(store.path, 0b111_101_101)
                device.clickText("Retry")
                await("retry deleted workspace") { viewModel.state.value.workspace == null }
                assertFalse(File(LocalWorkspace.directory(context), env.workspace).exists())
                deleted = true
            }
        } finally {
            if (store.exists()) runCatching { Os.chmod(store.path, 0b111_101_101) }
            if (!deleted) cleanup(env.workspace)
        }
    }

    private data class Env(
        val workspace: String,
        val key: String,
        val caller: AppCaller,
    )

    private fun prepare(
        keepNetworkOn: Boolean,
        label: String? = null,
    ): Env {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        val suffix = UUID.randomUUID().toString().take(8)
        val workspace = if (label != null) WorkspaceNaming.slug(label) else "delete-$suffix"
        val key = "delete-key-$suffix"
        val caller =
            checkNotNull(
                PackageIdentity.resolveCaller(context.packageManager, context.packageName, Process.myUid()),
            ).let { if (label != null) it.copy(label = label) else it }
        assertTrue(local.create(workspace))
        assertTrue(owners.save(WorkspaceOwnerRecord(workspace, key, caller.owner())))
        assertTrue(network.set(workspace, keepNetworkOn))
        assertTrue(runBlocking { jobs.appCommands.activateForeground() })
        return Env(workspace, key, caller)
    }

    private fun cleanup(workspace: String) {
        owners.remove(workspace)
        network.remove(workspace)
        KeepRunningStore(context).all().filter { it.workspaceId == workspace }.forEach {
            KeepRunningStore(context).remove(it.id)
        }
        jobs.list().filter { it.workspaceName == workspace && !it.status.state.terminal }.forEach {
            jobs.stopFromHost(it.jobId)
        }
        val store = File(LocalWorkspace.directory(context), workspace)
        if (store.exists()) runCatching { Os.chmod(store.path, 0b111_101_101) }
        await("workspace worker release") {
            runCatching {
                Machines.whileIdle(store) { store.deleteRecursively() }
            }.getOrDefault(false)
        }
        runCatching { AppWorkspaces.get(context).delete(workspace) }
    }

    private fun resetRegistry() {
        AppWorkspaces::class.java
            .getDeclaredField("instance")
            .apply { isAccessible = true }
            .set(null, null)
    }

    private fun markDelete(workspace: String): String {
        val deleting = checkNotNull(privateField(appWorkspaces, "deleting"))
        val method =
            deleting.javaClass
                .getDeclaredMethod("mark", String::class.java)
                .apply { isAccessible = true }
        return checkNotNull(method.invoke(deleting, workspace)) as String
    }

    private fun finishDelete(
        workspace: String,
        token: String,
    ): Boolean {
        val registry = AppWorkspaces.get(context)
        val deleting = checkNotNull(privateField(registry, "deleting"))
        val method =
            deleting.javaClass
                .getDeclaredMethod(
                    "finish",
                    String::class.java,
                    WorkspaceJobs::class.java,
                    String::class.java,
                ).apply { isAccessible = true }
        val lock = checkNotNull(privateField(registry, "lock"))
        return synchronized(lock) { method.invoke(deleting, workspace, jobs, token) as Boolean }
    }

    private fun osChmodRoot(root: File) {
        if (root.exists()) runCatching { Os.chmod(root.path, 0b111_000_000) }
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

    private fun UiDevice.clickText(text: String) {
        val node = findText(text)
        checkNotNull(node) { "Missing button: $text" }.click()
    }

    private fun UiDevice.findText(text: String): UiObject2? {
        val selector = By.text(text)
        // The DeleteCard title and button share text; wait for both before clicking the last (button).
        val min = if (text == "Delete workspace") 2 else 1

        fun poll(ms: Long): UiObject2? {
            val deadline = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < deadline) {
                runCatching { findObjects(selector).takeIf { it.size >= min }?.last() }
                    .getOrNull()
                    ?.let { return it }
                SystemClock.sleep(50)
            }
            return null
        }
        poll(1_000)?.let { return it }
        repeat(6) {
            runCatching { findObject(By.scrollable(true))?.scroll(Direction.DOWN, 0.5f) }
            SystemClock.sleep(200)
            poll(800)?.let { return it }
        }
        return null
    }

    private fun UiDevice.expectText(
        text: String,
        partial: Boolean = false,
    ) {
        val selector = if (partial) By.textContains(text) else By.text(text)
        assertTrue("Missing text: $text", wait(Until.hasObject(selector), UI_TIMEOUT))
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
        const val PORT = 17_893
        const val LISTENER_BIND_MS = 1_500L
        const val UI_TIMEOUT = 15_000L
        const val TIMEOUT = 60_000L
    }
}
