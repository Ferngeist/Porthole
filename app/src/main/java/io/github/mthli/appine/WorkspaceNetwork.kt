package io.github.mthli.appine

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import androidx.core.content.edit
import java.io.FileDescriptor
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val CONNECT_TIMEOUT_MS = 15_000L
private const val DNS_TIMEOUT_MS = 8_000L
private const val NETWORK = "network"

/**
 * Process-wide limit on workspace DIAL and DNS Binder calls that can block. Below Android's
 * Binder thread pool limit so blackholed dials cannot exhaust every thread provider calls need.
 */
internal object WorkspaceNetworkCalls {
    const val MAX_IN_FLIGHT = 8
    private val inFlight = AtomicInteger()

    fun tryEnter(): Boolean {
        while (true) {
            val current = inFlight.get()
            if (current >= MAX_IN_FLIGHT) return false
            if (inFlight.compareAndSet(current, current + 1)) return true
        }
    }

    fun exit() {
        inFlight.decrementAndGet()
    }
}

/** Which workspaces may reach the internet. Every workspace starts with network off. */
internal class WorkspaceNetworkSwitch(
    context: Context,
) {
    private val saved = context.getSharedPreferences("workspace-network-v1", Context.MODE_PRIVATE)

    fun enabled(workspace: String): Boolean = saved.getBoolean(workspace, false)

    /** False when the disk commit failed, so the caller keeps showing the old state. */
    fun set(
        workspace: String,
        on: Boolean,
    ): Boolean {
        val before = enabled(workspace)
        val update = saved.edit().putBoolean(workspace, on)
        if (update.commit()) return true
        // SharedPreferences changes its in-memory snapshot even when disk commit fails.
        saved.edit { putBoolean(workspace, before) }
        return false
    }

    fun remove(workspace: String): Boolean {
        val before = saved.getBoolean(workspace, false)
        val update = saved.edit().remove(workspace)
        if (update.commit()) return true
        saved.edit { putBoolean(workspace, before) }
        return false
    }
}

/**
 * The host end of one workspace's network: the only way a socket reaches the isolated worker.
 * [enabled] is read on every request, so turning the switch off refuses new sockets at once.
 * Each request opens a socket with Porthole's own INTERNET permission on the default network
 * (so VPN and Private DNS apply) and hands over the descriptor, never a path or an address of
 * the host.
 */
