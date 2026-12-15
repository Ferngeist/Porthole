package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspacePortUriTest {
    @Test
    fun namesOneWorkspaceAndPortAndRoundTrips() {
        val path = WorkspacePortUri.path("gateway", 8787)
        assertEquals("workspace/gateway/port/8787", path)
        assertEquals(WorkspacePortUri.Target("gateway", 8787), WorkspacePortUri.parse(path.split('/')))
    }

    @Test
    fun refusesAnythingButACanonicalWorkspaceAndPort() {
        val bad =
            listOf(
                "workspace/gateway/port/0",
                "workspace/gateway/port/65536",
                "workspace/gateway/port/08080",
                "workspace/gateway/port/+80",
                "workspace/gateway/port/80x",
                "workspace/Gate/port/80",
                "workspace/service:abc/port/80",
                "workspace/../port/80",
                "workspace/gateway/port",
                "workspace/gateway/port/80/extra",
                "service/gateway/port/80",
            )
        for (path in bad) assertNull(path, WorkspacePortUri.parse(path.split('/')))
    }
}
