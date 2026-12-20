package io.github.mthli.appine

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import android.os.Process
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

class LocalWorkspaceTest {
    @Test
    fun checkAlpineBindIsExclusiveAgainstRefCountedWorkspaceJobs() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "exclusive-${UUID.randomUUID().toString().take(8)}"
        val store = File(File(context.noBackupFilesDir, "workspaces"), name)
        try {
            assertTrue(LocalWorkspace(context).create(name))
            Machines.bind(context, store).use { check ->
                val busy = assertThrows(IllegalStateException::class.java) { Machines.acquire(context, store) }
                assertTrue(busy.message.orEmpty().contains("busy"))
                val report = check.commands.diagnose()
                assertTrue(report.output.isNotBlank())
            }
            val first = Machines.acquire(context, store)
            val shared = Machines.acquire(context, store)
            assertSame(first, shared)
            first.release()
            val report = first.commands.diagnose()
            assertTrue(report.output.isNotBlank())
            shared.release()
            Machines.assertIdle(store)
        } finally {
            Machines.assertIdle(store)
            check(store.deleteRecursively())
        }
    }

    @Test
    fun fencedMachineIsNeverReusedAndItsCloseLeavesTheFreshMachineAlive() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "fenced-${UUID.randomUUID().toString().take(8)}"
        val store = File(File(context.noBackupFilesDir, "workspaces"), name)
        var old: Machine? = null
        var fresh: Machine? = null
        try {
            assertTrue(LocalWorkspace(context).create(name))
            old = Machines.acquire(context, store)
            old.openJobsIfNeeded(0)
            val oldReport = old.commands.diagnose()
            assertTrue(oldReport.output.isNotBlank())
            Machines.fence(old)
            assertStoreBusy(context, store)
            old.close()
            assertTrue(old.isClosed)
            fresh = Machines.acquire(context, store)
            assertNotSame(old, fresh)
            assertNotEquals(old.generation, fresh.generation)
            assertFalse(fresh.isClosed)
            val freshReport = fresh.commands.diagnose()
            assertTrue(freshReport.output.isNotBlank())
            old.close()
            old.release()
            Machines.fence(old)
            assertFalse(fresh.isClosed)
            Machines.withStore(store) { broker -> assertNotNull(broker) }
            val shared = Machines.acquire(context, store)
            assertSame(fresh, shared)
            shared.release()
            assertFalse(fresh.isClosed)
            assertTrue(
                fresh
                    .commands
                    .diagnose()
                    .output
                    .isNotBlank(),
            )
        } finally {
            runCatching { old?.close() }
            runCatching { fresh?.release() }
            runCatching { Machines.assertIdle(store) }
            check(store.deleteRecursively())
        }
    }

    @Test
    fun fenceReturnsDuringBlockedSendAndTeardownDrainsBeforeTerminate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "fence-send-${UUID.randomUUID().toString().take(8)}"
        val store = File(File(context.noBackupFilesDir, "workspaces"), name)
        var old: Machine? = null
        var transport: MachineTransport? = null
        var replies: Messenger? = null
        var realWorker: IBinder? = null
        var inFlight: Thread? = null
        var closeThread: Thread? = null
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeDone = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val sent = CopyOnWriteArrayList<Message>()
        val parseFailure = AtomicReference<Throwable?>()
        val closeFailure = AtomicReference<Throwable?>()
        val fake =
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    val message =
                        runCatching { readWorkerMessage(data) }.getOrElse {
                            parseFailure.compareAndSet(null, it)
                            return true
                        }
                    sent.add(message)
                    when (message.what) {
                        MachineProtocol.FORGET -> {
                            val id = message.data?.getString("id")
                            if (id == "in-flight") {
                                events.add("forget-start")
                                entered.countDown()
                                release.await()
                                events.add("forget-finish")
                            } else {
                                events.add("forget-after-fence")
                            }
                        }
                        MachineProtocol.TERMINATE -> {
                            events.add("terminate")
                            val target = realWorker
                            val host = replies
                            if (target != null && host != null) {
                                val forward = Message.obtain(null, AppineWorkerService.TERMINATE)
                                forward.replyTo = host
                                forward.data =
                                    Bundle().apply {
                                        putString("generation", message.data?.getString("generation"))
                                    }
                                runCatching { Messenger(target).send(forward) }
                            }
                        }
                        else -> events.add("other-${message.what}")
                    }
                    return true
                }

                override fun unlinkToDeath(
                    recipient: IBinder.DeathRecipient,
                    flags: Int,
                ): Boolean = true
            }
        try {
            assertTrue(LocalWorkspace(context).create(name))
            old = Machines.acquire(context, store)
            old.openJobsIfNeeded(0)
            val machine = old
            val machineTransport = privateField(machine, "transport") as MachineTransport
            transport = machineTransport
            replies = privateField(machineTransport, "replies") as Messenger
            realWorker = privateField(machineTransport, "worker") as IBinder
            setPrivateField(machineTransport, "worker", fake)
            inFlight = Thread({ machine.commands.forgetJob("in-flight") }, "in-flight-send").apply { start() }
            assertTrue("send did not reach Binder", entered.await(5, TimeUnit.SECONDS))
            val jobs = WorkspaceJobs.get(context)
            val fence = CompletableFuture.runAsync { synchronized(jobs) { Machines.fence(machine) } }
            val fenceReturned =
                try {
                    fence.get(5, TimeUnit.SECONDS)
                    true
                } catch (_: TimeoutException) {
                    false
                }
            if (!fenceReturned) {
                release.countDown()
                runCatching { fence.get(5, TimeUnit.SECONDS) }
            }
            assertTrue("fence waited for the in-flight Binder send", fenceReturned)
            val postFailure = AtomicReference<Throwable?>()
            val postSent = AtomicBoolean()
            val postFence =
                CompletableFuture.runAsync {
                    try {
                        machineTransport.send(
                            MachineProtocol.FORGET,
                            Bundle().apply { putString("id", "after-fence") },
                        )
                        postSent.set(true)
                    } catch (error: Throwable) {
                        postFailure.set(error)
                    }
                }
            var postTimedOut = false
            try {
                postFence.get(2, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                postTimedOut = true
                release.countDown()
                postFence.get(5, TimeUnit.SECONDS)
            } finally {
                if (!postFence.isDone) release.countDown()
            }
            assertFalse("post-fence send blocked on the admitted send", postTimedOut)
            assertFalse("stopped send reached the worker", postSent.get())
            assertTrue("expected stopped send rejection", postFailure.get() is IOException)
            assertNull(parseFailure.get())
            assertEquals(listOf(MachineProtocol.FORGET), sent.map { it.what })
            assertStoreBusyWhileBlocked(context, store, release)
            closeThread =
                Thread(
                    {
                        try {
                            machine.close()
                        } catch (error: Throwable) {
                            closeFailure.set(error)
                        } finally {
                            closeDone.countDown()
                        }
                    },
                    "fenced-close",
                ).apply { start() }
            assertTrue("close did not wait in transport drain", awaitDrain(closeThread!!))
            assertTrue("close finished before the admitted send drained", closeDone.count > 0L)
            assertEquals(1, sent.size)
            assertStoreBusyWhileBlocked(context, store, release)
            release.countDown()
            inFlight!!.join(5_000)
            assertFalse("in-flight send did not finish", inFlight!!.isAlive)
            assertTrue("teardown did not finish", closeDone.await(15, TimeUnit.SECONDS))
            assertNull(closeFailure.get())
            assertNull(parseFailure.get())
            assertTrue(machine.isClosed)
            assertEquals(
                listOf(MachineProtocol.FORGET, MachineProtocol.TERMINATE),
                sent.map { it.what },
            )
            assertTrue(sent.all { it.data?.getString("generation") == machine.generation })
            assertEquals(listOf("forget-start", "forget-finish", "terminate"), events.toList())
        } finally {
            release.countDown()
            inFlight?.join(5_000)
            closeThread?.let { thread ->
                if (thread.state != Thread.State.TERMINATED) {
                    restoreWorker(transport, realWorker)
                    thread.join(15_000)
                }
                if (thread.isAlive) {
                    transport?.let(::triggerDeath)
                    thread.join(5_000)
                }
            }
            restoreWorker(transport, realWorker)
            runCatching { old?.close() }
            runCatching { Machines.assertIdle(store) }
            check(store.deleteRecursively())
        }
    }

    @Test
    fun lastSharedReleaseRetriesZeroHoldFailedTeardown() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "release-retry-${UUID.randomUUID().toString().take(8)}"
        val store = File(File(context.noBackupFilesDir, "workspaces"), name)
        var first: Machine? = null
        var shared: Machine? = null
        var transport: MachineTransport? = null
        var realWorker: IBinder? = null
        var releaseThread: Thread? = null
        var unlinked = false
        val terminated = CountDownLatch(1)
        val sent = CopyOnWriteArrayList<Message>()
        val parseFailure = AtomicReference<Throwable?>()
        val fake =
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    val message =
                        runCatching { readWorkerMessage(data) }.getOrElse {
                            parseFailure.compareAndSet(null, it)
                            return true
                        }
                    sent.add(message)
                    if (message.what == MachineProtocol.TERMINATE) terminated.countDown()
                    return true
                }

                override fun unlinkToDeath(
                    recipient: IBinder.DeathRecipient,
                    flags: Int,
                ): Boolean = true
            }
        try {
            assertTrue(LocalWorkspace(context).create(name))
            first = Machines.acquire(context, store)
            shared = Machines.acquire(context, store)
            assertSame(first, shared)
            val machine = first
            val machineTransport = privateField(machine, "transport") as MachineTransport
            transport = machineTransport
            realWorker = privateField(machineTransport, "worker") as IBinder
            unlinkWorkerDeath(machineTransport, realWorker!!)
            unlinked = true
            setPrivateField(machineTransport, "worker", fake)
            first.release()
            assertFalse(machine.isClosed)
            assertFalse(machine.closing)
            val failure = AtomicReference<Throwable?>()
            val done = CountDownLatch(1)
            releaseThread =
                Thread(
                    {
                        try {
                            shared.release()
                        } catch (error: Throwable) {
                            failure.set(error)
                        } finally {
                            done.countDown()
                        }
                    },
                    "last-release",
                ).apply { start() }
            assertTrue("TERMINATE was not sent", terminated.await(5, TimeUnit.SECONDS))
            assertFalse("release finished without worker death", done.await(100, TimeUnit.MILLISECONDS))
            assertNull(parseFailure.get())
            assertEquals(listOf(MachineProtocol.TERMINATE), sent.map { it.what })
            assertTrue(sent.all { it.data?.getString("generation") == machine.generation })
            releaseThread!!.interrupt()
            assertTrue("failed release did not return", done.await(5, TimeUnit.SECONDS))
            assertTrue(
                "expected interrupted death wait, got ${failure.get()}",
                failure.get() is InterruptedException,
            )
            assertFalse(machine.isClosed)
            assertFalse(machine.deathConfirmed)
            assertStoreBusy(context, store, expectAcquireBusy = false)
            triggerDeath(machineTransport)
            assertTrue(machine.deathConfirmed)
            shared.release()
            assertTrue(machine.isClosed)
            assertTrue(sent.isNotEmpty() && sent.all { it.what == MachineProtocol.TERMINATE })
            assertTrue(sent.all { it.data?.getString("generation") == machine.generation })
            Machines.withStore(store, wait = false) { assertNull(it) }
            Machines.assertIdle(store)
        } finally {
            releaseThread?.interrupt()
            releaseThread?.join(5_000)
            if (unlinked) transport?.let { runCatching { triggerDeath(it) } }
            restoreWorker(transport, realWorker)
            runCatching { first?.close() }
            runCatching { Machines.assertIdle(store) }
            check(store.deleteRecursively())
        }
    }

    @Test
    fun teardownKeepsStoreReservedWhenBrokerLagsDeathAndRetriesToCompletion() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "broker-lag-${UUID.randomUUID().toString().take(8)}"
        val store = File(File(context.noBackupFilesDir, "workspaces"), name)
        var machine: Machine? = null
        var transport: MachineTransport? = null
        var realWorker: IBinder? = null
        var broker: WorkspaceNative.Broker? = null
        var closeThread: Thread? = null
        val deadWorker =
            object : Binder() {
                override fun isBinderAlive(): Boolean = false

                override fun unlinkToDeath(
                    recipient: IBinder.DeathRecipient,
                    flags: Int,
                ): Boolean = true
            }
        try {
            assertTrue(LocalWorkspace(context).create(name))
            machine = Machines.acquire(context, store)
            val current = machine
            val machineTransport = privateField(current, "transport") as MachineTransport
            transport = machineTransport
            realWorker = privateField(machineTransport, "worker") as IBinder
            setPrivateField(machineTransport, "worker", deadWorker)
            val session = checkNotNull(privateField(current, "session"))
            val lagging = WorkspaceNative.Broker(store.path, deadWorker, 1000)
            broker = lagging
            setPrivateField(session, "broker", lagging)
            // Skipping socket shutdown leaves the real server thread parked, as if shutdown lagged.
            setPrivateField(lagging, "socketClosed", true)
            triggerDeath(machineTransport)
            assertTrue(current.deathConfirmed)
            val closeFailure = AtomicReference<Throwable?>()
            val closeDone = CountDownLatch(1)
            closeThread =
                Thread(
                    {
                        try {
                            current.close()
                        } catch (error: Throwable) {
                            closeFailure.set(error)
                        } finally {
                            closeDone.countDown()
                        }
                    },
                    "broker-lag-close",
                ).apply { start() }
            assertTrue("close did not wait in broker join", awaitBrokerJoin(closeThread!!))
            assertTrue("close finished while the broker server was alive", closeDone.count > 0L)
            closeThread!!.interrupt()
            assertTrue("failed close did not return", closeDone.await(5, TimeUnit.SECONDS))
            assertTrue(
                "expected interrupted broker join, got ${closeFailure.get()}",
                closeFailure.get() is InterruptedException,
            )
            assertTrue(current.deathConfirmed)
            assertFalse(current.isClosed)
            assertStoreBusy(context, store, expectAcquireBusy = false)
            setPrivateField(lagging, "socketClosed", false)
            closeThread = null
            current.close()
            assertTrue(current.isClosed)
            Machines.withStore(store, wait = false) { assertNull(it) }
            Machines.assertIdle(store)
        } finally {
            closeThread?.interrupt()
            closeThread?.join(5_000)
            broker?.let { lagging -> runCatching { setPrivateField(lagging, "socketClosed", false) } }
            restoreWorker(transport, realWorker)
            runCatching { machine?.close() }
            broker?.let { lagging -> runCatching { lagging.join() } }
            runCatching { Machines.assertIdle(store) }
            check(store.deleteRecursively())
        }
    }

    @Test
    fun alreadyClosedCloseStillReleasesItsReservation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "closed-reservation-${UUID.randomUUID().toString().take(8)}"
        val store = File(File(context.noBackupFilesDir, "workspaces"), name)
        var machine: Machine? = null
        var transport: MachineTransport? = null
        var realWorker: IBinder? = null
        val fake =
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    val message = readWorkerMessage(data)
                    if (message.what == MachineProtocol.TERMINATE) transport?.let(::triggerDeath)
                    return true
                }

                override fun unlinkToDeath(
                    recipient: IBinder.DeathRecipient,
                    flags: Int,
                ): Boolean = true
            }
        try {
            assertTrue(LocalWorkspace(context).create(name))
            machine = Machines.acquire(context, store)
            val current = machine
            val machineTransport = privateField(current, "transport") as MachineTransport
            transport = machineTransport
            realWorker = privateField(machineTransport, "worker") as IBinder
            unlinkWorkerDeath(machineTransport, realWorker!!)
            setPrivateField(machineTransport, "worker", fake)
            current.shutdown()
            assertTrue(current.isClosed)
            assertThrows(IllegalStateException::class.java) {
                Machines.withStore(store, wait = false) { error("reservation was already gone") }
            }
            current.close()
            assertTrue(current.isClosed)
            Machines.withStore(store, wait = false) { assertNull(it) }
            Machines.assertIdle(store)
        } finally {
            transport?.let { runCatching { triggerDeath(it) } }
            restoreWorker(transport, realWorker)
            runCatching { machine?.close() }
            runCatching { Machines.assertIdle(store) }
            check(store.deleteRecursively())
        }
    }

    @Test
    fun failedOpenCleanupKeepsRetryOwnerUntilReservationIsGone() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "failed-open-${UUID.randomUUID().toString().take(8)}"
        val store = File(File(context.noBackupFilesDir, "workspaces"), name)
        var machine: Machine? = null
        var transport: MachineTransport? = null
        var realWorker: IBinder? = null
        var cleanupThread: Thread? = null
        val terminated = CountDownLatch(1)
        val sent = CopyOnWriteArrayList<Message>()
        val parseFailure = AtomicReference<Throwable?>()
        val fake =
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    val message =
                        runCatching { readWorkerMessage(data) }.getOrElse {
                            parseFailure.compareAndSet(null, it)
                            return true
                        }
                    sent.add(message)
                    if (message.what == MachineProtocol.TERMINATE) terminated.countDown()
                    return true
                }

                override fun unlinkToDeath(
                    recipient: IBinder.DeathRecipient,
                    flags: Int,
                ): Boolean = true
            }
        try {
            assertTrue(LocalWorkspace(context).create(name))
            machine = Machines.acquire(context, store)
            val current = machine
            val machineTransport = privateField(current, "transport") as MachineTransport
            transport = machineTransport
            realWorker = privateField(machineTransport, "worker") as IBinder
            unlinkWorkerDeath(machineTransport, realWorker!!)
            setPrivateField(machineTransport, "worker", fake)
            Machines.fence(current)
            val original = IOException("workspace open failed")
            val result = AtomicReference<Exception?>()
            val done = CountDownLatch(1)
            cleanupThread =
                Thread(
                    {
                        try {
                            result.set(invokeFailedOpenCleanup(store, original))
                        } finally {
                            done.countDown()
                        }
                    },
                    "cleanup-failed-open",
                ).apply { start() }
            assertTrue("cleanup did not reach worker termination", terminated.await(5, TimeUnit.SECONDS))
            assertFalse("cleanup finished before worker death", done.await(100, TimeUnit.MILLISECONDS))
            cleanupThread!!.interrupt()
            assertTrue("failed cleanup did not return", done.await(5, TimeUnit.SECONDS))
            assertSame(original, result.get())
            assertTrue(result.get()!!.suppressed.any { it is InterruptedException })
            assertFalse(current.isClosed)
            assertThrows(IllegalStateException::class.java) {
                Machines.withStore(store, wait = false) { error("cleanup reservation was lost") }
            }
            triggerDeath(machineTransport)
            awaitStoreIdle(store)
            assertTrue(current.isClosed)
            assertTrue(sent.isNotEmpty() && sent.all { it.what == MachineProtocol.TERMINATE })
            assertTrue(sent.all { it.data?.getString("generation") == current.generation })
            assertNull(parseFailure.get())
        } finally {
            cleanupThread?.interrupt()
            cleanupThread?.join(5_000)
            transport?.let { runCatching { triggerDeath(it) } }
            restoreWorker(transport, realWorker)
            runCatching { machine?.close() }
            runCatching { Machines.assertIdle(store) }
            check(store.deleteRecursively())
        }
    }

    @Test
    fun jobAcquisitionDefersDuringClosingReservationAndRetries() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "defer-${UUID.randomUUID().toString().take(8)}"
        val store = File(File(context.noBackupFilesDir, "workspaces"), name)
        val jobs = WorkspaceJobs.get(context)
        var old: Machine? = null
        var transport: MachineTransport? = null
        var realWorker: IBinder? = null
        val terminated = CountDownLatch(1)
        val fake =
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    val message = readWorkerMessage(data)
                    if (message.what == MachineProtocol.TERMINATE) terminated.countDown()
                    return true
                }

                override fun unlinkToDeath(
                    recipient: IBinder.DeathRecipient,
                    flags: Int,
                ): Boolean = true
            }
        try {
            assertTrue(LocalWorkspace(context).create(name))
            old = Machines.acquire(context, store)
            val current = old
            val machineTransport = privateField(current, "transport") as MachineTransport
            transport = machineTransport
            realWorker = privateField(machineTransport, "worker") as IBinder
            unlinkWorkerDeath(machineTransport, realWorker!!)
            setPrivateField(machineTransport, "worker", fake)
            val entry = checkNotNull((privateField(Machines, "active") as Map<*, *>)[store.canonicalFile.path])
            setPrivateField(entry, "closing", true)
            current.beginClose()
            val first = admitJob(jobs, name, store)
            assertTrue("deferred acquisition did not schedule teardown", terminated.await(5, TimeUnit.SECONDS))
            assertFalse(current.isClosed)
            assertEquals(WorkspaceJobs.State.STARTING, jobState(jobs, first.jobId!!))
            jobs.stopFromHost(first.jobId!!)
            awaitJobState(jobs, first.jobId!!, WorkspaceJobs.State.STOPPED, 5_000L)
            assertFalse(current.isClosed)
            awaitCondition("stopped generation to end") {
                synchronized(jobs) {
                    (privateField(jobs, "generations") as Map<*, *>).isEmpty()
                }
            }
            val second = admitJob(jobs, name, store)
            Thread.sleep(150)
            assertEquals(WorkspaceJobs.State.STARTING, jobState(jobs, second.jobId!!))
            triggerDeath(machineTransport)
            awaitJobState(jobs, second.jobId!!, WorkspaceJobs.State.EXITED)
            assertTrue(current.isClosed)
            val secondRow = jobs.list().single { it.jobId == second.jobId }
            assertEquals("deferred-ok", secondRow.output.trim())
            awaitStoreIdle(store)
            Machines.assertIdle(store)
        } finally {
            val pending =
                jobs.list().filter { it.workspaceName == name && !it.status.state.terminal }
            pending.forEach { jobs.stopFromHost(it.jobId) }
            transport?.let { runCatching { triggerDeath(it) } }
            restoreWorker(transport, realWorker)
            runCatching { old?.close() }
            runCatching { Machines.assertIdle(store) }
            check(store.deleteRecursively())
        }
    }

    @Test
    fun closedCloseCompletesWithoutLifecycleLockOrWaitingForNextSave() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "closed-save-${UUID.randomUUID().toString().take(8)}"
        val store = File(File(context.noBackupFilesDir, "workspaces"), name)
        var machine: Machine? = null
        var transport: MachineTransport? = null
        var realWorker: IBinder? = null
        var saver: Thread? = null
        val saveEntered = CountDownLatch(1)
        val saveRelease = CountDownLatch(1)
        val fake =
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    val message = readWorkerMessage(data)
                    if (message.what == MachineProtocol.TERMINATE) transport?.let(::triggerDeath)
                    return true
                }

                override fun unlinkToDeath(
                    recipient: IBinder.DeathRecipient,
                    flags: Int,
                ): Boolean = true
            }
        try {
            assertTrue(LocalWorkspace(context).create(name))
            machine = Machines.acquire(context, store)
            val current = machine
            val machineTransport = privateField(current, "transport") as MachineTransport
            transport = machineTransport
            realWorker = privateField(machineTransport, "worker") as IBinder
            unlinkWorkerDeath(machineTransport, realWorker!!)
            setPrivateField(machineTransport, "worker", fake)
            current.shutdown()
            assertTrue(current.isClosed)
            val active = privateField(Machines, "active") as Map<*, *>
            assertNotNull("closed machine lost its reservation", active[store.canonicalFile.path])
            assertThrows(IllegalStateException::class.java) {
                Machines.withStore(store, wait = false) { error("reservation was already gone") }
            }
            val locks = privateField(Machines, "locks") as Map<*, *>
            val lifecycle = checkNotNull(locks[store.canonicalFile.path]) as ReentrantLock
            lifecycle.lock()
            try {
                assertTrue(
                    "closed close waited for the lifecycle lock",
                    CompletableFuture.supplyAsync { current.closeStep() }.get(2, TimeUnit.SECONDS),
                )
            } finally {
                lifecycle.unlock()
            }
            assertEquals(null, active[store.canonicalFile.path])
            Machines.withStore(store, wait = false) { assertNull(it) }
            saver =
                Thread(
                    {
                        Machines.withStore(store) {
                            assertNull(it)
                            saveEntered.countDown()
                            saveRelease.await()
                        }
                    },
                    "next-save",
                ).apply { start() }
            try {
                assertTrue(saveEntered.await(5, TimeUnit.SECONDS))
                assertTrue(
                    "completed revocation waited for the next Save",
                    CompletableFuture.supplyAsync { current.closeStep() }.get(2, TimeUnit.SECONDS),
                )
                CompletableFuture.runAsync { current.close() }.get(2, TimeUnit.SECONDS)
            } finally {
                saveRelease.countDown()
                saver.join(5_000)
                saver = null
            }
            Machines.assertIdle(store)
        } finally {
            saveRelease.countDown()
            saver?.join(5_000)
            transport?.let { runCatching { triggerDeath(it) } }
            restoreWorker(transport, realWorker)
            runCatching { machine?.close() }
            runCatching { Machines.assertIdle(store) }
            check(store.deleteRecursively())
        }
    }

    private fun admitJob(
        jobs: WorkspaceJobs,
        workspaceId: String,
        store: File,
    ): WorkspaceJobs.Start {
        val admit =
            WorkspaceJobs::class.java.declaredMethods.single { it.name == "admitLocked" }.apply {
                isAccessible = true
            }
        val result =
            admit.invoke(
                jobs,
                workspaceId,
                store,
                listOf("/bin/sh", "-c", "echo deferred-ok"),
                "",
                null,
                null,
                null,
                false,
            ) as WorkspaceJobs.Start
        assertEquals(WorkspaceJobs.StartCode.ACCEPTED, result.code)
        return result
    }

    private fun jobState(
        jobs: WorkspaceJobs,
        jobId: String,
    ): WorkspaceJobs.State {
        val row = jobs.list().single { it.jobId == jobId }
        return row.status.state
    }

    private fun awaitJobState(
        jobs: WorkspaceJobs,
        jobId: String,
        state: WorkspaceJobs.State,
        timeoutMs: Long = 30_000L,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val current = jobState(jobs, jobId)
            if (current == state) return
            check(System.nanoTime() < deadline) { "Job $jobId stayed $current, expected $state" }
            Thread.sleep(10)
        }
    }

    private fun awaitCondition(
        label: String,
        timeoutMs: Long = 5_000L,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $label" }
            Thread.sleep(10)
        }
    }

    private fun privateField(
        target: Any,
        fieldName: String,
    ): Any? {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            try {
                val field = type.getDeclaredField(fieldName)
                field.isAccessible = true
                return field.get(target)
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        error("No field $fieldName on ${target.javaClass.name}")
    }

    private fun setPrivateField(
        target: Any,
        fieldName: String,
        value: Any?,
    ) {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            try {
                val field = type.getDeclaredField(fieldName)
                field.isAccessible = true
                field.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        error("No field $fieldName on ${target.javaClass.name}")
    }

    private fun assertStoreBusy(
        context: Context,
        store: File,
        expectAcquireBusy: Boolean = true,
    ) {
        if (expectAcquireBusy) {
            var leaked: Machine? = null
            try {
                assertThrows(IllegalStateException::class.java) {
                    leaked = Machines.acquire(context, store)
                }
            } finally {
                leaked?.let { runCatching { it.release() } }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            Machines.bind(context, store).use { }
        }
        val withStoreEntered = AtomicBoolean()
        assertThrows(IllegalStateException::class.java) {
            Machines.withStore(store, wait = false) { withStoreEntered.set(true) }
        }
        assertFalse("withStore admitted a busy store", withStoreEntered.get())
        val whileIdleEntered = AtomicBoolean()
        assertThrows(IllegalStateException::class.java) {
            Machines.whileIdle(store) { whileIdleEntered.set(true) }
        }
        assertFalse("whileIdle admitted a busy store", whileIdleEntered.get())
    }

    private fun assertStoreBusyWhileBlocked(
        context: Context,
        store: File,
        release: CountDownLatch,
    ) {
        val probe = CompletableFuture.runAsync { assertStoreBusy(context, store) }
        try {
            probe.get(2, TimeUnit.SECONDS)
        } catch (error: TimeoutException) {
            release.countDown()
            throw AssertionError("store admission waited for the teardown drain", error)
        } catch (error: Throwable) {
            release.countDown()
            throw error
        }
    }

    private fun awaitStoreIdle(store: File) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val idle =
                try {
                    Machines.withStore(store, wait = false) { it == null }
                } catch (_: IllegalStateException) {
                    false
                }
            if (idle) return
            Thread.sleep(10)
        }
        error("Workspace store stayed reserved")
    }

    private fun invokeFailedOpenCleanup(
        store: File,
        error: Exception,
    ): Exception {
        val active = privateField(Machines, "active") as Map<*, *>
        val entry = checkNotNull(active[store.canonicalFile.path]) { "No reservation for ${store.path}" }
        val method =
            Machines::class.java.getDeclaredMethod(
                "cleanupFailedOpen",
                String::class.java,
                entry.javaClass,
                Exception::class.java,
            )
        method.isAccessible = true
        return method.invoke(Machines, store.canonicalFile.path, entry, error) as Exception
    }

    private fun unlinkWorkerDeath(
        transport: MachineTransport,
        worker: IBinder,
    ) {
        val death = privateField(transport, "death") as IBinder.DeathRecipient
        worker.unlinkToDeath(death, 0)
    }

    private fun readWorkerMessage(data: Parcel): Message {
        data.setDataPosition(0)
        data.enforceInterface("android.os.IMessenger")
        return checkNotNull(data.readTypedObject(Message.CREATOR))
    }

    private fun awaitDrain(thread: Thread): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (thread.stackTrace.any {
                    it.className == MachineTransport::class.java.name && it.methodName == "drain"
                }
            ) {
                return true
            }
            if (!thread.isAlive) return false
            Thread.yield()
        }
        return false
    }

    private fun awaitBrokerJoin(thread: Thread): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (thread.stackTrace.any {
                    it.className == WorkspaceNative.Broker::class.java.name && it.methodName == "join"
                }
            ) {
                return true
            }
            if (!thread.isAlive) return false
            Thread.yield()
        }
        return false
    }

    private fun restoreWorker(
        transport: MachineTransport?,
        worker: IBinder?,
    ) {
        if (transport == null || worker == null) return
        runCatching { setPrivateField(transport, "worker", worker) }
    }

    private fun triggerDeath(transport: MachineTransport) {
        val death = privateField(transport, "death") as IBinder.DeathRecipient
        death.binderDied()
    }

    @Test
    fun createsReopensAndLeavesSavedWorkspaceNotesUntouched() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "test-${UUID.randomUUID().toString().take(12)}"
        val first = "$prefix-first"
        val second = "$prefix-second"
        val root = File(context.noBackupFilesDir, "workspaces")
        val firstStore = File(root, first)
        val secondStore = File(root, second)
        val fixture = File(context.filesDir, AppineWorkerService.PRIVATE_FIXTURE)
        check(fixture.createNewFile())
        val workspace = LocalWorkspace(context)
        try {
            fixture.writeText("Porthole host-only test fixture")
            assertThrows(IllegalArgumentException::class.java) { workspace.open("../$first") }
            workspace.open(first)
            val firstNote = "First workspace: café ☕\n".toByteArray()
            NativeStore.writeFile(firstStore.path, NOTE_PATH, firstNote, 384, true)
            workspace.open(second)
            val secondNote = "Second workspace".toByteArray()
            NativeStore.writeFile(secondStore.path, NOTE_PATH, secondNote, 384, true)
            val reopened = LocalWorkspace(context)
            assertTrue(reopened.names().containsAll(listOf(first, second)))
            reopened.open(first)
            reopened.open(second)
            assertEquals(firstNote.toList(), NativeStore.readFile(firstStore.path, NOTE_PATH)?.toList())
            assertEquals(secondNote.toList(), NativeStore.readFile(secondStore.path, NOTE_PATH)?.toList())

            val denied = setOf(OsConstants.EACCES, OsConstants.EPERM, OsConstants.ENOENT)
            NativeStore.writeFile(firstStore.path, "/etc/alpine-release", "3.22.101\n".toByteArray(), 420, true)
            NativeStore.writeFile(secondStore.path, "/etc/alpine-release", "3.22.102\n".toByteArray(), 420, true)
            Machines.bind(context, firstStore).use { a ->
                Machines.bind(context, secondStore).use { b ->
                    assertTrue(setOf(Process.myUid(), a.uid, b.uid).size == 3)
                    assertNotEquals(a.generation, b.generation)
                    val firstReport = a.commands.diagnose()
                    val secondReport = b.commands.diagnose()
                    assertEquals(listOf("3.22.101", "aarch64"), firstReport.output.lines())
                    assertEquals(listOf("3.22.102", "aarch64"), secondReport.output.lines())
                    assertTrue(firstReport.privatePathErrno in denied)
                    assertTrue(secondReport.privatePathErrno in denied)
                    assertThrows(IllegalStateException::class.java) { Machines.bind(context, firstStore) }

                    a.close()
                    Machines.bind(context, firstStore).use { replacement ->
                        assertNotEquals(a.generation, replacement.generation)
                        assertNotEquals(b.uid, replacement.uid)
                        assertEquals(firstReport, replacement.commands.diagnose())
                    }
                }
            }
            reopened.open(first)
            reopened.open(second)
            assertEquals(firstNote.toList(), NativeStore.readFile(firstStore.path, NOTE_PATH)?.toList())
            assertEquals(secondNote.toList(), NativeStore.readFile(secondStore.path, NOTE_PATH)?.toList())
            assertEquals(listOf("3.22.101", "aarch64"), reopened.checkAlpine(first).lines())
        } finally {
            fixture.delete()
            for (store in listOf(firstStore, secondStore)) {
                Machines.assertIdle(store)
                check(store.deleteRecursively())
            }
        }
    }

    private companion object {
        const val NOTE_PATH = "/root/workspace-note.txt"
    }
}
