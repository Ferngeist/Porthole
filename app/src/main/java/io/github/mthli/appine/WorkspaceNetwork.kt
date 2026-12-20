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

private const val CONNECT_TIMEOUT_MS = 15_000L
private const val DNS_TIMEOUT_MS = 8_000L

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

    val endpoint: IBinder =
        object : Binder() {
            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int,
            ): Boolean {
                if ((code != DIAL && code != DNS) || reply == null) return super.onTransact(code, data, reply, flags)
                if (!accepting.get() || getCallingUid() != uid || !worker.isBinderAlive) {
                    throw SecurityException("Not the live workspace worker")
                }
                data.enforceInterface(DESCRIPTOR)
                reply.writeNoException()
                if (code == DIAL) dial(data, reply) else reply.writeByteArray(dns(data.createByteArray()))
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
        relays.forEach(WorkspaceUdpRelay::stop)
    }

    private fun dial(
        data: Parcel,
        reply: Parcel,
    ) {
        val type = data.readInt()
        val address = data.createByteArray() ?: ByteArray(0)
        val port = data.readInt()
        var errno = WorkspaceNetworkPolicy.refusal(enabled(), type, address, port)
        var descriptor: ParcelFileDescriptor? = null
        if (errno == 0) {
            try {
                val peer = InetAddress.getByAddress(address)
                descriptor =
                    if (type == WorkspaceNetworkPolicy.SOCK_DGRAM) {
                        openRelay()
                    } else {
                        openStream(peer, port)
                    }
            } catch (error: ErrnoException) {
                errno = error.errno
            } catch (_: IOException) {
                errno = OsConstants.EIO
            }
        }
        reply.writeInt(errno)
        descriptor.use { reply.writeTypedObject(it, 0) }
    }

    private fun openStream(
        address: InetAddress,
        port: Int,
    ): ParcelFileDescriptor {
        val network = connectivity.activeNetwork ?: throw ErrnoException("network", OsConstants.ENETUNREACH)
        val family = if (address is Inet6Address) OsConstants.AF_INET6 else OsConstants.AF_INET
        val socket = Os.socket(family, WorkspaceNetworkPolicy.SOCK_STREAM, 0)
        try {
            network.bindSocket(socket)
            connect(socket, address, port)
            return ParcelFileDescriptor.dup(socket)
        } finally {
            Os.close(socket)
        }
    }

    /** A SEQPACKET pair: the worker gets one end, the host relay owns the other and every socket. */
    private fun openRelay(): ParcelFileDescriptor {
        val network = connectivity.activeNetwork ?: throw ErrnoException("network", OsConstants.ENETUNREACH)
        val ends = arrayOf(FileDescriptor(), FileDescriptor())
        val type =
            OsConstants.SOCK_SEQPACKET or OsConstants.SOCK_NONBLOCK or OsConstants.SOCK_CLOEXEC
        Os.socketpair(OsConstants.AF_UNIX, type, 0, ends[0], ends[1])
        var ok = false
        try {
            val worker = ParcelFileDescriptor.dup(ends[1])
            Os.close(ends[1])
            lateinit var relay: WorkspaceUdpRelay
            relay = WorkspaceUdpRelay(ends[0], network, { enabled() }) { relays.remove(relay) }
            relays.add(relay)
            relay.start()
            ok = true
            return worker
        } finally {
            if (!ok) {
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

    /** The answer to a raw DNS query, or null when network is off or nothing answered in time. */
    private fun dns(query: ByteArray?): ByteArray? {
        val network: Network? = connectivity.activeNetwork
        if (query == null || network == null || !enabled()) return null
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
        return runCatching { answer.get(DNS_TIMEOUT_MS, MILLISECONDS) }.getOrNull()
    }

    internal companion object {
        const val DIAL = IBinder.FIRST_CALL_TRANSACTION
        const val DNS = IBinder.FIRST_CALL_TRANSACTION + 1
        const val DESCRIPTOR = "com.tamimarafat.porthole.private.WorkspaceNetwork"
    }
}
