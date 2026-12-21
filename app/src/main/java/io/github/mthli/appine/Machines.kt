package io.github.mthli.appine

import android.content.Context
import android.os.Looper
import android.os.RemoteException
import java.io.File
import java.io.IOException
import java.util.NoSuchElementException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val STORE_BUSY = "Workspace store is busy"
private const val TEARDOWN_RETRY_MS = 250L

/** One host machine per store, with reference-counted lifetime and a single per-store lock. */
internal object Machines {
    private class Entry(
        val machine: Machine,
        val exclusive: Boolean,
    ) {
        var holds = 0

        @Volatile
        var closing = false

        @Volatile
        var doomed = false

        var retryScheduled = false
    }

    private class Choice(
        val machine: Machine? = null,
        val closing: Entry? = null,
        val created: Entry? = null,
        val failure: Exception? = null,
    )

    private val registry = Any()
    private val locks = mutableMapOf<String, ReentrantLock>()
    private val gates = mutableMapOf<String, ReentrantLock>()
    private val active = ConcurrentHashMap<String, Entry>()
    private val retries =
        ScheduledThreadPoolExecutor(4) { runnable -> Thread(runnable, "porthole-teardown") }

    private fun locksFor(key: String): Pair<ReentrantLock, ReentrantLock> =
        synchronized(registry) {
            locks.getOrPut(key) { ReentrantLock() } to gates.getOrPut(key) { ReentrantLock() }
        }

    fun bind(
        context: Context,
        store: File,
    ): Machine {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Cannot bind Alpine on the main thread" }
        val canonical = store.canonicalFile.path
        val (lifecycle, gate) = locksFor(canonical)
        var entry: Entry? = null
        var failure: Exception? = null
        lifecycle.lock()
        try {
            entry =
                gate.withLock {
                    check(active[canonical] == null) { "Workspace already has an active Alpine worker" }
                    Entry(Machine.create(context, File(canonical)), exclusive = true)
                        .apply { holds = 1 }
                        .also { active[canonical] = it }
                }
            val current = entry!!
            failure = openFailure(current.machine)
            if (failure == null) return current.machine
            current.closing = true
            current.machine.beginClose()
        } finally {
            lifecycle.unlock()
        }
        throw cleanupFailedOpen(canonical, entry!!, failure!!)
    }

    fun acquire(
        context: Context,
        store: File,
    ): Machine {
        val canonical = store.canonicalFile.path
        val (lifecycle, gate) = locksFor(canonical)
        while (true) {
            val choice = lifecycle.withLock { choose(gate, canonical, context) }
            choice.failure?.let { error -> throw cleanupFailedOpen(canonical, choice.created!!, error) }
            choice.machine?.let { return it }
            val target = choice.closing ?: continue
            teardown(canonical, target)
        }
    }

    /**
     * Acquires without joining a closing reservation's teardown; null asks the job scheduler to
     * retry while the entry's existing retry owner finishes closing it.
     */
    fun acquireOrDefer(
        context: Context,
        store: File,
    ): Machine? {
        val canonical = store.canonicalFile.path
        val (lifecycle, gate) = locksFor(canonical)
        val choice = lifecycle.withLock { choose(gate, canonical, context) }
        choice.failure?.let { error -> throw cleanupFailedOpen(canonical, choice.created!!, error) }
        choice.machine?.let { return it }
        val target = choice.closing ?: return null
        scheduleRetry(canonical, target)
        return null
    }

    private fun choose(
        gate: ReentrantLock,
        canonical: String,
        context: Context,
    ): Choice {
        var choice: Choice? = null
        gate.withLock {
            val existing = active[canonical]
            choice =
                when {
                    existing == null -> {
                        val machine = Machine.create(context, File(canonical))
                        val entry = Entry(machine, exclusive = false).apply { holds = 1 }
                        active[canonical] = entry
                        Choice(created = entry)
                    }
                    existing.doomed -> error(STORE_BUSY)
                    existing.machine.closing || existing.closing -> {
                        existing.closing = true
                        existing.machine.beginClose()
                        Choice(closing = existing)
                    }
                    existing.exclusive -> error(STORE_BUSY)
                    existing.machine.deathConfirmed -> error(STORE_BUSY)
                    else -> {
                        existing.holds++
                        Choice(machine = existing.machine)
                    }
                }
        }
        val selected = choice!!
        val created = selected.created ?: return selected
        val failure = openFailure(created.machine)
        if (failure == null) return Choice(machine = created.machine)
        created.closing = true
        created.machine.beginClose()
        return Choice(created = created, failure = failure)
    }

    fun release(
        machine: Machine,
        blocking: Boolean = true,
    ) {
        val canonical = machine.store.canonicalFile.path
        val (lifecycle, gate) = locksFor(canonical)
        var entry: Entry? = null
        lifecycle.lock()
        try {
            gate.withLock {
                val current = active[canonical]?.takeIf { it.machine === machine } ?: return
                if (current.holds > 0) current.holds--
                if (current.holds > 0) return
                current.closing = true
                current.machine.beginClose()
                entry = current
            }
        } finally {
            lifecycle.unlock()
        }
        val target = entry ?: return
        teardown(canonical, target, blocking)
    }

    /** Prevents reuse and new dispatch immediately; the registered kill owns the close. */
    fun fence(machine: Machine) {
        if (machine.isClosed) return
        val canonical = machine.store.canonicalFile.path
        val gate = locksFor(canonical).second
        gate.withLock {
            val entry = active[canonical]
            if (entry?.machine === machine) entry.doomed = true
            machine.beginClose()
        }
    }

