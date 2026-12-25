package io.github.mthli.appine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

// Not InetAddress.getLoopbackAddress(), which is ::1 on Android.
private const val LOOPBACK = "127.0.0.1"

/** A guest [port] served at this phone's [host] address and [localPort]. */
internal data class LocalPort(
    val port: Int,
    val localPort: Int,
    val host: String = LOOPBACK,
) {
    fun onNetwork(): Boolean = host != LOOPBACK

    // The address, not "localhost": another app could hold the same port on ::1.
    fun url(): String = "http://$host:$localPort"
}

/** Who may connect to an open port. */
internal enum class LocalPortAccess {
    PHONE,
    NETWORK,
}

/**
 * This phone's IPv4 address on Wi-Fi or Ethernet. Binding to it, not to every address, keeps the
 * port off mobile data and VPNs.
 * shortcut: a port keeps the address it opened with, so it is reopened by hand after the phone
 * changes network; follow a NetworkCallback if that shows up.
 */
@Suppress("DEPRECATION") // The active network is the VPN's while one is on.
internal fun networkAddress(context: Context): String {
    val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    return connectivity.allNetworks
        .filter { network ->
            val capabilities = connectivity.getNetworkCapabilities(network)
            capabilities != null &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                (
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                )
        }.flatMap { connectivity.getLinkProperties(it)?.linkAddresses.orEmpty() }
        .firstNotNullOfOrNull { (it.address as? Inet4Address)?.hostAddress }
        ?: throw IOException("Connect to Wi-Fi or Ethernet, then open the port again.")
}

/** One accepted connection joined to the guest. */
internal interface LocalConnection {
    fun start(onFinished: () -> Unit)

    fun close()
}

/**
 * Guest ports the user opened to a browser, on this phone or on its network. They are never saved:
 * every port is closed again after Porthole's process ends.
 * [join] connects an accepted socket to the guest and owns the socket once it returns.
 */
internal class WorkspaceLocalPorts(
    private val join: (workspace: String, port: Int, client: Socket) -> LocalConnection,
) {
    private val listeners = mutableMapOf<Pair<String, Int>, Listener>()
    private val _open = MutableStateFlow<Map<String, List<LocalPort>>>(emptyMap())

    /** The open ports by workspace. */
    val open: StateFlow<Map<String, List<LocalPort>>> = _open.asStateFlow()

    /** Serves [port] on [host] only; a port already open on another address moves to this one. */
    @Synchronized
    fun open(
        workspace: String,
        port: Int,
        host: String = LOOPBACK,
    ) {
        require(port in 1..WorkspacePortUri.MAX_PORT) { "Invalid port" }
        val before = listeners[workspace to port]
        if (before?.host == host) return
        val listener = Listener(workspace, port, host, bind(port, host))
        before?.close()
        listeners[workspace to port] = listener
        publish()
        Thread(listener::run, "porthole-local-port").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun close(
        workspace: String,
        port: Int,
    ) {
        listeners.remove(workspace to port)?.close()
        publish()
    }

    @Synchronized
    fun closeAll(workspace: String) {
        listeners.keys.filter { it.first == workspace }.forEach { listeners.remove(it)?.close() }
        publish()
    }

    private fun publish() {
        val ports =
            listeners.values
                .groupBy({ it.workspace }, { LocalPort(it.port, it.server.localPort, it.host) })
        _open.update { ports }
    }

    /** The guest's own port number, or any free one when it is taken or below 1024. */
    private fun bind(
        port: Int,
        host: String,
    ): ServerSocket {
        val address = InetAddress.getByName(host)
        return try {
            ServerSocket(port, BACKLOG, address)
        } catch (_: IOException) {
            ServerSocket(0, BACKLOG, address)
        }
    }

    private inner class Listener(
        val workspace: String,
        val port: Int,
        val host: String,
        val server: ServerSocket,
    ) {
        private val connections = mutableSetOf<LocalConnection>()

        fun run() {
            try {
                while (true) serve(server.accept())
            } catch (_: IOException) {
                // Closed, or the system refused to accept more: either way the port is gone.
                ended()
            }
        }

        private fun ended() {
            synchronized(this@WorkspaceLocalPorts) {
                if (listeners[workspace to port] === this) close(workspace, port)
            }
        }

        private fun serve(client: Socket) {
            val connection =
                try {
                    join(workspace, port, client)
                } catch (_: IOException) {
                    // Nothing listens in the guest right now; the port stays open for when it does.
                    runCatching { client.close() }
                    return
                }
            val accepted = synchronized(this) { !server.isClosed && connections.add(connection) }
            if (accepted) {
                connection.start { synchronized(this) { connections.remove(connection) } }
            } else {
                connection.close()
            }
        }

        fun close() {
            val ending =
                synchronized(this) {
                    runCatching { server.close() }
                    connections.toList()
                }
            ending.forEach(LocalConnection::close)
        }
    }

    private companion object {
        const val BACKLOG = 16
    }
}
