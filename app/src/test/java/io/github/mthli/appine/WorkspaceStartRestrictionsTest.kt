package io.github.mthli.appine

import io.github.mthli.appine.WorkspaceJobs.StartCode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceStartRestrictionsTest {
    @Test
    fun everyRestrictionIsActionableAndExplainedDistinctly() {
        val notices = StartCode.NOTIFICATIONS_REQUIRED
        val activation = StartCode.ACTIVATION_REQUIRED
        val battery = StartCode.BATTERY_EXEMPTION_REQUIRED
        val unavailable = StartCode.SERVICE_UNAVAILABLE
        listOf(notices, activation, battery, unavailable).forEach {
            assertTrue("$it must prompt an action", actionableStart(it))
        }
        val messages =
            listOf(notices, activation, battery, unavailable).map(::startMessage)
        assertTrue("restriction messages must be distinct", messages.toSet().size == messages.size)
        assertNotEquals(startMessage(activation), startMessage(unavailable))
        listOf(
            StartCode.ACCEPTED,
            StartCode.INVALID_ARGUMENT,
            StartCode.BUSY,
            StartCode.FAILED,
            StartCode.STALE,
            StartCode.NOT_GRANTED,
        ).forEach {
            assertFalse("$it is not a restriction", actionableStart(it))
        }
    }
}
