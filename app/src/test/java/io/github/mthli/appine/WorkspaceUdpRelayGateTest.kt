package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread

class WorkspaceUdpRelayGateTest {
    @Test
    fun stopWaitsForAnInFlightSendAndRefusesLaterSends() {
        val gate = UdpRelayGate()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        var sends = 0
        val sender =
            thread {
                gate.run {
                    entered.countDown()
                    release.await()
                    sends++
                }
            }
        assertTrue(entered.await(1, SECONDS))
        val stopper = thread { gate.close { stopped.countDown() } }
        assertFalse(stopped.await(100, MILLISECONDS))
        release.countDown()
        sender.join(1_000)
        assertTrue(stopped.await(1, SECONDS))
        stopper.join(1_000)
        gate.run { sends++ }
        assertEquals(1, sends)
    }
}
