package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceJobLifecycleTest {
    @Test
    fun appliesArgvLimitsToUtf8BytesAndRejectsEscapingCwd() {
        val exact = "😀".repeat(1024)
        assertTrue(WorkerJobProtocol.valid(arrayOf("echo", exact), "folder/."))
        assertFalse(WorkerJobProtocol.valid(arrayOf("echo", exact + "a"), "."))
        assertFalse(WorkerJobProtocol.valid(arrayOf("echo", "\uD800"), "."))
        assertFalse(WorkerJobProtocol.valid(arrayOf("echo", "a\u0000b"), "."))
        assertFalse(WorkerJobProtocol.valid(arrayOf("echo"), "folder/../outside"))
        assertFalse(WorkerJobProtocol.valid(arrayOf("echo"), "/tmp"))
    }

    @Test
    fun reconnectsAcrossWorkerAndHostRetentionGaps() {
        val worker = WorkspaceJobTail(6)
        val host = WorkspaceJobTail(4)
        worker.append(0, "abc".toByteArray())
        worker.read(0, 3).let { host.append(it.offset, it.bytes) }
        assertEquals(2L, host.read(0, 2).nextOffset)

        // While the client and host are not reading, the worker drops the old bytes.
        worker.append(3, "defghijkl".toByteArray())
        val frame = worker.read(host.end, 4)
        assertEquals(6L, frame.offset)
        assertTrue(frame.gap)
        host.append(frame.offset, frame.bytes)
        val reconnected = host.read(2, 4)
        assertTrue(reconnected.gap)
        assertEquals("ghij", reconnected.bytes.decodeToString())
        assertEquals(10L, reconnected.nextOffset)

        worker.read(host.end, 4).let { host.append(it.offset, it.bytes) }
        val final = host.read(reconnected.nextOffset, 4)
        assertFalse(final.gap)
        assertEquals("kl", final.bytes.decodeToString())
        assertEquals(12L, final.nextOffset)
        assertTrue(host.read(6, 4).gap)
        assertEquals("ijkl", host.read(6, 4).bytes.decodeToString())
    }

    @Test
    fun restoredOffsetsWithoutRetainedBytesJumpOverTheGap() {
        // A restored terminal job keeps only its end offset: an earlier read reports a gap to it.
        val tail = WorkspaceJobTail(8)
        tail.append(100, ByteArray(0))
        val gap = tail.read(0, 4)
        assertTrue(gap.gap)
        assertEquals(0, gap.bytes.size)
        assertEquals(100L, gap.nextOffset)
        assertEquals(100L, tail.read(100, 4).nextOffset)
        assertFalse(tail.read(100, 4).gap)
    }

    @Test
    fun lostContactKeepsStopPendingButKnownDeathCannotConfirmStop() {
        val job = WorkspaceJobs.JobProgress()
        job.contactRestored()
        assertEquals(WorkspaceJobs.State.STOPPING, job.requestStop().state)
        job.status = WorkspaceJobs.lostContact(deathConfirmed = false)
        assertEquals(WorkspaceJobs.State.UNREACHABLE, job.requestStop().state)
        assertNull(job.status.finalOffset)
        job.contactRestored()
        assertEquals(WorkspaceJobs.State.STOPPING, job.status.state)
        assertTrue(job.stop)
        job.status = WorkspaceJobs.lostContact(deathConfirmed = true)
        assertEquals(WorkspaceJobs.State.INTERRUPTED, job.requestStop().state)
        job.contactRestored()
        assertEquals(WorkspaceJobs.State.INTERRUPTED, job.status.state)
        assertNull(job.status.finalOffset)
    }
}
