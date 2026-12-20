package io.github.mthli.appine

import android.net.Network
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.FileDescriptor
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/** A host-relay datagram frame: version byte, address octets, big-endian port, then payload. */
internal data class UdpDatagram(
    val address: InetAddress,
    val port: Int,
    val payload: ByteArray,
)

internal object UdpFrame {
    private const val VERSION_V4 = 4
    private const val VERSION_V6 = 6
    private const val IPV4_BYTES = 4
    private const val IPV6_BYTES = 16
    private const val VERSION_BYTES = 1
    private const val PORT_BYTES = 2
    private const val PORT_SHIFT = 8
    private const val BYTE_MASK = 0xFF
    private const val MAX_HEADER = VERSION_BYTES + IPV6_BYTES + PORT_BYTES
    private const val MAX_PAYLOAD_V6 = 65_535 - 8

    /** Keep in sync with `RELAY_FRAME_MAX` in the fork's `core/kernel/src/syscall/net.rs`. */
    const val RECEIVE_BUFFER: Int = MAX_HEADER + MAX_PAYLOAD_V6

    /** Parses and validates one worker frame; malformed or unapproved destinations are refused. */
    fun parse(
        bytes: ByteArray,
        enabled: Boolean,
    ): UdpDatagram? {
        val version = bytes.firstOrNull()?.toInt()
        val addressSize =
            when (version) {
                VERSION_V4 -> IPV4_BYTES
                VERSION_V6 -> IPV6_BYTES
                else -> 0
            }
        val header = VERSION_BYTES + addressSize + PORT_BYTES
        if (addressSize == 0 || bytes.size < header) return null
        val port =
            ((bytes[VERSION_BYTES + addressSize].toInt() and BYTE_MASK) shl PORT_SHIFT) or
                (bytes[VERSION_BYTES + addressSize + 1].toInt() and BYTE_MASK)
        val addressBytes = bytes.copyOfRange(VERSION_BYTES, VERSION_BYTES + addressSize)
        val refusal =
            WorkspaceNetworkPolicy.refusal(
                enabled,
                WorkspaceNetworkPolicy.SOCK_DGRAM,
                addressBytes,
                port,
            )
        if (refusal != 0) return null
        return UdpDatagram(
            address = InetAddress.getByAddress(addressBytes),
            port = port,
            payload = bytes.copyOfRange(header, bytes.size),
        )
    }

    fun encode(
        address: InetAddress,
        port: Int,
        payload: ByteArray,
        length: Int,
    ): ByteArray {
        val octets = address.address
        val header = VERSION_BYTES + octets.size + PORT_BYTES
        val frame = ByteArray(header + length)
        frame[0] = (if (octets.size == IPV4_BYTES) VERSION_V4 else VERSION_V6).toByte()
        octets.copyInto(frame, VERSION_BYTES)
        frame[VERSION_BYTES + octets.size] = (port ushr PORT_SHIFT).toByte()
        frame[VERSION_BYTES + octets.size + 1] = port.toByte()
        payload.copyInto(frame, header, 0, length)
        return frame
    }
}

/** Serializes a relay's stop with its sends: once [close] returns, no send runs again. */
internal class UdpRelayGate {
    private val lock = Any()
    private val open = AtomicBoolean(true)

    val isOpen: Boolean get() = open.get()

    fun <T> run(block: () -> T): T? =
        synchronized(lock) {
            if (open.get()) block() else null
        }

    fun close(block: () -> Unit) {
        synchronized(lock) {
            if (!open.compareAndSet(true, false)) return
            block()
        }
    }

    fun cleanup(block: () -> Unit) {
        synchronized(lock) {
            open.set(false)
            block()
        }
    }
}

/**
 * One workspace UDP relay: the worker holds only the other end of a SEQPACKET pair, so every
 * datagram and destination crosses the host, which checks the switch and the range policy and
 * owns the connected host sockets. Network off stops the relay and closes its sockets.
 */
