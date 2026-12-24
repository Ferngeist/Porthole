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
    fun thePoolShrinksToWhatOtherAppsLeaveFree() {
        // Workers hold 300 MiB and Android has 1000 MiB left above the kill line.
        assertEquals(1_300 * MIB, MemoryPool.fit(CEILING, 300 * MIB, 1_000 * MIB, CEILING))
        assertEquals(CEILING, MemoryPool.fit(CEILING, 300 * MIB, 9_000 * MIB, CEILING))
    }

    @Test
    fun aFullPhoneStillLeavesAWorkspaceRoomToRun() {
        assertEquals(512 * MIB, MemoryPool.fit(CEILING, 0, -50 * MIB, CEILING))
        assertEquals(812 * MIB, MemoryPool.fit(CEILING, 300 * MIB, -50 * MIB, CEILING))
    }

    @Test
    fun aHogCannotRaiseItsOwnLimitWhileMemoryIsShort() {
        assertEquals(812 * MIB, MemoryPool.fit(CEILING, 700 * MIB, -50 * MIB, 812 * MIB))
    }

    @Test
    fun onlyLargePhonesLeaveAndroidLessMemory() {
        assertEquals(1_280 * MIB, MemoryPool.killLine(3_912 * MIB))
        assertEquals(1_280 * MIB, MemoryPool.killLine(5_800 * MIB))
        assertEquals(768 * MIB, MemoryPool.killLine(7_299 * MIB))
    }

    private companion object {
        const val MIB = 1024L * 1024
        const val CEILING = 4_000 * MIB
    }
}
