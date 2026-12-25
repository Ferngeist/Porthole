package io.github.mthli.appine

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.IOException
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The host retains both middle ends so revocation can shut down either direction immediately. */
internal class WorkspaceRelay private constructor(
    private val appSide: ParcelFileDescriptor,
    private val guestSide: ParcelFileDescriptor,
) : LocalConnection {
    private val closed = AtomicBoolean()
    private val remaining = AtomicInteger(2)

    override fun start(onFinished: () -> Unit) {
        pump(appSide, guestSide, onFinished)
        pump(guestSide, appSide, onFinished)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        for (side in listOf(appSide, guestSide)) {
            runCatching { Os.shutdown(side.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { side.close() }
        }
    }

    private fun pump(
        from: ParcelFileDescriptor,
        to: ParcelFileDescriptor,
        onFinished: () -> Unit,
    ) {
        Thread(null, {
            try {
                transfer(from, to)
            } catch (_: IOException) {
                close()
            } catch (_: ErrnoException) {
                close()
            } finally {
                if (remaining.decrementAndGet() == 0) {
                    close()
                    onFinished()
                }
            }
        }, "porthole-relay", STACK_BYTES).apply {
            isDaemon = true
            start()
        }
    }

    private fun transfer(
        from: ParcelFileDescriptor,
        to: ParcelFileDescriptor,
    ) {
        val buffer = ByteArray(BUFFER_BYTES)
        while (!closed.get()) {
            val count = Os.read(from.fileDescriptor, buffer, 0, buffer.size)
            if (count == 0) {
                Os.shutdown(to.fileDescriptor, OsConstants.SHUT_WR)
                awaitHangup(from)
                close()
                return
            }
            var offset = 0
            while (offset < count) {
                val written = Os.write(to.fileDescriptor, buffer, offset, count - offset)
                if (written <= 0) throw IOException("Relay write made no progress")
                offset += written
            }
        }
    }

    /**
     * Poll for a full disconnect without treating the peer's write half-close as a hangup. The other
     * pump may close both sides first, and poll never wakes for a closed descriptor, so it re-checks.
     */
    private fun awaitHangup(side: ParcelFileDescriptor) {
        val poll = StructPollfd().apply { fd = side.fileDescriptor }
        while (!closed.get() && Os.poll(arrayOf(poll), HANGUP_POLL_MS) == 0) Unit
    }

    class Ends(
        val app: ParcelFileDescriptor,
        val guest: ParcelFileDescriptor,
        val relay: WorkspaceRelay,
    )

    companion object {
        private const val BUFFER_BYTES = 32 * 1024
        private const val HANGUP_POLL_MS = 1_000
        private const val STACK_BYTES = 128L * 1024

        /** Joins [client] to an open workspace [stream] and takes over both. */
        fun join(
            client: Socket,
            stream: ParcelFileDescriptor,
        ): WorkspaceRelay {
            // fromSocket duplicates the descriptor, so the socket object itself is done with.
            val side = client.use(ParcelFileDescriptor::fromSocket)
            return WorkspaceRelay(side, stream)
        }

        fun create(): Ends {
            val app = ParcelFileDescriptor.createSocketPair()
            val guest =
                try {
                    ParcelFileDescriptor.createSocketPair()
                } catch (error: IOException) {
                    app.forEach { runCatching { it.close() } }
                    throw error
                }
            return Ends(app[0], guest[0], WorkspaceRelay(app[1], guest[1]))
        }
    }
}
