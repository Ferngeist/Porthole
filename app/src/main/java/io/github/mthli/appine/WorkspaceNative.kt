package io.github.mthli.appine

import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

private const val SERVER_SHUTDOWN_TIMEOUT_MS = 15_000L

internal object WorkspaceNative {
    init {
        System.loadLibrary("appine")
    }

    /**
     * [storeFd] is the worker's end of [Broker.guestSocket]. [memoryLimit] in bytes caps the worker's
     * anonymous memory; 0 keeps the kernel default. With a [network] the guest may reach the internet
     * through the host; without one its sockets stay private.
     */
    @JvmStatic external fun start(
        storeFd: Int,
        memoryLimit: Long,
        network: Network?,
    ): Long

    /** Ends the sockets the guest moved onto host descriptors; the host refuses new ones itself. */
    @JvmStatic external fun networkOff(machine: Long)

    /** Sets a running workspace's memory limit in bytes and returns its memory in use (0 if unknown). */
    @JvmStatic external fun setMemoryLimit(
        machine: Long,
        memoryLimit: Long,
    ): Long

    @JvmStatic private external fun serveFiles(
        store: String,
        socketFd: Int,
        hostFd: Int,
        lifetimeFd: Int,
    )

    @JvmStatic private external fun relayFile(
        socketFd: Int,
        data: ByteArray,
        stagedFd: Int,
    ): ByteArray

    @JvmStatic private external fun idleFile(
        store: String,
        data: ByteArray,
        stagedFd: Int,
    ): ByteArray

    fun fileCommand(
        store: java.io.File,
        broker: Broker?,
        data: ByteArray,
        stagedFd: Int = -1,
    ): ByteArray =
        if (broker == null) idleFile(store.canonicalPath, data, stagedFd) else broker.fileCommand(data, stagedFd)

    /** The errno and raw answer of one DNS query; a nonzero errno has no answer. */
    class DnsReply(
        val errno: Int,
        val answer: ByteArray?,
    )

    /** One dial answer: a descriptor (or negated errno) and the host's immutable tracking token. */
    class DialReply(
        @JvmField val fd: Int,
        @JvmField val token: Long,
    )

    /**
     * The worker's end of the network broker, called from the runtime on its own threads.
     * [dial] returns a connected stream descriptor or a datagram relay descriptor, or a negated
     * errno; [dns] carries the answer to a raw DNS query or its errno. The descriptor belongs to
     * the caller.
     */
    class Network(
        private val endpoint: IBinder,
    ) {
        fun dial(
            type: Int,
            address: ByteArray,
            port: Int,
        ): DialReply =
            transact(NetworkBroker.DIAL, {
                writeInt(type)
                writeByteArray(address)
                writeInt(port)
            }) {
                val errno = readInt()
                val token = readLong()
                val fd =
                    readTypedObject(ParcelFileDescriptor.CREATOR)?.use { it.detachFd() }
                        ?: -errno.coerceAtLeast(1)
                DialReply(fd, token)
            }

        /** The guest closed the stream with [token]: the host cuts and drops its duplicate. */
        fun closed(token: Long) {
            val request = Parcel.obtain()
            val response = Parcel.obtain()
            try {
                request.writeInterfaceToken(NetworkBroker.DESCRIPTOR)
                request.writeLong(token)
                if (!endpoint.transact(NetworkBroker.CLOSE, request, response, 0)) return
                response.readException()
            } catch (_: RemoteException) {
                // The machine is going away.
            } finally {
                response.recycle()
                request.recycle()
            }
        }

        fun dns(query: ByteArray): DnsReply =
            transact(NetworkBroker.DNS, { writeByteArray(query) }) { DnsReply(readInt(), createByteArray()) }

        private fun <T> transact(
            code: Int,
            write: Parcel.() -> Unit,
            read: Parcel.() -> T,
        ): T {
            val request = Parcel.obtain()
            val response = Parcel.obtain()
            try {
                request.writeInterfaceToken(NetworkBroker.DESCRIPTOR)
                request.write()
                check(endpoint.transact(code, request, response, 0))
                response.readException()
                return response.read()
            } finally {
                response.recycle()
                request.recycle()
            }
        }
    }

    /** Serves the store to one worker over a private socket; the store path never leaves the host. */
    class Broker(
        store: String,
        private val worker: IBinder,
    ) {
        private val accepting = AtomicBoolean(true)
        private val sockets = ParcelFileDescriptor.createSocketPair()
        private val hostSockets = ParcelFileDescriptor.createSocketPair()
        private val lifetime = ParcelFileDescriptor.createSocketPair()
        private val hostPeer = hostSockets[1]

        /** The worker's end, for that worker only: whoever holds it can use the store. */
        val guestSocket: ParcelFileDescriptor = sockets[1]

        @Volatile
        private var socketClosed = false
        private val commandLock = ReentrantLock()

        private var guestStopped = false

        @Volatile private var hostStopped = false

        @Volatile private var failure: IOException? = null
        private val server =
            thread(name = "porthole-store") {
                sockets[0].use { guest ->
                    hostSockets[0].use { host ->
                        lifetime[0].use { life ->
                            try {
                                serveFiles(store, guest.fd, host.fd, life.fd)
                            } catch (error: IOException) {
                                failure = error
                            }
                        }
                    }
                }
            }

        fun revoke() {
            accepting.set(false)
            stopGuestCalls()
            stopHostCalls()
        }

        /** The server keeps the store until [closeSockets]: the worker may still write open objects. */
        private fun stopGuestCalls() =
            synchronized(guestSocket) {
                if (!guestStopped) {
                    shutdown(guestSocket)
                    guestStopped = true
                }
            }

        private fun stopHostCalls() =
            synchronized(hostPeer) {
                if (!hostStopped) {
                    // Wake the duplicated JNI descriptor without closing it or releasing guest mappings.
                    shutdown(hostPeer)
                    hostStopped = true
                }
            }

        private fun shutdown(socket: ParcelFileDescriptor) {
            try {
                Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR)
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.ENOTCONN) throw error
            }
        }

        fun fileCommand(
            data: ByteArray,
            stagedFd: Int,
        ): ByteArray =
            commandLock.withLock {
                if (!accepting.get() || !worker.isBinderAlive || hostStopped) {
                    throw IOException("Workspace unavailable")
                }
                try {
                    relayFile(hostPeer.fd, data, stagedFd)
                } catch (error: IOException) {
                    stopHostCalls()
                    throw error
                }
            }

        fun join() {
            check(!worker.isBinderAlive)
            check(closeSockets(blocking = true))
            server.join(SERVER_SHUTDOWN_TIMEOUT_MS)
            check(!server.isAlive) { "Workspace storage did not close" }
        }

        /** Closes sockets without waiting for host calls and reports whether the server thread exited. */
        fun joinReady(): Boolean {
            check(!worker.isBinderAlive)
            return closeSockets(blocking = false) && !server.isAlive
        }

        private fun closeSockets(blocking: Boolean): Boolean {
            if (socketClosed) return true
            stopGuestCalls()
            if (blocking) {
                commandLock.lock()
            } else if (!commandLock.tryLock()) {
                return false
            }
            try {
                if (!socketClosed) {
                    guestSocket.close()
                    synchronized(hostPeer) { hostPeer.close() }
                    lifetime[1].close()
                    socketClosed = true
                }
                return true
            } finally {
                commandLock.unlock()
            }
        }

        fun checkFailure() {
            failure?.let { throw IOException("Workspace storage failed", it) }
        }
    }
}
