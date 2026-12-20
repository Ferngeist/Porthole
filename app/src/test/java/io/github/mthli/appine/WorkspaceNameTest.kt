package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceNameTest {
    @Test
    fun nameCheckUsesTheWorkspaceStoreRule() {
        assertNull(workspaceNameError("  "))
        assertNull(workspaceNameError("my-project"))
        assertEquals(WORKSPACE_NAME_RULE, workspaceNameError("My Project"))
        assertTrue(LocalWorkspace.isValidName("my-project"))
    }
}