    /**
     * Closes [machine] and returns true once it is closed and its matching reservation is gone.
     * An already closed machine completes under the short store gate and identity check so
     * completed revocation does not wait behind the next Save.
     */
    fun close(
        machine: Machine,
        blocking: Boolean = true,
    ): Boolean {
        val canonical = machine.store.canonicalFile.path
        val (lifecycle, gate) = locksFor(canonical)
        if (machine.isClosed) {
            gate.withLock {
                if (active[canonical]?.machine === machine) active.remove(canonical)
            }
            return true
        }
        var entry: Entry? = null
        lifecycle.lock()
        try {
            entry =
                gate.withLock {
                    active[canonical]
                        ?.takeIf { it.machine === machine }
                        ?.also { it.closing = true }
                }
            if (!machine.isClosed) machine.beginClose()
        } finally {
            lifecycle.unlock()
        }
        val target = entry
        if (target != null) {
            teardown(canonical, target, blocking)
        } else if (!machine.isClosed) {
            if (blocking) machine.shutdown() else machine.shutdownStep()
        }
        return machine.isClosed && gate.withLock { active[canonical]?.machine !== machine }
    }

    fun <T> withStore(
        store: File,
        wait: Boolean = true,
        block: (WorkspaceNative.Broker?) -> T,
    ): T {
        val canonical = store.canonicalFile.path
        val (lifecycle, gate) = locksFor(canonical)
        if (wait) lifecycle.lock() else check(lifecycle.tryLock()) { "Workspace store is busy" }
        try {
            val entry = gate.withLock { active[canonical] }
            if (entry == null) return block(null)
            check(!entry.doomed && !entry.closing) { STORE_BUSY }
            val machine = entry.machine
            check(machine.ready) { STORE_BUSY }
            return block(checkNotNull(machine.brokerEndpoint))
        } finally {
            lifecycle.unlock()
        }
    }

    fun <T> whileIdle(
        store: File,
        block: () -> T,
    ): T {
        val canonical = store.canonicalFile.path
        val (lifecycle, gate) = locksFor(canonical)
        return lifecycle.withLock {
            gate.withLock {
                check(active[canonical] == null) { "The workspace has running jobs. Stop them and retry." }
            }
            block()
        }
    }

    fun assertIdle(store: File) {
        val canonical = store.canonicalFile.path
        val (lifecycle, gate) = locksFor(canonical)
        var entry: Entry? = null
        lifecycle.lock()
        try {
            entry =
                gate.withLock {
                    val current = active[canonical] ?: return@withLock null
                    check(current.machine.closing || current.closing || current.doomed) {
                        "Workspace has an active Alpine worker"
                    }
                    current.closing = true
                    current.machine.beginClose()
                    current
                }
        } finally {
            lifecycle.unlock()
        }
        val target = entry ?: return
        teardown(canonical, target)
    }

    private fun openFailure(machine: Machine): Exception? =
        try {
            machine.open()
            null
        } catch (error: IOException) {
            error
        } catch (error: IllegalStateException) {
            error
        } catch (error: SecurityException) {
            error
        } catch (error: RemoteException) {
            error
        } catch (error: InterruptedException) {
            error
        } catch (error: ExecutionException) {
            error
        } catch (error: TimeoutException) {
            error
        } catch (error: android.system.ErrnoException) {
            error
        }

    private fun cleanupFailedOpen(
        canonical: String,
        entry: Entry,
        error: Exception,
    ): Exception {
        try {
            teardown(canonical, entry)
        } catch (cleanup: IOException) {
            error.addSuppressed(cleanup)
        } catch (cleanup: IllegalStateException) {
            error.addSuppressed(cleanup)
        } catch (cleanup: SecurityException) {
            error.addSuppressed(cleanup)
        } catch (cleanup: IllegalArgumentException) {
            error.addSuppressed(cleanup)
        } catch (cleanup: NoSuchElementException) {
            error.addSuppressed(cleanup)
        } catch (cleanup: android.system.ErrnoException) {
            error.addSuppressed(cleanup)
        } catch (cleanup: InterruptedException) {
            error.addSuppressed(cleanup)
        } catch (cleanup: RemoteException) {
            error.addSuppressed(cleanup)
        }
        return error
    }

    /**
     * Runs shutdown off the store locks and drops only this entry's reservation once closed. A
     * failed attempt leaves one retry owner per entry until the reservation is gone.
     */
    private fun teardown(
        canonical: String,
        entry: Entry,
        blocking: Boolean = true,
    ) {
        var closed = false
        try {
            if (blocking) {
                entry.machine.shutdown()
                closed = entry.machine.isClosed
            } else {
                closed = entry.machine.shutdownStep()
            }
        } finally {
            val isClosed = entry.machine.isClosed
            val reserved =
                locksFor(canonical).second.withLock {
                    if (isClosed && active[canonical] === entry) active.remove(canonical)
                    active[canonical] === entry
                }
            if (reserved) scheduleRetry(canonical, entry)
        }
        if (blocking) check(closed) { "Workspace teardown did not close its machine" }
    }

    private fun scheduleRetry(
        canonical: String,
        entry: Entry,
    ) {
        synchronized(entry) {
            if (entry.retryScheduled) return
            entry.retryScheduled = true
        }
        val reserved = { locksFor(canonical).second.withLock { active[canonical] === entry } }
        retries.schedule(
            {
                try {
                    if (reserved()) teardown(canonical, entry, blocking = false)
                } finally {
                    val repeat = reserved()
                    synchronized(entry) { entry.retryScheduled = false }
                    if (repeat) scheduleRetry(canonical, entry)
                }
            },
            TEARDOWN_RETRY_MS,
            MILLISECONDS,
        )
    }
}