internal class NetworkBroker(
    context: Context,
    private val worker: IBinder,
    private val uid: Int,
    private val enabled: () -> Boolean,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val accepting = AtomicBoolean(true)
    private val relays = CopyOnWriteArrayList<WorkspaceUdpRelay>()
    private val lock = Any()
    private var generation = 0L
    private val nextToken = AtomicLong(1)
    private val tracked = HashMap<Long, FileDescriptor>()

    private class Dialed(
        val descriptor: ParcelFileDescriptor,
        val token: Long,
    )

    private class DialResult(
        val errno: Int,
        val dialed: Dialed?,
    )

    private class DnsResult(
        val errno: Int,
        val answer: ByteArray?,
    )

    val endpoint: IBinder =
        object : Binder() {
            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int,
            ): Boolean {
                if (code !in DIAL..CLOSE || reply == null) {
                    return super.onTransact(code, data, reply, flags)
                }
                if (!accepting.get() || getCallingUid() != uid || !worker.isBinderAlive) {
                    throw SecurityException("Not the live workspace worker")
                }
                data.enforceInterface(DESCRIPTOR)
                reply.writeNoException()
                when (code) {
                    DIAL -> dial(data, reply)
                    DNS -> {
                        val result = dns(data.createByteArray())
                        reply.writeInt(result.errno)
                        reply.writeByteArray(result.answer)
                    }
                    CLOSE -> closeTracked(data.readLong())
                }
                return true
            }
        }

    fun revoke() {
        accepting.set(false)
        cut()
    }

    /** Ends this workspace's open host sockets and relays; dials stay refused while the switch is off. */
    fun networkOff() = cut()

    private fun cut() {
        val sockets: List<FileDescriptor>
        val active: List<WorkspaceUdpRelay>
        synchronized(lock) {
            generation++
            sockets = tracked.values.toList()
            tracked.clear()
            active = relays.toList()
        }
        sockets.forEach { fd ->
            try {
                Os.shutdown(fd, OsConstants.SHUT_RDWR)
            } catch (_: ErrnoException) {
                // Closing below still ends the host's copy.
            }
            runCatching { Os.close(fd) }
        }
        active.forEach(WorkspaceUdpRelay::stop)
    }

    private fun closeTracked(token: Long) {
        // Close is a worker claim, not proof the worker dropped its descriptor: shut the shared
        // socket down before dropping tracking so a kept descriptor cannot outlive network-off.
        val fd =
            synchronized(lock) {
                val fd = tracked.remove(token) ?: return
                runCatching { Os.shutdown(fd, OsConstants.SHUT_RDWR) }
                fd
            }
        runCatching { Os.close(fd) }
    }

    private fun dial(
        data: Parcel,
        reply: Parcel,
    ) {
        val type = data.readInt()
        val address = data.createByteArray() ?: ByteArray(0)
        val port = data.readInt()
        var errno = WorkspaceNetworkPolicy.refusal(enabled(), type, address, port)
        var dialed: Dialed? = null
        if (errno == 0) {
            val result = attemptDial(type, address, port)
            errno = result.errno
            dialed = result.dialed
        }
        reply.writeInt(errno)
        reply.writeLong(dialed?.token ?: 0L)
        dialed?.descriptor.use { reply.writeTypedObject(it, 0) }
    }

    private fun attemptDial(
        type: Int,
        address: ByteArray,
        port: Int,
    ): DialResult {
        if (!WorkspaceNetworkCalls.tryEnter()) return DialResult(OsConstants.EAGAIN, null)
        var errno = 0
        var dialed: Dialed? = null
        try {
            val peer = InetAddress.getByAddress(address)
            dialed =
                if (type == WorkspaceNetworkPolicy.SOCK_DGRAM) {
                    Dialed(openRelay(), 0)
                } else {
                    openStream(peer, port)
                }
        } catch (error: ErrnoException) {
            errno = error.errno
        } catch (_: IOException) {
            errno = OsConstants.EIO
        } finally {
            WorkspaceNetworkCalls.exit()
        }
        return DialResult(errno, dialed)
    }

    private fun openStream(
        address: InetAddress,
        port: Int,
    ): Dialed {
        val network = connectivity.activeNetwork ?: throw ErrnoException(NETWORK, OsConstants.ENETUNREACH)
        val startGeneration = synchronized(lock) { generation }
        val family = if (address is Inet6Address) OsConstants.AF_INET6 else OsConstants.AF_INET
        val socket = Os.socket(family, WorkspaceNetworkPolicy.SOCK_STREAM, 0)
        var keep = false
        try {
            network.bindSocket(socket)
            connect(socket, address, port)
            val token = nextToken.getAndIncrement()
            val descriptor = ParcelFileDescriptor.dup(socket)
            synchronized(lock) {
                if (!accepting.get() || !enabled() || startGeneration != generation) {
                    runCatching { descriptor.close() }
                    throw ErrnoException(NETWORK, WorkspaceNetworkPolicy.EACCES)
                }
                tracked[token] = socket
            }
            keep = true
            return Dialed(descriptor, token)
        } finally {
            if (!keep) runCatching { Os.close(socket) }
        }
    }

    /** A SEQPACKET pair: the worker gets one end, the host relay owns the other and every socket. */
    private fun openRelay(): ParcelFileDescriptor {
        val network = connectivity.activeNetwork ?: throw ErrnoException(NETWORK, OsConstants.ENETUNREACH)
        val startGeneration = synchronized(lock) { generation }
        val ends = arrayOf(FileDescriptor(), FileDescriptor())
        val type =
            OsConstants.SOCK_SEQPACKET or OsConstants.SOCK_NONBLOCK or OsConstants.SOCK_CLOEXEC
        Os.socketpair(OsConstants.AF_UNIX, type, 0, ends[0], ends[1])
        var ok = false
        var worker: ParcelFileDescriptor? = null
        try {
            worker = ParcelFileDescriptor.dup(ends[1])
            Os.close(ends[1])
            lateinit var relay: WorkspaceUdpRelay
            relay = WorkspaceUdpRelay(ends[0], network, { enabled() }) { relays.remove(relay) }
            synchronized(lock) {
                if (!accepting.get() || !enabled() || startGeneration != generation) {
                    throw ErrnoException(NETWORK, WorkspaceNetworkPolicy.EACCES)
                }
                relays.add(relay)
            }
            relay.start()
            ok = true
            return checkNotNull(worker)
        } finally {
            if (!ok) {
                runCatching { worker?.close() }
                runCatching { Os.close(ends[0]) }
                runCatching { Os.close(ends[1]) }
            }
        }
    }

    private fun connect(
        socket: FileDescriptor,
        address: InetAddress,
        port: Int,
    ) {
        // A blocking connect gives up after the send timeout; the guest sets its own afterwards.
        Os.setsockoptTimeval(
            socket,
            OsConstants.SOL_SOCKET,
            OsConstants.SO_SNDTIMEO,
            StructTimeval.fromMillis(CONNECT_TIMEOUT_MS),
        )
        Os.connect(socket, address, port)
        Os.setsockoptTimeval(socket, OsConstants.SOL_SOCKET, OsConstants.SO_SNDTIMEO, StructTimeval.fromMillis(0))
    }

    /** The answer to a raw DNS query, or the errno when off, busy or nothing answered in time. */
    private fun dns(query: ByteArray?): DnsResult {
        if (query == null || !enabled()) return DnsResult(OsConstants.ENETUNREACH, null)
        if (!WorkspaceNetworkCalls.tryEnter()) return DnsResult(OsConstants.EAGAIN, null)
        try {
            val network: Network? =
                connectivity.activeNetwork
                    ?: return DnsResult(OsConstants.ENETUNREACH, null)
            val answer = CompletableFuture<ByteArray?>()
            DnsResolver.getInstance().rawQuery(
                network,
                query,
                DnsResolver.FLAG_EMPTY,
                Runnable::run,
                null,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(
                        result: ByteArray,
                        rcode: Int,
                    ) {
                        answer.complete(result)
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        answer.complete(null)
                    }
                },
            )
            val result = runCatching { answer.get(DNS_TIMEOUT_MS, MILLISECONDS) }.getOrNull()
            return if (result != null) DnsResult(0, result) else DnsResult(OsConstants.ETIMEDOUT, null)
        } finally {
            WorkspaceNetworkCalls.exit()
        }
    }

    internal companion object {
        const val DIAL = IBinder.FIRST_CALL_TRANSACTION
        const val DNS = IBinder.FIRST_CALL_TRANSACTION + 1
        const val CLOSE = IBinder.FIRST_CALL_TRANSACTION + 2
        const val DESCRIPTOR = "com.tamimarafat.porthole.private.WorkspaceNetwork"
    }
}
