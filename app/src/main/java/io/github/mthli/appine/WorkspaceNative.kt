package io.github.mthli.appine

import android.os.Binder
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
     * [memoryLimit] in bytes caps the worker's anonymous memory; 0 keeps the kernel default. With a
     * [network] the guest may reach the internet through the host; without one its sockets stay private.
     */
    @JvmStatic external fun start(
        transport: Client,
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
    )

    @JvmStatic private external fun relay(
        socketFd: Int,
        data: ByteArray,
        fd: Int,
    ): Reply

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

    class Reply(
        @JvmField val data: ByteArray,
        @JvmField val fd: Int,
    )

    class Client(
        private val endpoint: IBinder,
    ) {
        @Synchronized
        fun exchange(
            data: ByteArray,
            fd: Int,
        ): Reply {
            require(data.size in 1..MAX_FRAME)
            val request = Parcel.obtain()
            val response = Parcel.obtain()
            try {
                request.writeInterfaceToken(DESCRIPTOR)
                request.writeByteArray(data)
                (if (fd >= 0) ParcelFileDescriptor.fromFd(fd) else null).use {
                    request.writeTypedObject(it, 0)
                }
                check(endpoint.transact(IBinder.FIRST_CALL_TRANSACTION, request, response, 0))
                response.readException()
                return Reply(
                    readFrame(response),
                    response.readTypedObject(ParcelFileDescriptor.CREATOR)?.use { it.detachFd() } ?: -1,
                )
            } finally {
                response.recycle()
                request.recycle()
            }
        }
    }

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

    /** The socket pair and store path never leave the host. */
    class Broker(
        store: String,
        private val worker: IBinder,
        private val uid: Int,
    ) {
        private val accepting = AtomicBoolean(true)
        private val sockets = ParcelFileDescriptor.createSocketPair()
        private val hostSockets = ParcelFileDescriptor.createSocketPair()
        private val hostPeer = hostSockets[1]
        private val peer = sockets[1]

        @Volatile
        private var socketClosed = false
        private val endpointLock = ReentrantLock()
        private val commandLock = ReentrantLock()

        @Volatile private var hostStopped = false

        @Volatile private var failure: IOException? = null
        private val server =
            thread(name = "porthole-store") {
                sockets[0].use { guest ->
                    hostSockets[0].use { host ->
                        try {
                            serveFiles(store, guest.fd, host.fd)
                        } catch (error: IOException) {
                            failure = error
                        }
                    }
                }
            }

        val endpoint: IBinder =
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean =
                    endpointLock.withLock {
                        if (code != IBinder.FIRST_CALL_TRANSACTION || reply == null) {
                            return@withLock super.onTransact(code, data, reply, flags)
                        }
                        if (!accepting.get() || Binder.getCallingUid() != uid || !worker.isBinderAlive) {
                            throw SecurityException("Not the live workspace worker")
                        }
                        data.enforceInterface(DESCRIPTOR)
                        val bytes = readFrame(data)
                        val result =
                            data.readTypedObject(ParcelFileDescriptor.CREATOR).use {
                                require(data.dataAvail() == 0) { "Unexpected workspace request data" }
                                try {
                                    relay(peer.fd, bytes, it?.fd ?: -1)
                                } catch (error: IOException) {
                                    revoke()
                                    throw IllegalStateException("Workspace storage relay failed", error)
                                }
                            }
                        (if (result.fd >= 0) ParcelFileDescriptor.adoptFd(result.fd) else null).use {
                            check(result.data.size <= MAX_FRAME)
                            reply.writeNoException()
                            reply.writeByteArray(result.data)
                            reply.writeTypedObject(it, 0)
                        }
                        true
                    }
            }

        fun revoke() {
            accepting.set(false)
            stopHostCalls()
        }

        private fun stopHostCalls() =
            synchronized(hostPeer) {
                if (!hostStopped) {
                    // Wake the duplicated JNI descriptor without closing it or releasing guest mappings.
                    try {
                        Os.shutdown(hostPeer.fileDescriptor, OsConstants.SHUT_RDWR)
                    } catch (error: ErrnoException) {
                        if (error.errno != OsConstants.ENOTCONN) throw error
                    }
                    hostStopped = true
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

        /** Closes sockets without waiting for relays and reports whether the server thread exited. */
        fun joinReady(): Boolean {
            check(!worker.isBinderAlive)
            return closeSockets(blocking = false) && !server.isAlive
        }

        private fun closeSockets(blocking: Boolean): Boolean {
            if (socketClosed) return true
            // Wake a relay before acquiring its monitor, but only after the worker has died.
            try {
                Os.shutdown(peer.fileDescriptor, OsConstants.SHUT_RDWR)
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.ENOTCONN) throw error
            }
            if (!lockSockets(blocking)) return false
            try {
                if (!socketClosed) {
                    peer.close()
                    synchronized(hostPeer) { hostPeer.close() }
                    socketClosed = true
                }
                return true
            } finally {
                commandLock.unlock()
                endpointLock.unlock()
            }
        }

        private fun lockSockets(blocking: Boolean): Boolean {
            if (blocking) {
                endpointLock.lock()
                commandLock.lock()
                return true
            }
            if (!endpointLock.tryLock()) return false
            if (!commandLock.tryLock()) {
                endpointLock.unlock()
                return false
            }
            return true
        }

        fun checkFailure() {
            failure?.let { throw IOException("Workspace storage failed", it) }
        }
    }

    private fun readFrame(parcel: Parcel): ByteArray {
        val position = parcel.dataPosition()
        val size = parcel.readInt()
        require(size in 1..MAX_FRAME && size <= parcel.dataAvail()) { "Invalid workspace frame length" }
        parcel.setDataPosition(position)
        return requireNotNull(parcel.createByteArray())
    }

    private const val DESCRIPTOR = "com.tamimarafat.porthole.private.WorkspaceStore"

    // Keep in sync with broker_wire.rs.
    private const val MAX_FRAME = 256 * 1024
}
