package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceUsageTest {
    @Test
    fun runningCommandsTakeTheHeadlineOverWaitingOnes() {
        val web = workspace("web", running = 2, memoryMib = 410)
        val bot = workspace("bot", waiting = 1)
        assertEquals("2 commands running", JobsUsage(listOf(web, bot)).headline())
        assertEquals("1 command waiting to restart", JobsUsage(listOf(bot)).headline())
        assertEquals("Nothing running", JobsUsage().headline())
    }

    @Test
    fun aConnectionThatHoldsMemoryAfterTheLastCommandIsNamed() {
        val held = workspace("web", connected = true, memoryMib = 300)
        assertEquals("App connected", JobsUsage(listOf(held)).headline())
        assertEquals("App connected · 300 MB", held.statusText())
    }

    @Test
    fun smallMemoryChangesLeaveTheNotificationAlone() {
        val before = JobsUsage(listOf(workspace("web", running = 1, memoryMib = 390)))
        val after = JobsUsage(listOf(workspace("web", running = 1, memoryMib = 440)))
        assertEquals("web · about 400 MB", before.notificationText())
        assertEquals(before.notificationText(), after.notificationText())
    }

    @Test
    fun theMemoryMeterStaysInRangeWhenThePoolIsUnknownOrOverrun() {
        val busy = listOf(workspace("web", running = 1, memoryMib = 300))
        assertEquals(0f, JobsUsage(busy).memoryShare(), 0f)
        assertEquals(0.5f, JobsUsage(busy, memoryPool = 600L * 1024 * 1024).memoryShare(), 0f)
        assertEquals(1f, JobsUsage(busy, memoryPool = 200L * 1024 * 1024).memoryShare(), 0f)
    }

    @Test
    fun commandsAreShownWithoutTheirWrappers() {
        assertEquals("npm run dev", commandText(listOf("/bin/sh", "-c", "npm run dev")))
        assertEquals("node server.js", commandText(listOf("node", "server.js")))
        assertEquals("/bin/sh -c run a", commandText(listOf("/bin/sh", "-c", "run", "a")))
        assertEquals("gateway serve", commandText(listOf("/usr/bin/env", "A=:80", "B=a\nb", "gateway", "serve")))
        assertEquals("ls", commandText(listOf("env", "A=1", "sh", "-c", "ls")))
        assertEquals("env -i ls", commandText(listOf("env", "-i", "ls")))
        assertEquals("env", commandText(listOf("env")))
    }

    private fun workspace(
        name: String,
        running: Int = 0,
        waiting: Int = 0,
        connected: Boolean = false,
        memoryMib: Long = 0,
    ) = WorkspaceUsage(name, running, waiting, connected, memoryMib * 1024 * 1024)
}