internal class WorkspaceUdpRelay(
    private val hostEnd: FileDescriptor,
    private val network: Network,
    private val enabled: () -> Boolean,
    private val onDone: () -> Unit,
) {
    private class Peer(
        val address: InetAddress,
        val port: Int,
        val fd: FileDescriptor,
    )

    private val gate = UdpRelayGate()
    private val peers = LinkedHashMap<String, Peer>()
    private val buffer = ByteArray(UdpFrame.RECEIVE_BUFFER)

    fun start() {
        Thread(::run, "porthole-udp-relay").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        gate.close {
            try {
                Os.shutdown(hostEnd, OsConstants.SHUT_RDWR)
            } catch (_: ErrnoException) {
                // The loop closes the descriptor itself.
            }
        }
    }

    private fun run() {
        try {
            while (gate.isOpen && tick()) {
                // Poll again until stopped or the worker end closes.
            }
        } finally {
            gate.cleanup(::closeAll)
            onDone()
        }
    }

    private fun tick(): Boolean {
        val poll = buildPoll()
        val ready =
            try {
                Os.poll(poll, POLL_TIMEOUT_MS)
            } catch (error: ErrnoException) {
                return error.errno == OsConstants.EINTR
            }
        if (ready <= 0 || !gate.isOpen) return true
        val hostReady =
            poll[0].revents.toInt() and
                (OsConstants.POLLIN.toInt() or OsConstants.POLLHUP.toInt() or OsConstants.POLLERR.toInt()) != 0
        if (hostReady && !drainWorker()) return false
        return drainPeers(poll)
    }

    private fun buildPoll(): Array<StructPollfd> {
        val poll = arrayOfNulls<StructPollfd>(1 + peers.size)
        poll[0] =
            StructPollfd().apply {
                fd = hostEnd
                events = OsConstants.POLLIN.toShort()
            }
        var i = 1
        for (peer in peers.values) {
            poll[i++] =
                StructPollfd().apply {
                    fd = peer.fd
                    events = OsConstants.POLLIN.toShort()
                    userData = peer
                }
        }
        @Suppress("UNCHECKED_CAST")
        return poll as Array<StructPollfd>
    }

    /** Drains datagrams the worker sent; returns false when the relay should stop. */
    private fun drainWorker(): Boolean {
        while (gate.isOpen) {
            val length =
                try {
                    Os.read(hostEnd, buffer, 0, buffer.size)
                } catch (error: ErrnoException) {
                    when (error.errno) {
                        OsConstants.EINTR -> continue
                        OsConstants.EAGAIN -> return true
                        else -> return false
                    }
                }
            if (length == 0) return false
            val datagram = UdpFrame.parse(buffer.copyOf(length), enabled())
            if (datagram != null) sendPeer(datagram)
        }
        return false
    }

    private fun sendPeer(datagram: UdpDatagram) {
        gate.run {
            if (!enabled()) return@run
            val peer = peerFor(datagram.address, datagram.port) ?: return@run
            try {
                Os.write(peer.fd, datagram.payload, 0, datagram.payload.size)
            } catch (error: ErrnoException) {
                // UDP send errors are dropped; a dead connected socket is reopened next time.
                if (error.errno != OsConstants.EAGAIN && error.errno != OsConstants.EINTR) removePeer(peer)
            }
        }
    }

    private fun peerFor(
        address: InetAddress,
        port: Int,
    ): Peer? {
        val key = "${address.address.contentToString()}:$port"
        return peers[key] ?: openPeer(key, address, port)
    }

    private fun openPeer(
        key: String,
        address: InetAddress,
        port: Int,
    ): Peer? {
        if (peers.size >= MAX_PEERS) {
            peers.values.firstOrNull()?.let(::removePeer)
        }
        val family = if (address.address.size == 4) OsConstants.AF_INET else OsConstants.AF_INET6
        val fd =
            try {
                Os.socket(family, OsConstants.SOCK_DGRAM or OsConstants.SOCK_NONBLOCK or OsConstants.SOCK_CLOEXEC, 0)
            } catch (_: ErrnoException) {
                return null
            }
        val connected =
            try {
                network.bindSocket(fd)
                Os.connect(fd, InetSocketAddress(address, port))
                true
            } catch (_: ErrnoException) {
                false
            } catch (_: IOException) {
                false
            }
        if (!connected) {
            runCatching { Os.close(fd) }
            return null
        }
        return Peer(address, port, fd).also { peers[key] = it }
    }

    private fun removePeer(peer: Peer) {
        peers.values.remove(peer)
        runCatching { Os.close(peer.fd) }
    }

    /** Reads replies from the connected peer sockets and hands them to the worker. */
    private fun drainPeers(poll: Array<StructPollfd>): Boolean {
        for (entry in poll.drop(1)) {
            val peer = entry.userData as? Peer ?: continue
            if (!handlePeer(peer, entry.revents.toInt())) return false
        }
        return true
    }

    private fun handlePeer(
        peer: Peer,
        revents: Int,
    ): Boolean {
        if (revents == 0) return true
        if (revents and (OsConstants.POLLHUP.toInt() or OsConstants.POLLNVAL.toInt()) != 0) {
            removePeer(peer)
            return true
        }
        if (revents and (OsConstants.POLLIN.toInt() or OsConstants.POLLERR.toInt()) == 0) return true
        return readPeer(peer)
    }

    private fun readPeer(peer: Peer): Boolean {
        var live = true
        while (live && gate.isOpen) {
            val length =
                try {
                    Os.read(peer.fd, buffer, 0, buffer.size)
                } catch (error: ErrnoException) {
                    when (error.errno) {
                        OsConstants.EINTR -> continue
                        OsConstants.EAGAIN -> return true
                        else -> {
                            removePeer(peer)
                            return true
                        }
                    }
                }
            if (!gate.isOpen) return false
            live = sendToWorker(peer, length)
        }
        return gate.isOpen
    }

    private fun sendToWorker(
        peer: Peer,
        length: Int,
    ): Boolean =
        gate.run {
            val frame = UdpFrame.encode(peer.address, peer.port, buffer, length)
            var sent = true
            send@ while (true) {
                try {
                    Os.write(hostEnd, frame, 0, frame.size)
                    break@send
                } catch (error: ErrnoException) {
                    when (error.errno) {
                        OsConstants.EINTR -> continue@send
                        OsConstants.EAGAIN -> break@send
                        else -> {
                            sent = false
                            break@send
                        }
                    }
                }
            }
            sent
        } ?: false

    private fun closeAll() {
        peers.values.forEach { runCatching { Os.close(it.fd) } }
        peers.clear()
        runCatching { Os.close(hostEnd) }
    }

    private companion object {
        const val MAX_PEERS = 16
        const val POLL_TIMEOUT_MS = 1_000
    }
}
