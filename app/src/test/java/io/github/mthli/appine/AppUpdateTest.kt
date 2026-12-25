package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUpdateTest {
    @Test
    fun offersTheHighestNewerVersionWhateverTheListOrder() {
        assertEquals("0.10.0", newerRelease("0.2.0", listOf("v0.9.1", "v0.10.0", "v0.2.0")))
        assertEquals("1.0.0", newerRelease("0.10.3", listOf("v1.0.0")))
    }

    @Test
    fun offersNothingWhenInstalledIsTheSameOrNewer() {
        assertNull(newerRelease("0.2.0", listOf("v0.2.0", "v0.1.0")))
        assertNull(newerRelease("0.10.0", listOf("v0.9.9")))
        assertNull(newerRelease("0.2.0", emptyList()))
    }

    @Test
    fun ignoresTagsThatAreNotReleaseVersions() {
        assertNull(newerRelease("0.2.0", listOf("nightly", "v9", "v9.0.0-rc1", "v99999999999.0.0", "../v9.0.0")))
    }
}
