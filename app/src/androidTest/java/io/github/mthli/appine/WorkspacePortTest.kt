package io.github.mthli.appine

import android.Manifest
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.net.Socket
import java.util.UUID

/** A stream to a workspace port reaches a listener that any workspace command started. */
class WorkspacePortTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val jobs = WorkspaceJobs.get(context)
    private val workspace = "port-${UUID.randomUUID().toString().take(8)}"
    private lateinit var store: File

    @Before
    fun createWorkspace() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        assertTrue(LocalWorkspace(context).create(workspace))
        store = LocalWorkspace(context).existing(workspace)
    }

    @After
    fun removeWorkspace() {
        jobs.list().filter { it.workspaceName == workspace && !it.status.state.terminal }.forEach {
            jobs.stopFromHost(it.jobId)
        }
        await("workspace worker to release its store") {
            runCatching { Machines.whileIdle(store) { store.deleteRecursively() } }.getOrDefault(false)
        }
    }

    @Test
    fun streamReachesAListenerStartedByACommand() =
        withApp {
            startListener("/bin/cat")
            openWhenListening().use { stream ->
                FileOutputStream(stream.fileDescriptor).write("ping\n".toByteArray())
                assertEquals("ping\n", readExactly(stream, 5))
            }
        }

    @Test
    fun streamEndsWhenItsCommandIsStopped() =
        withApp {
            val job = startListener("/bin/cat")
            openWhenListening().use { stream ->
                jobs.stopFromHost(job)
                assertEquals(-1, readByte(stream))
            }
            await("command to stop") { state(job).terminal }
        }

    @Test
    fun machineStaysUpUntilAStreamHasDeliveredWhatTheCommandSentBeforeExiting() =
        withApp {
            val job = startListener("/bin/sh -c 'head -c $BUFFERED /dev/zero'")
            openWhenListening().use { stream ->
                // The command exits only if every byte fits in the socket buffers on the way, since
                // a client that is not reading holds back a larger writer.
                await("command to exit") { state(job).terminal }
                SystemClock.sleep(SETTLE_MS)
                assertEquals(BUFFERED, drain(stream))
            }
        }

    @Test
    fun aStreamDeliversMoreThanTheBuffersHoldWhileItsClientReads() =
        withApp {
            val job = startListener("/bin/sh -c 'head -c $LARGE /dev/zero'")
            openWhenListening().use { stream -> assertEquals(LARGE, drain(stream)) }
            await("command to exit") { state(job).terminal }
        }

    @Test
    fun streamEndsWhenItsMachineEnds() =
        withApp {
            startListener("/bin/cat")
            openWhenListening().use { stream ->
                checkNotNull(jobs.liveWorkers[workspace]).close()
                assertEquals(-1, readByte(stream))
            }
        }

    @Test
    fun noRunningCommandMeansNoStream() =
        withApp {
            assertThrows(FileNotFoundException::class.java) { jobs.ports.open(workspace, PORT) }
        }

    @Test
    fun aLocalPortCarriesAPhoneConnectionToTheListenerUntilItIsClosed() =
        withApp {
            startListener("/bin/cat")
            jobs.localPorts.open(workspace, PORT)
            val local =
                jobs.localPorts.open.value
                    .getValue(workspace)
                    .single()
            Socket("127.0.0.1", local.localPort).use { socket ->
                socket.soTimeout = TIMEOUT.toInt()
                socket.getOutputStream().write("ping\n".toByteArray())
                assertEquals("ping", socket.getInputStream().bufferedReader().readLine())
                jobs.localPorts.close(workspace, PORT)
                assertEquals(-1, socket.getInputStream().read())
            }
        }

    private fun state(id: String): WorkspaceJobs.State = row(id).status.state

    private fun row(id: String): WorkspaceJobs.Row = jobs.list().single { it.jobId == id }

    private fun withApp(block: () -> Unit) {
        ActivityScenario.launch(PortholeActivity::class.java).use { block() }
    }

    private fun startListener(handler: String): String {
        val script = guestListener(PORT, handler)
        val start = runBlocking { jobs.startFromHost(workspace, store, listOf("sh", "-c", script), "") }
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, start.code)
        val id = checkNotNull(start.jobId)
        await("listener") { "listening" in row(id).output }
        return id
    }

    /** The listener binds a moment after it announces itself. */
    private fun openWhenListening(): ParcelFileDescriptor {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT
        while (true) {
            try {
                return jobs.ports.open(workspace, PORT)
            } catch (error: FileNotFoundException) {
                if (SystemClock.elapsedRealtime() > deadline) throw error
                SystemClock.sleep(50)
            }
        }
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

    private fun drain(stream: ParcelFileDescriptor): Int {
        val total = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER)
        while (true) {
            awaitReadable(stream)
            val count = FileInputStream(stream.fileDescriptor).read(buffer)
            if (count < 0) return total.size()
            total.write(buffer, 0, count)
        }
    }

    private fun awaitReadable(stream: ParcelFileDescriptor) {
        val poll =
            StructPollfd().apply {
                fd = stream.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
        check(Os.poll(arrayOf(poll), TIMEOUT.toInt()) == 1) { "Timed out waiting for the stream" }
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
        // An IPv4 listener: the guest loopback does not yet serve IPv4 clients of an IPv6 wildcard.
        const val PORT = 17_891
        const val BUFFERED = 100_000
        const val LARGE = 4_000_000
        const val BUFFER = 64 * 1024
        const val SETTLE_MS = 500L
        const val TIMEOUT = 60_000L
    }
}
