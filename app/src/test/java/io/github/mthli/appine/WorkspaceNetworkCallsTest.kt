package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceNetworkCallsTest {
    @Test
    fun theProcessWideCapRefusesExcessCallsAndReleasesThem() {
        var held = 0
        try {
            while (held < WorkspaceNetworkCalls.MAX_IN_FLIGHT && WorkspaceNetworkCalls.tryEnter()) held++
            assertEquals(WorkspaceNetworkCalls.MAX_IN_FLIGHT, held)
            assertFalse(WorkspaceNetworkCalls.tryEnter())
        } finally {
            repeat(held) { WorkspaceNetworkCalls.exit() }
        }
        assertTrue(WorkspaceNetworkCalls.tryEnter())
        WorkspaceNetworkCalls.exit()
    }
}
