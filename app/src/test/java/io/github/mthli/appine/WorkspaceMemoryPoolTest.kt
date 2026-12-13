package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceMemoryPoolTest {
    private val pool = 3_600L

    @Test
    fun aLoneWorkspaceGetsTheWholePool() {
        assertEquals(pool, WorkspaceJobs.sharedMemoryLimit(pool, emptyList()))
    }

    @Test
    fun underContentionOnlyTheWorkspaceAboveItsEqualShareIsOver() {
        // A grew to 3000 while B used 1000; then B grows to its equal share of 1800.
        assertEquals(2_600L, WorkspaceJobs.sharedMemoryLimit(pool, listOf(1_000)))
        assertEquals(1_800L, WorkspaceJobs.sharedMemoryLimit(pool, listOf(3_000)))
        assertEquals(1_800L, WorkspaceJobs.sharedMemoryLimit(pool, listOf(1_800)))
        assertEquals(1_200L, WorkspaceJobs.sharedMemoryLimit(pool, listOf(3_000, 0)))
    }

    @Test
    fun theCeilingShrinksToWhatOtherAppsLeaveFree() {
        val mib = 1024L * 1024
        // Workers hold 300 MiB and Android has 1000 MiB left above its low-memory line.
        assertEquals(1_300 * mib, MemoryPool.fit(4_000 * mib, 300 * mib, 1_000 * mib))
        assertEquals(4_000 * mib, MemoryPool.fit(4_000 * mib, 300 * mib, 9_000 * mib))
    }

    @Test
    fun aFullPhoneStillLeavesAWorkspaceRoomToRun() {
        val mib = 1024L * 1024
        assertEquals(256 * mib, MemoryPool.fit(4_000 * mib, 0, -50 * mib))
    }
}
