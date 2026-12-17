package io.github.mthli.appine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.OsConstants
import io.github.mthli.appine.AppineWorkerService.Companion.COMMIT_NOTE
import io.github.mthli.appine.AppineWorkerService.Companion.DIAGNOSE
import io.github.mthli.appine.AppineWorkerService.Companion.IDENTIFY
import io.github.mthli.appine.AppineWorkerService.Companion.TERMINATE
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val WORKER_DEATH_TIMEOUT_SECONDS = 10L
private const val WORKER_REPLY_TIMEOUT_SECONDS = 60L
private const val WORKER_INIT_TIMEOUT_MS = 8000L
private const val WORKER_REQUEST_TIMEOUT_MS = 1000L

/** The worker a workspace's jobs step through: the workspace's own, or its running service's. */
internal interface JobWorker : Closeable {
    val deathConfirmed: Boolean
    val uid: Int

    fun openJobsIfNeeded(memoryLimit: Long)

    fun stepJob(
        id: String,
        offset: Long,
        stop: Boolean,
        argv: Array<String>?,
        cwd: String,
        memoryLimit: Long = 0,
    ): Bundle

    fun forgetJob(id: String)

    /** Ends the guest's open host sockets; the host refuses new ones once the workspace's switch is off. */
    fun networkOff()

    /** Whether the machine has a guest listener on loopback [port]. */
    fun listening(port: Int): Boolean

    /** Relays [descriptor] to the guest's loopback [port]; false when the machine refuses it. */
    fun bridge(
        port: Int,
        descriptor: ParcelFileDescriptor,
    ): Boolean
}

