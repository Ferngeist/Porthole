package io.github.mthli.appine.servicehost

import io.github.mthli.appine.MachineProtocol.SPAWN
import io.github.mthli.appine.MachineProtocol.STEP
import io.github.mthli.appine.MachineProtocol.TERMINATE
import io.github.mthli.appine.MachineRequests
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException

class MachineRequestsTest {
    private val executor = Executors.newFixedThreadPool(4)
    private val requests = MachineRequests<String>(GENERATION) { WORKER_UID }

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    @Test
    fun correlatesOverlappingPollsStartAndTerminateOutOfOrder() {
        val firstPoll = start(STEP)
        val start = start(SPAWN)
        val secondPoll = start(STEP)
        val terminate = start(TERMINATE)

        respond(start, "wrong UID", uid = WORKER_UID + 1)
        respond(start, "old generation", generation = "old-worker")
        respond(start, "wrong operation", code = TERMINATE)
        respond(terminate, "terminated")
        respond(secondPoll, "second poll")
        respond(firstPoll, "first poll")
        respond(start, "started")

        assertEquals("first poll", firstPoll.result.get(3, SECONDS))
        assertEquals("second poll", secondPoll.result.get(3, SECONDS))
        assertEquals("started", start.result.get(3, SECONDS))
        assertEquals("terminated", terminate.result.get(3, SECONDS))
    }

    @Test
    fun lateReplyAfterTimeoutCannotCompleteTheNextPoll() {
        var expired = 0L
        assertThrows(TimeoutException::class.java) {
            requests.request(STEP, 0) { expired = it }
        }

        val current = start(STEP)
        requests.complete(GENERATION, WORKER_UID, STEP, expired, "expired poll")
        respond(current, "current poll")
        assertEquals("current poll", current.result.get(3, SECONDS))
    }

    @Test
    fun disconnectFailsEveryWaiterAndRejectsNewRequests() {
        val poll = start(STEP)
        val start = start(SPAWN)
        val terminate = start(TERMINATE)
        val lost = IOException("worker disconnected")

        executor.submit { requests.disconnect(lost) }.get(3, SECONDS)
        respond(poll, "stale poll")
        for (call in listOf(poll, start, terminate)) {
            val failure = assertThrows(ExecutionException::class.java) { call.result.get(3, SECONDS) }
            assertSame(lost, (failure.cause as ExecutionException).cause)
        }
        assertSame(
            lost,
            assertThrows(IOException::class.java) {
                requests.request(STEP, 0) { error("sent a request after disconnection") }
            },
        )
    }

    private data class Call(
        val code: Int,
        val id: Long,
        val result: Future<String>,
    )

    private fun start(code: Int): Call {
        val sent = CompletableFuture<Long>()
        val result = executor.submit<String> { requests.request(code, 10_000) { sent.complete(it) } }
        return Call(code, sent.get(3, SECONDS), result)
    }

    private fun respond(
        call: Call,
        value: String,
        uid: Int = WORKER_UID,
        generation: String = GENERATION,
        code: Int = call.code,
    ) = requests.complete(generation, uid, code, call.id, value)

    companion object {
        private const val GENERATION = "current-worker"
        private const val WORKER_UID = 99_001
    }
}
