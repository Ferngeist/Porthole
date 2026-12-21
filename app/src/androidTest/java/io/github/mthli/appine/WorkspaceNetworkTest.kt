package io.github.mthli.appine

import android.Manifest
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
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
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/** A workspace reaches the internet only while its network switch is on, and only through the host. */
class WorkspaceNetworkTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val jobs = WorkspaceJobs.get(context)
    private val workspace = "net-${UUID.randomUUID().toString().take(8)}"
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
    fun withNetworkOnNamesResolveAndHttpsWorks() =
        withApp { viewModel ->
            setNetwork(viewModel, true)
            val job = finish(start(FETCH_HTTPS))
            assertEquals(job.output, WorkspaceJobs.State.EXITED, job.status.state)
            assertEquals(job.output, 0, job.status.exitCode)
            assertTrue(job.output, "<!doctype html>" in job.output.lowercase())
        }

    @Test
    fun withNetworkOnAGuestSocketReachesAPublicDnsServerOverUdp() =
        withApp { viewModel ->
            setNetwork(viewModel, true)
            // The guest sends its own UDP query to 1.1.1.1 (not the stub), so the socket is moved.
            val job = finish(start("nslookup example.com 1.1.1.1"))
            assertEquals(job.output, 0, job.status.exitCode)
            assertTrue(job.output, "Server:\t\t1.1.1.1" in job.output && "Name:\texample.com" in job.output)
        }

    @Test
    fun hostRefusesPrivateUdpFromACraftedWorkerBinderCall() {
        // A hostile worker can call the broker endpoint directly with any address: the host
        // checks the destination itself, independent of guest kernel policy.
        val broker = NetworkBroker(context, Binder(), Process.myUid()) { true }
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            request.writeInterfaceToken(NetworkBroker.DESCRIPTOR)
            request.writeInt(WorkspaceNetworkPolicy.SOCK_DGRAM)
            request.writeByteArray(byteArrayOf(10, 0, 2, 2))
            request.writeInt(53)
            assertTrue(broker.endpoint.transact(NetworkBroker.DIAL, request, reply, 0))
            reply.readException()
            assertEquals(WorkspaceNetworkPolicy.ENETUNREACH, reply.readInt())
            assertEquals(0L, reply.readLong())
            assertNull(reply.readTypedObject(android.os.ParcelFileDescriptor.CREATOR))
        } finally {
            reply.recycle()
            request.recycle()
        }
    }

    @Test
    fun hostRefusesPrivateTcpFromACraftedWorkerBinderCall() {
        val broker = NetworkBroker(context, Binder(), Process.myUid()) { true }
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            request.writeInterfaceToken(NetworkBroker.DESCRIPTOR)
            request.writeInt(WorkspaceNetworkPolicy.SOCK_STREAM)
            request.writeByteArray(byteArrayOf(10, 0, 2, 2))
            request.writeInt(80)
            assertTrue(broker.endpoint.transact(NetworkBroker.DIAL, request, reply, 0))
            reply.readException()
            assertEquals(WorkspaceNetworkPolicy.ENETUNREACH, reply.readInt())
            assertEquals(0L, reply.readLong())
            assertNull(reply.readTypedObject(android.os.ParcelFileDescriptor.CREATOR))
        } finally {
            reply.recycle()
            request.recycle()
        }
    }

    @Test
    fun workerCannotReaimAHandedOutTcpSocket() =
        withApp { viewModel ->
            setNetwork(viewModel, true)
            val id = start("echo start; busybox nc 1.1.1.1 80 -e /bin/cat; echo ended")
            await("command to start") { "start" in row(id).output }
            SystemClock.sleep(SETTLE_MS)
            assertFalse("the connection never opened: ${row(id).output}", row(id).status.state.terminal)
            val commands = jobs.liveWorkers[workspace]?.commands
            assertNotNull(commands)
            assertEquals(OsConstants.EPERM, commands!!.probeReaim())
        }

    @Test
    fun hostCloseCutsTheSocketEvenWhenTheWorkerKeepsItsDescriptor() {
        val broker = NetworkBroker(context, Binder(), Process.myUid()) { true }
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        val descriptor: ParcelFileDescriptor
        val token: Long
        try {
            request.writeInterfaceToken(NetworkBroker.DESCRIPTOR)
            request.writeInt(WorkspaceNetworkPolicy.SOCK_STREAM)
            request.writeByteArray(byteArrayOf(1, 1, 1, 1))
            request.writeInt(80)
            assertTrue(broker.endpoint.transact(NetworkBroker.DIAL, request, reply, 0))
            reply.readException()
            assertEquals(0, reply.readInt())
            token = reply.readLong()
            descriptor = checkNotNull(reply.readTypedObject(ParcelFileDescriptor.CREATOR))
        } finally {
            reply.recycle()
            request.recycle()
        }
        descriptor.use {
            val closeRequest = Parcel.obtain()
            val closeReply = Parcel.obtain()
            try {
                closeRequest.writeInterfaceToken(NetworkBroker.DESCRIPTOR)
                closeRequest.writeLong(token)
                assertTrue(broker.endpoint.transact(NetworkBroker.CLOSE, closeRequest, closeReply, 0))
                closeReply.readException()
            } finally {
                closeReply.recycle()
                closeRequest.recycle()
            }
            val byte = ByteArray(1)
            val read = Os.read(it.fileDescriptor, byte, 0, 1)
            assertEquals("the host must shut the shared socket down on CLOSE", 0, read)
        }
    }

    @Test
    fun hostRefusesDialAndDnsWithEagainWhenTheProcessWideCapIsFull() {
        val broker = NetworkBroker(context, Binder(), Process.myUid()) { true }
        var held = 0
        try {
            while (held < WorkspaceNetworkCalls.MAX_IN_FLIGHT && WorkspaceNetworkCalls.tryEnter()) held++
            assertEquals(WorkspaceNetworkCalls.MAX_IN_FLIGHT, held)
            val request = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                request.writeInterfaceToken(NetworkBroker.DESCRIPTOR)
                request.writeInt(WorkspaceNetworkPolicy.SOCK_STREAM)
                request.writeByteArray(byteArrayOf(1, 1, 1, 1))
                request.writeInt(80)
                assertTrue(broker.endpoint.transact(NetworkBroker.DIAL, request, reply, 0))
                reply.readException()
                assertEquals(OsConstants.EAGAIN, reply.readInt())
                assertEquals(0L, reply.readLong())
                assertNull(reply.readTypedObject(android.os.ParcelFileDescriptor.CREATOR))
            } finally {
                reply.recycle()
                request.recycle()
            }
            val dnsRequest = Parcel.obtain()
            val dnsReply = Parcel.obtain()
            try {
                dnsRequest.writeInterfaceToken(NetworkBroker.DESCRIPTOR)
                dnsRequest.writeByteArray(ByteArray(12))
                assertTrue(broker.endpoint.transact(NetworkBroker.DNS, dnsRequest, dnsReply, 0))
                dnsReply.readException()
                assertEquals(OsConstants.EAGAIN, dnsReply.readInt())
                assertNull(dnsReply.createByteArray())
            } finally {
                dnsReply.recycle()
                dnsRequest.recycle()
            }
        } finally {
            repeat(held) { WorkspaceNetworkCalls.exit() }
        }
    }

    @Test
    fun withNetworkOnPrivateAddressesAreStillRefused() =
        withApp { viewModel ->
            setNetwork(viewModel, true)
            // 10.0.2.2 is the emulator's host, 192.168.1.1 a typical router: the user's own networks.
            val job = finish(start(FETCH_LOCAL))
            assertEquals(job.output, 4, Regex("Network unreachable").findAll(job.output).count())
        }

    @Test
    fun withNetworkOnCommandsAreRootAndApkAddSucceeds() =
        withApp { viewModel ->
            setNetwork(viewModel, true)
            // The emulator has no IPv6 route and apk tries the AAAA answer first; pin the CDN's
            // IPv4 address so this covers root, TLS and apk rather than the emulator network.
            val cdn =
                InetAddress
                    .getAllByName("dl-cdn.alpinelinux.org")
                    .filterIsInstance<Inet4Address>()
                    .first()
                    .hostAddress
            val script =
                "echo '$cdn dl-cdn.alpinelinux.org' >> /etc/hosts; " +
                    "id -u; apk add --no-cache tzdata && test -f /usr/share/zoneinfo/UTC && echo apk-ok"
            val job = finish(start(script))
            assertEquals(job.output, WorkspaceJobs.State.EXITED, job.status.state)
            assertEquals(job.output, 0, job.status.exitCode)
            assertTrue(job.output, job.output.startsWith("0\n"))
            assertTrue(job.output, "apk-ok" in job.output)
        }

    @Test
    fun withNetworkOffNeitherNamesNorConnectionsWork() =
        withApp {
            val job = finish(start("nslookup example.com 127.0.0.53; wget -T 5 -qO- http://93.184.216.34/ 2>&1"))
            assertTrue(job.output, "SERVFAIL" in job.output)
            assertTrue(job.output, "Permission denied" in job.output)
            assertFalse(job.output, "Name:\texample.com" in job.output)
        }

    @Test
    fun turningNetworkOffEndsAnOpenConnection() =
        withApp { viewModel ->
            setNetwork(viewModel, true)
            // cat blocks reading the connection, so only the connection ending can end the command.
            val id = start("echo start; busybox nc 1.1.1.1 80 -e /bin/cat; echo ended")
            await("command to start") { "start" in row(id).output }
            SystemClock.sleep(SETTLE_MS)
            assertFalse("the connection never opened: ${row(id).output}", row(id).status.state.terminal)
            setNetwork(viewModel, false)
            val job = finish(id, 15_000L)
            assertTrue(job.output, "ended" in job.output)
        }

    @Test
    fun guestListenersAreNotReachableFromTheHost() =
        withApp { viewModel ->
            setNetwork(viewModel, true)
            val id = start("echo listening; busybox nc -l -p $PORT -s 0.0.0.0 -e /bin/cat")
            await("listener") { "listening" in row(id).output }
            SystemClock.sleep(SETTLE_MS)
            assertThrows(java.io.IOException::class.java) {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", PORT), 2_000) }
            }
        }

    private fun row(id: String): WorkspaceJobs.Row = jobs.list().single { it.jobId == id }

    private fun start(script: String): String {
        val start = runBlocking { jobs.startFromHost(workspace, store, listOf("sh", "-c", script), "") }
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, start.code)
        return checkNotNull(start.jobId)
    }

    private fun finish(
        id: String,
        timeout: Long = TIMEOUT,
    ): WorkspaceJobs.Row {
        await("command to end", timeout) { row(id).status.state.terminal }
        return row(id)
    }

    private fun setNetwork(
        viewModel: PortholeViewModel,
        on: Boolean,
    ) {
        viewModel.onNetworkChange(on)
        await("network switch") {
            viewModel.state.value.workspace
                ?.network == on
        }
    }

    private fun withApp(block: (PortholeViewModel) -> Unit) {
        ActivityScenario.launch(PortholeActivity::class.java).use { scenario ->
            lateinit var viewModel: PortholeViewModel
            scenario.onActivity {
                viewModel = ViewModelProvider(it)[PortholeViewModel::class.java]
                viewModel.openWorkspace(workspace)
            }
            await("workspace details") { viewModel.state.value.workspace != null }
            block(viewModel)
        }
    }

    private fun await(
        label: String,
        timeout: Long = TIMEOUT,
        ready: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(50)
        }
    }

    private companion object {
        const val PORT = 18_081
        const val FETCH_HTTPS =
            "nslookup example.com 127.0.0.53 && wget -T 30 -qO /tmp/page https://example.com && head -c 40 /tmp/page"
        const val FETCH_LOCAL =
            "for ip in 10.0.2.2 192.168.1.1 169.254.1.1 100.64.0.1; do wget -T 5 -qO- http://\$ip/; done 2>&1"
        const val SETTLE_MS = 4_000L
        const val TIMEOUT = 240_000L
    }
}
