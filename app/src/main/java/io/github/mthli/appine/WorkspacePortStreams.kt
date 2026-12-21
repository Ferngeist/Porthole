package io.github.mthli.appine

import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

/** The streams open to one workspace machine's guest ports. The machine stays up while any is open. */
internal class WorkspacePortStreams {
    private val streams = mutableSetOf<WorkspaceRelay>()
    private var ended = false

    @get:Synchronized
    val isEmpty: Boolean get() = streams.isEmpty()

    @Synchronized
    fun reserve(): WorkspaceRelay.Ends {
        if (ended) throw FileNotFoundException("The workspace's machine has ended")
        if (streams.size >= LIMIT) throw FileNotFoundException("Too many workspace streams")
        return WorkspaceRelay.create().also { streams.add(it.relay) }
    }

    /** Bridges [ends] to the guest's loopback [port] through [worker] and returns the caller's end. */
    fun connect(
        ends: WorkspaceRelay.Ends,
        worker: Machine,
        port: Int,
    ): ParcelFileDescriptor {
        var handedOff = false
        try {
            ends.guest.use { guest ->
                if (!attach(ends.relay, worker, port, guest)) throw FileNotFoundException("Nothing is listening")
            }
            synchronized(this) {
                if (ends.relay !in streams) throw FileNotFoundException("The workspace's machine has ended")
                ends.relay.start { release(ends.relay) }
                handedOff = true
            }
            return ends.app
        } finally {
            if (!handedOff) {
                release(ends.relay)
                ends.relay.close()
                runCatching { ends.app.close() }
            }
        }
    }

    private fun attach(
        relay: WorkspaceRelay,
        worker: Machine,
        port: Int,
        guest: ParcelFileDescriptor,
    ): Boolean =
        try {
            synchronized(this) { relay in streams } && worker.commands.bridge(port, guest)
        } catch (_: IllegalStateException) {
            false
        } catch (_: ExecutionException) {
            false
        } catch (_: TimeoutException) {
            false
        } catch (_: IOException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

    @Synchronized
    private fun release(relay: WorkspaceRelay) {
        streams.remove(relay)
    }

    /** Releases an unconnected reservation without starting its relays. */
    fun cancel(ends: WorkspaceRelay.Ends) {
        synchronized(this) { streams.remove(ends.relay) }
        ends.relay.close()
        runCatching { ends.guest.close() }
        runCatching { ends.app.close() }
    }

    /** Closes every stream and refuses new ones: the machine's commands or worker have ended. */
    @Synchronized
    fun closeAll() {
        ended = true
        streams.forEach { it.close() }
        streams.clear()
    }

    private companion object {
        const val LIMIT = 16
    }
}
