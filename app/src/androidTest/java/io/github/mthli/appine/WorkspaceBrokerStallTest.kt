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
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class WorkspaceBrokerStallTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val workspace = LocalWorkspace(context)

    @Test
    fun stalledHostLaneRejectsAdmissionImmediatelyAndRevokeUnblocksBeforeWorkerDeath() {
        val name = "stall-" + UUID.randomUUID().toString().take(8)
        val note = "host lane cancellation keeps saved bytes\n"
        check(workspace.create(name))
        val store = workspace.existing(name)
        NativeStore.writeFile(store.path, NOTE_PATH, note.toByteArray(), 384, true)
        var fixture: Fixture? = null
        var broker: WorkspaceNative.Broker? = null
        var holder: Thread? = null
        try {
            val bound = Fixture.bind(context)
            fixture = bound
            val storage = WorkspaceNative.Broker(store.path, bound.remote, bound.uid)
            broker = storage
            val frame = byteArrayOf(0) // Nothing polls the host lane: no INIT, no guest kernel.
            val entered = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            holder =
                Thread({
                    try {
                        Machines.withStore(store, wait = true) {
                            entered.countDown()
                            WorkspaceNative.fileCommand(store, storage, frame)
                        }
                    } catch (error: Throwable) {
                        failure.set(error)
                    } finally {
                        finished.countDown()
                    }
                }, "stalled-file-lane").apply { start() }
            assertTrue("store admission was not entered", entered.await(5, SECONDS))
            // A single bounded wait proves the real native host lane is waiting for a poll.
            assertFalse("host lane returned without a guest poll", finished.await(250, MILLISECONDS))

            val busyStart = SystemClock.elapsedRealtime()
            assertThrows(IllegalStateException::class.java) {
                Machines.withStore(store, wait = false) { error("busy admission ran") }
            }
            val busyDelay = SystemClock.elapsedRealtime() - busyStart
            assertTrue("busy admission waited $busyDelay ms", busyDelay < 1_000)

            val openStart = SystemClock.elapsedRealtime()
            workspace.open(name)
            val openDelay = SystemClock.elapsedRealtime() - openStart
            assertTrue("opening workspace waited $openDelay ms on the stalled lane", openDelay < 1_000)

            assertTrue("fixture exceeded the native host-file fallback", finished.count > 0)

            val revokeStart = SystemClock.elapsedRealtime()
            storage.revoke()
            assertTrue("revoke did not cancel the stalled lane", finished.await(1, SECONDS))
            val revokeDelay = SystemClock.elapsedRealtime() - revokeStart
            assertTrue("revoke cancellation took $revokeDelay ms", revokeDelay < 1_000)
            assertTrue("cancelled lane did not fail closed: ${failure.get()}", failure.get() is IOException)
            assertTrue("revoke killed the worker before death confirmation", bound.remote.isBinderAlive)
            assertEquals("revoke reported worker death", 1L, bound.died.count)
            assertThrows(IllegalStateException::class.java) { storage.join() }

            val stoppedStart = SystemClock.elapsedRealtime()
            assertThrows(IOException::class.java) { WorkspaceNative.fileCommand(store, storage, frame) }
            val stoppedDelay = SystemClock.elapsedRealtime() - stoppedStart
            assertTrue("stopped lane was delayed $stoppedDelay ms", stoppedDelay < 1_000)

            bound.kill()
            assertTrue("worker death was not confirmed", bound.died.await(10, SECONDS))
            assertFalse(bound.remote.isBinderAlive)
            storage.join()
            storage.checkFailure()
            assertEquals(note, NativeStore.readFile(store.path, NOTE_PATH)?.toString(Charsets.UTF_8))
            Machines.bind(context, store).use { machine ->
                assertTrue(machine.assertGuestWorks().isNotBlank())
            }
        } finally {
            broker?.revoke()
            holder?.join(5_000)
            fixture?.let { current ->
                current.kill()
                if (current.died.await(10, SECONDS)) {
                    broker?.join()
                }
            }
            Machines.assertIdle(store)
            check(store.deleteRecursively())
        }
    }

    private companion object {
        const val NOTE_PATH = "/root/workspace-note.txt"
    }

    /** A real isolated AppineWorkerService connection with no workspace machine started. */
    private class Fixture private constructor(
        private val context: Context,
        private val generation: String,
        val remote: IBinder,
        private val connection: ServiceConnection,
        private val replies: Messenger,
    ) : AutoCloseable {
        val died = CountDownLatch(1)

        @Volatile private var binding = true
        var uid = -1

        init {
            try {
                remote.linkToDeath({ died.countDown() }, 0)
            } catch (_: DeadObjectException) {
                died.countDown()
            }
        }

        fun kill() {
            if (binding && remote.isBinderAlive) {
                try {
                    Messenger(remote).send(
                        Message.obtain(null, AppineWorkerService.TERMINATE).apply {
                            replyTo = replies
                            data = Bundle().apply { putString("generation", generation) }
                        },
                    )
                } catch (_: Exception) {
                    // Unbind below still ends the isolated process.
                }
            }
            close()
        }

        override fun close() {
            if (binding) {
                binding = false
                context.unbindService(connection)
            }
        }

        companion object {
            fun bind(context: Context): Fixture {
                val generation = "stall_${UUID.randomUUID().toString().replace('-', '_')}"
                val boundService = AtomicReference<IBinder>()
                val connected = CountDownLatch(1)
                val identified = CompletableFuture<Int>()
                val replies =
                    Messenger(
                        Handler(Looper.getMainLooper()) { reply ->
                            if (reply.what == AppineWorkerService.IDENTIFY && reply.sendingUid > 0) {
                                identified.complete(reply.sendingUid)
                            }
                            true
                        },
                    )
                val connection =
                    object : ServiceConnection {
                        override fun onServiceConnected(
                            name: ComponentName,
                            service: IBinder,
                        ) {
                            boundService.set(service)
                            connected.countDown()
                        }

                        override fun onServiceDisconnected(name: ComponentName) = connected.countDown()

                        override fun onBindingDied(name: ComponentName) = connected.countDown()

                        override fun onNullBinding(name: ComponentName) = connected.countDown()
                    }
                val bound =
                    context.bindIsolatedService(
                        Intent(context, AppineWorkerService::class.java).setAction(generation),
                        Context.BIND_AUTO_CREATE,
                        generation,
                        context.mainExecutor,
                        connection,
                    )
                check(bound) { "Cannot bind an isolated worker fixture" }
                check(connected.await(10, SECONDS)) { "Isolated worker fixture did not connect" }
                val remote = checkNotNull(boundService.get()) { "Isolated worker fixture binding failed" }
                val fixture = Fixture(context, generation, remote, connection, replies)
                Messenger(remote).send(
                    Message.obtain(null, AppineWorkerService.IDENTIFY).apply {
                        replyTo = replies
                        data = Bundle().apply { putString("generation", generation) }
                    },
                )
                fixture.uid = identified.get(10, SECONDS)
                return fixture
            }
        }
    }
}
