package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KeepRunningTest {
    @Test
    fun backoffDoublesFromOneSecondToFiveMinutesWhileTheCommandKeepsFailingFast() {
        var delay = 0L
        val seen =
            List(11) {
                delay = KeepRunningBackoff.next(delay, upMs = 500)
                delay
            }
        assertEquals(
            listOf(1L, 2, 4, 8, 16, 32, 64, 128, 256, 300, 300).map { it * 1000 },
            seen,
        )
    }

    @Test
    fun backoffResetsOnlyAfterTenMinutesUp() {
        assertEquals(128_000L, KeepRunningBackoff.next(64_000, upMs = 10 * 60_000L - 1))
        assertEquals(1_000L, KeepRunningBackoff.next(300_000, upMs = 10 * 60_000L))
    }

    @Test
    fun savedCommandSurvivesTheEncodingWhateverItsArguments() {
        val saved =
            KeepRunningCommand(
                id = "k-1",
                workspaceId = "dev box",
                argv = listOf("/bin/sh", "-c", "echo 'a b'\n\tprintf %s \"é😀\"", ""),
                cwd = "src/my dir",
                delayMs = 4_000,
            )
        assertEquals(saved, KeepRunningCommand.decode(saved.encode()))
    }

    @Test
    fun anUnreadableSavedEntryIsDroppedRatherThanCrashingStartup() {
        assertNull(KeepRunningCommand.decode("not a saved command"))
    }

    @Test
    fun savedCommandKeepsItsAppOwner() {
        val owner = AppOwner("com.example.gateway", "ab".repeat(32))
        val saved =
            KeepRunningCommand(
                id = "k-2",
                workspaceId = "gateway",
                argv = listOf("/bin/sh", "-c", "echo up"),
                cwd = "",
                owner = owner,
            )
        assertEquals(saved, KeepRunningCommand.decode(saved.encode()))
    }
}
