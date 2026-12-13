package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceEditStateTest {
    @Test
    fun draftIsDirtyUntilTheSaveFinishes() {
        val clean = WorkspaceUi("demo", savedNote = "saved", draftNote = "saved")
        assertFalse(clean.dirty)

        val edited = clean.copy(draftNote = "edited")
        assertTrue(edited.dirty)

        val saving = edited.startSaving()
        assertTrue(saving.saving)
        assertTrue(saving.dirty)

        val saved = saving.finishSaving("edited")
        assertEquals("edited", saved.savedNote)
        assertFalse(saved.dirty)
        assertFalse(saved.saving)
    }

    @Test
    fun editsMadeDuringASaveStayDirty() {
        val saving = WorkspaceUi("demo", savedNote = "old", draftNote = "new").startSaving()
        val saved = saving.finishSaving("new").copy(draftNote = "newer")

        assertTrue(saved.dirty)
    }

    @Test
    fun failedSaveKeepsTheDraftDirtyAndShowsTheError() {
        val failed =
            WorkspaceUi("demo", savedNote = "old", draftNote = "new")
                .startSaving()
                .failSaving("disk full")

        assertEquals("old", failed.savedNote)
        assertEquals("new", failed.draftNote)
        assertTrue(failed.dirty)
        assertFalse(failed.saving)
        assertEquals("disk full", failed.saveError)
    }

    @Test
    fun noteLimitCountsUtf8Bytes() {
        assertEquals(4096, LocalWorkspace.MAX_NOTE_BYTES)
        assertFalse(WorkspaceUi("demo", "", "x".repeat(4096)).overNoteLimit)
        assertTrue(WorkspaceUi("demo", "", "x".repeat(4097)).overNoteLimit)
        assertTrue(WorkspaceUi("demo", "", "é".repeat(2049)).overNoteLimit)
    }

    @Test
    fun nameCheckUsesTheWorkspaceStoreRule() {
        assertNull(workspaceNameError("  "))
        assertNull(workspaceNameError("my-project"))
        assertEquals(WORKSPACE_NAME_RULE, workspaceNameError("My Project"))
        assertTrue(LocalWorkspace.isValidName("my-project"))
    }
}
