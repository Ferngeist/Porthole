package io.github.mthli.appine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val WORKER_DEATH_TIMEOUT_SECONDS = 10L
internal const val WORKER_DEATH_TIMEOUT_MS = WORKER_DEATH_TIMEOUT_SECONDS * 1_000L
private const val WORKER_DISCONNECTED = "Workspace worker disconnected"

/** Binder transport and request correlation for one isolated worker generation. */
internal class MachineTransport(
    private val context: Context,
) {
    internal val generation: String =
        "workspace_" + UUID.randomUUID().toString().replace('-', '_')
    internal var onLost: () -> Unit = {}

    private val connected = CompletableFuture<IBinder>()
    private val identified = CompletableFuture<Int>()
    private val requests = MachineRequests<Bundle>(generation) { uid }
    private val dead = CountDownLatch(1)
    private val death =
        IBinder.DeathRecipient {
            dead.countDown()
            failPending()
            onLost()
        }
    private val replies =
        Messenger(
            Handler(Looper.getMainLooper()) { reply ->
                handleReply(reply)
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

    @Volatile
    var uid = -1
        private set

    @Volatile
    private var worker: IBinder? = null
    private var binding = false
    private val sendLock = ReentrantLock()

    @Volatile
    private var stopped = false

    val remote: IBinder? get() = worker
    val deathConfirmed: Boolean get() = dead.count == 0L || worker?.isBinderAlive == false
    val deathObserved: Boolean get() = worker == null || dead.count == 0L

    fun open() {
        val bound =
            context.bindIsolatedService(
                Intent(context, AppineWorkerService::class.java).setAction(generation),
                Context.BIND_AUTO_CREATE,
                generation,
                context.mainExecutor,
                connection,
            )
        binding = true
        check(bound) { "Cannot bind isolated workspace worker" }
        val remote = connected.get(WORKER_DEATH_TIMEOUT_SECONDS, SECONDS)
        remote.linkToDeath(death, 0)
        worker = remote
        send(MachineProtocol.IDENTIFY, Bundle())
        uid = identified.get(WORKER_DEATH_TIMEOUT_SECONDS, SECONDS)
    }

    fun request(
        code: Int,
        extras: Bundle,
        timeoutMs: Long,
    ): Bundle =
        requests.request(code, timeoutMs) { id ->
            extras.putLong("request", id)
            send(code, extras)
        }

    fun send(
        code: Int,
        extras: Bundle = Bundle(),
    ) {
        sendTo(checkNotNull(worker), code, extras)
    }

    fun invalidate() {
        stopped = true
        failPending()
    }

    /** Waits for an already admitted send; call off registry and jobs locks before termination. */
    fun drain() {
        sendLock.withLock {
            check(stopped) { "Sends must be stopped before draining" }
        }
    }

    /** Reports whether any admitted send has drained without waiting for it. */
    fun drained(): Boolean {
        if (!sendLock.tryLock()) return false
        try {
            check(stopped) { "Sends must be stopped before draining" }
            return true
        } finally {
            sendLock.unlock()
        }
    }

    fun terminateSafely() {
        val remote = worker
        if (remote != null && dead.count != 0L && remote.isBinderAlive) {
            try {
                sendTo(remote, MachineProtocol.TERMINATE, Bundle(), force = true)
            } catch (_: IOException) {
                // Wait for death.
            }
        }
    }

    fun unbind() {
        if (!binding) return
        context.unbindService(connection)
        binding = false
    }

    fun awaitDeathConfirmed() {
        if (worker == null) return
        check(dead.await(WORKER_DEATH_TIMEOUT_MS, MILLISECONDS)) {
            "Workspace worker death was not confirmed"
        }
    }

    fun unlinkDeath() {
        worker?.unlinkToDeath(death, 0)
    }

    private fun handleReply(reply: Message) {
        val data = reply.data
        val replyGeneration = data.getString("generation")
        if (reply.what == MachineProtocol.IDENTIFY) {
            if (replyGeneration == generation &&
                reply.sendingUid > 0 &&
                reply.sendingUid != Process.myUid()
            ) {
                identified.complete(reply.sendingUid)
            }
        } else {
            requests.complete(replyGeneration, reply.sendingUid, reply.what, data.getLong("request", -1), data)
        }
    }

    private fun rejectStopped() {
        if (stopped) throw IOException(WORKER_DISCONNECTED)
    }

    private fun sendTo(
        remote: IBinder,
        code: Int,
        extras: Bundle,
        force: Boolean = false,
    ) {
        if (!force) rejectStopped()
        sendLock.withLock {
            if (!force) rejectStopped()
            try {
                Messenger(remote).send(
                    Message.obtain().apply {
                        what = code
                        replyTo = replies
                        data =
                            Bundle(extras).apply {
                                putString("generation", generation)
                            }
                    },
                )
            } catch (error: RemoteException) {
                throw IOException(WORKER_DISCONNECTED, error)
            }
        }
    }

    private fun failPending() {
        val error = IOException(WORKER_DISCONNECTED)
        requests.disconnect(error)
        connected.completeExceptionally(error)
        identified.completeExceptionally(error)
    }
}