/** Host-owned generation. Store reuse requires confirmed worker and broker exit. */
internal class WorkspaceWorker private constructor(
    private val context: Context,
    private val store: File,
) : JobWorker {
    // Legacy stores already use unique, immutable directories. Do not change their on-disk layout.
    private val workspaceId = UUID.nameUUIDFromBytes(store.path.toByteArray(Charsets.UTF_8))
    internal val generation = "${workspaceId}_${UUID.randomUUID()}".replace('-', '_')
    private val connected = CompletableFuture<IBinder>()
    private val identified = CompletableFuture<Int>()
    private val result = CompletableFuture<Bundle>()

    private data class Request(
        val code: Int,
        val id: Long,
        val reply: CompletableFuture<Bundle>,
    )

    @Volatile private var pending: Request? = null
    private var nextRequest = 0L
    private val dead = CountDownLatch(1)
    private val death =
        IBinder.DeathRecipient {
            dead.countDown()
            failPending()
            broker?.revoke()
            network?.revoke()
        }
    private var binding = false

    @Volatile private var worker: IBinder? = null

    @Volatile private var broker: WorkspaceNative.Broker? = null

    @Volatile private var network: NetworkBroker? = null

    @Volatile private var jobsReady = false

    @Volatile private var closing = false
    private var closed = false

    @Volatile private var action = 0

    @Volatile override var uid = -1
        private set

    private val replies =
        Messenger(
            Handler(Looper.getMainLooper()) { reply ->
                if (reply.data.getString("generation") == generation) {
                    if (reply.what == IDENTIFY && reply.sendingUid > 0 && reply.sendingUid != Process.myUid()) {
                        identified.complete(reply.sendingUid)
                    } else if (reply.sendingUid == uid) {
                        val request = pending
                        if (request != null &&
                            reply.what == request.code &&
                            reply.data.getLong("request") == request.id
                        ) {
                            request.reply.complete(reply.data)
                        } else if (reply.what == action && reply.data.getLong("request") == 0L) {
                            result.complete(reply.data)
                        }
                    }
                }
                true
            },
        )
    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                service: IBinder,
            ) {
                connected.complete(service)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                failPending()
            }

            override fun onBindingDied(name: ComponentName) {
                failPending()
            }

            override fun onNullBinding(name: ComponentName) {
                failPending()
            }
        }

    private fun failPending() {
        val error = IOException("Alpine worker disconnected")
        connected.completeExceptionally(error)
        identified.completeExceptionally(error)
        result.completeExceptionally(error)
        pending?.reply?.completeExceptionally(error)
    }

    private fun bind() {
        val bound =
            context.bindIsolatedService(
                Intent(context, AppineWorkerService::class.java).setAction(generation),
                Context.BIND_AUTO_CREATE,
                generation,
                context.mainExecutor,
                connection,
            )
        binding = true
        check(bound) { "Cannot bind isolated Alpine worker" }
        val remote = connected.get(10, SECONDS)
        remote.linkToDeath(death, 0)
        worker = remote
        send(remote, IDENTIFY)
        uid = identified.get(WORKER_DEATH_TIMEOUT_SECONDS, SECONDS)
    }

    @Synchronized
    private fun run(code: Int): Bundle {
        check(!closing && action == 0) { "Alpine worker can only perform one operation" }
        val remote = checkNotNull(worker)
        val storage = WorkspaceNative.Broker(store.path, remote, uid)
        broker = storage
        action = code
        send(remote, code, storage.endpoint)
        return result.get(WORKER_REPLY_TIMEOUT_SECONDS, SECONDS).also { reply ->
            reply.getString("error")?.let { throw IOException(it) }
        }
    }

    fun diagnose(): Diagnostic {
        val reply = run(DIAGNOSE)
        val errno = reply.getInt("privatePathErrno", -1)
        check(errno == OsConstants.EACCES || errno == OsConstants.EPERM || errno == OsConstants.ENOENT) {
            "Alpine worker did not confirm private storage denial (errno $errno)"
        }
        return Diagnostic(requireNotNull(reply.getString("output")), errno)
    }

    fun commitNote() {
        run(COMMIT_NOTE)
    }

    override val deathConfirmed: Boolean
        get() = dead.count == 0L || worker?.isBinderAlive == false

    @Synchronized
    override fun openJobsIfNeeded(memoryLimit: Long) {
        check(!closing && action == 0)
        if (jobsReady) return
        val remote = checkNotNull(worker)
        val storage = broker ?: WorkspaceNative.Broker(store.path, remote, uid).also { broker = it }
        val internet = NetworkBroker(context, remote, uid) { WorkspaceNetworkSwitch(context).enabled(store.name) }
        network = internet
        jobRequest(
            WorkerJobProtocol.INIT,
            Bundle().apply {
                putBinder("store", storage.endpoint)
                putBinder("network", internet.endpoint)
                putLong("memoryLimit", memoryLimit)
            },
            WORKER_INIT_TIMEOUT_MS,
        )
        jobsReady = true
    }

    @Synchronized
    override fun stepJob(
        id: String,
        offset: Long,
        stop: Boolean,
        argv: Array<String>?,
        cwd: String,
        memoryLimit: Long,
    ): Bundle {
        check(jobsReady && !closing)
        return jobRequest(
            WorkerJobProtocol.STEP,
            Bundle().apply {
                putString("job", id)
                putLong("offset", offset)
                putBoolean("stop", stop)
                if (argv != null) {
                    putStringArray("argv", argv)
                    putString("cwd", cwd)
                }
                if (memoryLimit > 0) putLong("memoryLimit", memoryLimit)
            },
            WORKER_REQUEST_TIMEOUT_MS,
        )
    }

    @Synchronized
    override fun forgetJob(id: String) {
        send(checkNotNull(worker), WorkerJobProtocol.FORGET, extras = Bundle().apply { putString("job", id) })
    }

    override fun networkOff() {
        val remote = worker ?: return
        if (jobsReady && !closing) send(remote, WorkerJobProtocol.NETWORK_OFF)
    }

    @Synchronized
    override fun listening(port: Int): Boolean {
        check(jobsReady && !closing)
        return jobRequest(
            WorkerJobProtocol.LISTENING,
            Bundle().apply { putInt("port", port) },
            WORKER_REQUEST_TIMEOUT_MS,
        ).getBoolean("listening")
    }

    @Synchronized
    override fun bridge(
        port: Int,
        descriptor: ParcelFileDescriptor,
    ): Boolean {
        check(jobsReady && !closing)
        return jobRequest(
            WorkerJobProtocol.BRIDGE,
            Bundle().apply {
                putInt("port", port)
                putParcelable("fd", descriptor)
            },
            WORKER_REQUEST_TIMEOUT_MS,
        ).getBoolean("bridged")
    }

    private fun jobRequest(
        code: Int,
        extras: Bundle,
        timeoutMs: Long,
    ): Bundle {
        val request = Request(code, ++nextRequest, CompletableFuture())
        pending = request
        try {
            extras.putLong("request", request.id)
            send(checkNotNull(worker), code, extras = extras)
            return request.reply.get(timeoutMs, MILLISECONDS)
        } finally {
            pending = null
        }
    }

    internal data class Diagnostic(
        val output: String,
        val privatePathErrno: Int,
    )

    private fun send(
        remote: IBinder,
        code: Int,
        storage: IBinder? = null,
        extras: Bundle = Bundle(),
    ) {
        Messenger(remote).send(
            Message.obtain().apply {
                what = code
                replyTo = replies
                data =
                    extras.apply {
                        putString("generation", generation)
                        if (storage != null) putBinder("store", storage)
                    }
            },
        )
    }

    override fun close() {
        closing = true
        // The in-flight file call holds the store lock; wake it before waiting for that lock.
        broker?.revoke()
        network?.revoke()
        gate(store).withLock { shutdown() }
    }

    @Synchronized
    private fun shutdown() {
        if (closed) return
        closing = true
        val storage = broker
        storage?.revoke()
        network?.revoke()
        val remote = worker
        try {
            if (remote != null && dead.count != 0L && remote.isBinderAlive) {
                try {
                    send(remote, TERMINATE)
                } catch (_: DeadObjectException) {
                    // Wait for death.
                }
            }
        } finally {
            if (binding) {
                context.unbindService(connection)
                binding = false
            }
        }
        if (remote !=
            null
        ) {
            check(dead.await(WORKER_DEATH_TIMEOUT_SECONDS, SECONDS)) { "Alpine worker death was not confirmed" }
        }
        storage?.join()
        remote?.unlinkToDeath(death, 0)
        closed = true
        active.remove(store, this)
        storage?.checkFailure()
    }

    companion object {
        private val active = ConcurrentHashMap<File, WorkspaceWorker>()
        private val locks = Array(64) { ReentrantLock() }

        private fun gate(store: File): ReentrantLock = locks[store.hashCode() and (locks.size - 1)]

        fun <T> withStore(
            store: File,
            wait: Boolean = true,
            block: (WorkspaceNative.Broker?) -> T,
        ): T {
            val canonical = store.canonicalFile
            val lock = gate(canonical)
            if (wait) lock.lock() else check(lock.tryLock()) { "Workspace store is busy" }
            try {
                val owner = active[canonical]
                val broker =
                    owner?.let {
                        check(it.jobsReady && !it.closing && !it.deathConfirmed) { "Workspace store is busy" }
                        checkNotNull(it.broker)
                    }
                return block(broker)
            } finally {
                lock.unlock()
            }
        }

        /** Runs [block] while no workspace worker holds [store]; a service worker binds inside it. */
        fun <T> whileIdle(
            store: File,
            block: () -> T,
        ): T {
            val canonical = store.canonicalFile
            return gate(canonical).withLock {
                check(active[canonical] == null) { "The workspace has running jobs. Stop them and retry." }
                block()
            }
        }

        fun assertIdle(store: File) {
            val current = active[store.canonicalFile] ?: return
            check(current.closing) { "Workspace has an active Alpine worker" }
            current.close() // Retry any previously unconfirmed teardown before reusing the store.
        }

        fun bind(
            context: Context,
            store: File,
        ): WorkspaceWorker {
            check(Looper.myLooper() != Looper.getMainLooper()) { "Cannot bind Alpine on the main thread" }
            val session = WorkspaceWorker(context.applicationContext, store.canonicalFile)
            gate(session.store).withLock {
                check(active.putIfAbsent(session.store, session) == null) { "Workspace already has an Alpine worker" }
            }
            // Close the session for any bind failure, preserving the original failure and any
            // cleanup failure on the same throwable.
            @Suppress("TooGenericExceptionCaught")
            try {
                session.bind()
                return session
            } catch (error: Exception) {
                try {
                    session.close()
                } catch (cleanup: Exception) {
                    error.addSuppressed(cleanup)
                }
                throw error
            }
        }
    }
}
