package io.github.mthli.appine

import android.os.Process
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class LocalWorkspaceTest {
    @Test
    fun createsReopensAndKeepsWorkspaceNotesSeparate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "test-${UUID.randomUUID().toString().take(12)}"
        val first = "$prefix-first"
        val second = "$prefix-second"
        val root = File(context.noBackupFilesDir, "workspaces")
        val firstStore = File(root, first)
        val secondStore = File(root, second)
        val fixture = File(context.filesDir, AppineWorkerService.PRIVATE_FIXTURE)
        check(fixture.createNewFile())
        val workspace = LocalWorkspace(context)
        try {
            fixture.writeText("Porthole host-only test fixture")
            assertThrows(IllegalArgumentException::class.java) { workspace.open("../$first") }
            assertEquals("", workspace.open(first))
            workspace.save(first, "First workspace: café ☕\n")
            assertEquals("", workspace.open(second))
            workspace.save(second, "Second workspace")
            assertThrows(IllegalArgumentException::class.java) { workspace.save(first, "é".repeat(2049)) }
            val reopened = LocalWorkspace(context)
            assertTrue(reopened.names().containsAll(listOf(first, second)))
            assertEquals("First workspace: café ☕\n", reopened.open(first))
            assertEquals("Second workspace", reopened.open(second))

            val denied = setOf(OsConstants.EACCES, OsConstants.EPERM, OsConstants.ENOENT)
            NativeStore.writeFile(firstStore.path, "/etc/alpine-release", "3.22.101\n".toByteArray(), 420, true)
            NativeStore.writeFile(secondStore.path, "/etc/alpine-release", "3.22.102\n".toByteArray(), 420, true)
            WorkspaceWorker.bind(context, firstStore).use { a ->
                WorkspaceWorker.bind(context, secondStore).use { b ->
                    assertTrue(setOf(Process.myUid(), a.uid, b.uid).size == 3)
                    assertNotEquals(a.generation, b.generation)
                    val firstReport = a.diagnose()
                    val secondReport = b.diagnose()
                    assertEquals(listOf("3.22.101", "aarch64"), firstReport.output.lines())
                    assertEquals(listOf("3.22.102", "aarch64"), secondReport.output.lines())
                    assertTrue(firstReport.privatePathErrno in denied)
                    assertTrue(secondReport.privatePathErrno in denied)
                    assertThrows(IllegalStateException::class.java) { WorkspaceWorker.bind(context, firstStore) }

                    a.close()
                    WorkspaceWorker.bind(context, firstStore).use { replacement ->
                        assertNotEquals(a.generation, replacement.generation)
                        assertNotEquals(b.uid, replacement.uid)
                        assertEquals(firstReport, replacement.diagnose())
                    }
                }
            }
            assertEquals("First workspace: café ☕\n", reopened.open(first))
            assertEquals("Second workspace", reopened.open(second))
            assertEquals(listOf("3.22.101", "aarch64"), reopened.checkAlpine(first).lines())
        } finally {
            fixture.delete()
            for (store in listOf(firstStore, secondStore)) {
                WorkspaceWorker.assertIdle(store)
                check(store.deleteRecursively())
            }
        }
    }
}
