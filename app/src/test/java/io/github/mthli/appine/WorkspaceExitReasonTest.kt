package io.github.mthli.appine

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceExitReasonTest {
    @Test
    fun namesBackgroundKillsIncludingReasonsNewerThanMinSdk() {
        val background = "The phone stopped Porthole in the background."
        assertEquals(background, exitReasonText(ApplicationExitInfo.REASON_OTHER))
        assertEquals(background, exitReasonText(ApplicationExitInfo.REASON_SIGNALED))
        // REASON_FREEZER (API 33) and REASON_PACKAGE_UPDATED (API 34) are mirrored as literals.
        assertEquals(background, exitReasonText(ApplicationExitInfo.REASON_FREEZER))
        assertEquals("Porthole was updated.", exitReasonText(ApplicationExitInfo.REASON_PACKAGE_UPDATED))
        assertEquals("Android ran out of memory.", exitReasonText(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertEquals("Stopped by Android (reason 99).", exitReasonText(99))
    }

    @Test
    fun namesTheMemoryLimitOnlyForSigkillExits() {
        assertEquals(
            "Killed. If it ran out of memory, workspaces share 2048 MB.",
            killedReason(137, 2048L * 1024 * 1024),
        )
        assertEquals(killedReason(137, 1L shl 30), killedReason(-9, 1L shl 30))
        assertEquals(null, killedReason(1, 2048L * 1024 * 1024))
        assertEquals(null, killedReason(-15, 2048L * 1024 * 1024))
    }
}
