package io.github.mthli.appine

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

class WorkspaceBrowseTest {
    // The store accepts changes only under a login home; workspace jobs run as root in /workspace.
    private val home = "/root"
    private val guestId = 0

    @Test
    fun hostBrowsesAndUploadsIntoAnIdleWorkspace() =
        withStore { store ->
            assertTrue(NativeBrowse.browseList(store.path, "/").any { it.startsWith("root\t") })
            assertEquals("up.txt", NativeBrowse.browseCreate(store.path, home, home, "up.txt", false, guestId, guestId))
            write(store, "$home/up.txt", "uploaded", append = false)
            assertEquals("uploaded", read(store, "$home/up.txt"))
            assertEquals(
                "f\t8",
                NativeBrowse.browseStat(store.path, "$home/up.txt").substringBeforeLast("\t").substringBeforeLast("\t"),
            )
            assertEquals(
                "up (1).txt",
                NativeBrowse.browseCreate(store.path, home, home, "up.txt", false, guestId, guestId),
            )
            refused { NativeBrowse.browseOpenWrite(store.path, home, "/etc/passwd", truncate = true, append = false) }
            NativeBrowse.browseRemove(store.path, home, "$home/up.txt")
            try {
                NativeBrowse.browseStat(store.path, "$home/up.txt")
                fail("a removed file must be gone")
            } catch (_: FileNotFoundException) {
            }
        }

    @Test
    fun hostBrowsesAndUploadsWhileTheWorkspaceRuns() =
        withStore { store ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            Machines.bind(context, store).use { worker ->
                worker.openJobsIfNeeded(0)
                run(worker, "g1", "echo guest > /workspace/g.txt")
                assertTrue(NativeBrowse.browseList(store.path, "/workspace").any { it.startsWith("g.txt\t") })
                assertEquals("guest\n", read(store, "/workspace/g.txt"))
                NativeBrowse.browseCreate(store.path, home, home, "h.txt", false, guestId, guestId)
                write(store, "$home/h.txt", "from-host", append = false)
                write(store, "$home/h.txt", "+more", append = true)
                assertEquals("from-host+more", read(store, "$home/h.txt"))
                // The guest's next write is visible to the host's next read, and a guest command
                // running as root can read the login home.
                run(worker, "g2", "echo newer > /workspace/g.txt")
                assertEquals("newer\n", read(store, "/workspace/g.txt"))
                assertEquals("from-host+more", finish(worker, "g3", "cat /root/h.txt", 0).second)
                refused {
                    NativeBrowse.browseOpenWrite(
                        store.path,
                        home,
                        "/workspace/g.txt",
                        truncate = true,
                        append = false,
                    )
                }
            }
        }

    private fun refused(block: () -> Unit) {
        try {
            block()
            fail("must be refused")
        } catch (_: IOException) {
        }
    }

    private fun write(
        store: File,
        path: String,
        text: String,
        append: Boolean,
    ) {
        val fd =
            NativeBrowse.browseOpenWrite(
                store.path,
                "/" + path.split("/")[1],
                path,
                truncate = !append,
                append = append,
            )
        ParcelFileDescriptor.adoptFd(fd).use { FileOutputStream(it.fileDescriptor).write(text.toByteArray()) }
        NativeBrowse.browseWritten(store.path, "/" + path.split("/")[1], path)
    }

    private fun read(
        store: File,
        path: String,
    ): String =
        ParcelFileDescriptor.adoptFd(NativeBrowse.browseOpen(store.path, path)).use {
            FileInputStream(it.fileDescriptor).readBytes().toString(Charsets.UTF_8)
        }

    private fun run(
        worker: Machine,
        id: String,
        script: String,
    ): String = finish(worker, id, script, 0).second

    private fun finish(
        worker: Machine,
        id: String,
        script: String,
        expected: Int?,
    ): Pair<Int, String> {
        var argv: Array<String>? = arrayOf("/bin/sh", "-c", script)
        var offset = 0L
        val out = StringBuilder()
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val frame = worker.commands.stepJob(id, offset, false, argv, ".", 0)
            argv = null
            val bytes = frame.getByteArray("output")!!
            offset = frame.getLong("offset") + bytes.size
            out.append(bytes.toString(Charsets.UTF_8))
            if (frame.getInt("state") != MachineProtocol.LIVE) {
                if (expected != null) assertEquals(expected, frame.getInt("exit"))
                return frame.getInt("exit") to out.toString()
            }
            SystemClock.sleep(20)
        }
        error("job $id did not finish")
    }

    private fun withStore(block: (File) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "browse-${UUID.randomUUID().toString().take(12)}"
        val store = File(context.noBackupFilesDir, "workspaces/$name")
        try {
            check(LocalWorkspace(context).create(name))
            block(store)
        } finally {
            Machines.assertIdle(store)
            check(store.deleteRecursively())
        }
    }
}
