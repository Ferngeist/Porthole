package io.github.mthli.appine

import android.content.Context
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val WORKER_START_TIMEOUT_MS = 30_000L
internal const val WORKER_INIT_TIMEOUT_MS = 8_000L
internal const val WORKER_REQUEST_TIMEOUT_MS = 2_000L

internal class MachineState {
    @Volatile var closing = false

    @Volatile var closed = false
}

/**
 * Host-owned bridge to one isolated worker. The guest store is served by [WorkspaceNative.Broker]
 * from this process, so the worker never gets an Android path.
 */
internal class Machine private constructor(
    context: Context,
    val store: File,
) : Closeable {
    data class Diagnostic(
        val output: String,
        val privatePathErrno: Int,
    )

    private val state = MachineState()
    private val transport = MachineTransport(context)
    private val session = MachineSession(context, store, transport, state)
    private val shutdownLock = ReentrantLock()
    private var terminated = false
    private var terminatedAt = 0L
    internal val commands = MachineCommands(transport, session, state)

    init {
        transport.onLost = session::revoke
    }

    internal val generation: String get() = transport.generation
    val uid: Int get() = transport.uid
    val deathConfirmed: Boolean get() = transport.deathConfirmed
    internal val ready: Boolean get() = session.ready
    internal val brokerEndpoint: WorkspaceNative.Broker? get() = session.brokerEndpoint
    internal val isClosed: Boolean get() = state.closed
    internal val closing: Boolean get() = state.closing

    internal fun open() = transport.open()

    fun openJobsIfNeeded(memoryLimit: Long) = session.openJobsIfNeeded(memoryLimit)

    override fun close() {
        Machines.close(this)
    }

    internal fun closeStep(): Boolean = Machines.close(this, blocking = false)

    internal fun release() = Machines.release(this)

    internal fun releaseStep() = Machines.release(this, blocking = false)

    /** Stops future sends and revokes storage without waiting for an in-flight send or Binder close. */
    internal fun beginClose() {
        state.closing = true
        transport.invalidate()
    }

    internal fun shutdown() {
        shutdownLock.withLock { advance(blocking = true) }
    }

    /** Advances teardown without waiting on death or the broker; true once the machine is closed. */
    internal fun shutdownStep(): Boolean {
        if (state.closed) return true
        if (!shutdownLock.tryLock()) return state.closed
        try {
            return advance(blocking = false)
        } finally {
            shutdownLock.unlock()
        }
    }

    private fun advance(blocking: Boolean): Boolean {
        if (state.closed) return true
        if (!terminated && !beginTermination(blocking)) return false
        if (!readyToClose(blocking)) return false
        transport.unlinkDeath()
        state.closed = true
        session.checkBroker()
        return true
    }

    private fun beginTermination(blocking: Boolean): Boolean {
        state.closing = true
        transport.invalidate()
        session.revoke()
        if (blocking) {
            transport.drain()
        } else if (!transport.drained()) {
            return false
        }
        try {
            transport.terminateSafely()
        } finally {
            transport.unbind()
        }
        terminated = true
        terminatedAt = System.nanoTime()
        return true
    }

    private fun readyToClose(blocking: Boolean): Boolean {
        if (blocking) {
            transport.awaitDeathConfirmed()
            session.awaitBroker()
            return true
        }
        if (!transport.deathObserved) {
            if (NANOSECONDS.toMillis(System.nanoTime() - terminatedAt) >= WORKER_DEATH_TIMEOUT_MS) {
                terminated = false
            }
            return false
        }
        return session.brokerReady()
    }

    internal companion object {
        fun create(
            context: Context,
            store: File,
        ): Machine = Machine(context.applicationContext, store.canonicalFile)
    }
}
