package io.github.mthli.appine

import android.app.ActivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

class WorkspaceJobWorkerTest {
    @Test
    fun acceptsTheLargestCallerArgv() =
        withWorker { worker ->
            // The wrapper's own words are not the caller's: 64 arguments and 16 KiB total must run.
            val args =
                arrayOf(
                    "/bin/sh",
                    "-c",
                    "exit 0",
                    "a".repeat(4096),
                    "b".repeat(4096),
                    "c".repeat(4096),
                    "d".repeat(4024),
                ) +
                    Array(57) { "e" }
            assertEquals(64, args.size)
            assertEquals(16 * 1024, args.sumOf { it.toByteArray().size })
            val frame =
                Reader(worker, "max-argv", args)
                    .until { next, _ -> next.getInt("state") != MachineProtocol.LIVE }
            assertEquals(MachineProtocol.EXITED, frame.getInt("state"))
            assertEquals(0, frame.getInt("exit"))
        }

    @Test
    fun hostMemoryLimitEndsTheGuestHogAndKeepsTheWorker() =
        withWorker { worker ->
            // A phone short of memory lets Android's killer act before the guest's, which is not under test.
            val info = ActivityManager.MemoryInfo()
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
            assumeTrue("needs 1 GiB free", info.availMem - info.threshold > 1024L * 1024 * 1024)
            // The pool's limit arrives with each step; dd's 512 MiB buffer is over it at once, while the
            // worker's own translated code, up to about 70 MiB, stays well under.
            val script = "dd if=/dev/zero of=/dev/null bs=512M count=1000 2>/dev/null; echo rc=${'$'}?"
            val hog = Reader(worker, "hog", arrayOf("/bin/sh", "-c", script), memoryLimit = 256L * 1024 * 1024)
            assertTrue(hog.step().getLong("memoryUsed") > 0)
            val ended = hog.until { next, _ -> next.getInt("state") != MachineProtocol.LIVE }
            assertEquals(MachineProtocol.EXITED, ended.getInt("state"))
            assertEquals("rc=137\n", hog.output.toString())
            val after =
                Reader(worker, "after", arrayOf("/bin/sh", "-c", "exit 3"))
                    .until { next, _ -> next.getInt("state") != MachineProtocol.LIVE }
            assertEquals(3, after.getInt("exit"))
        }

    @Test
    fun stopsDetachedChildWithoutStoppingAnotherJob() =
        withWorker { worker ->
            val detached =
                Reader(
                    worker,
                    "detached",
                    arrayOf(
                        "/bin/sh",
                        "-c",
                        """
                        /usr/bin/setsid /bin/sh -c 'echo child:${'$'}${'$'}; exec sleep 1000' &
                        wait
                        """.trimIndent(),
                    ),
                )
            val other = Reader(worker, "other", arrayOf("/bin/sh", "-c", "echo other-ready; exec sleep 1000"))
            val detachedReady = detached.until { _, text -> text.contains(Regex("child:[0-9]+\n")) }
            assertEquals(MachineProtocol.LIVE, detachedReady.getInt("state"))
            val pid = Regex("child:([0-9]+)").find(detached.output.toString())!!.groupValues[1]
            other.until { _, text -> "other-ready" in text }

            val stopped = detached.until(stop = true) { frame, _ -> frame.getInt("state") == MachineProtocol.STOPPED }
            assertEquals(detached.offset, stopped.getLong("end"))
            assertEquals(MachineProtocol.LIVE, other.step().getInt("state"))
            val probe =
                Reader(worker, "probe", arrayOf("/bin/sh", "-c", "! kill -0 \"${'$'}1\" 2>/dev/null", "probe", pid))
            assertEquals(
                0,
                probe
                    .until {
                        frame,
                        _,
                        ->
                        frame.getInt("state") == MachineProtocol.EXITED
                    }.getInt("exit"),
            )
        }

    @Test
    fun normalExitWaitsForDetachedWorkAndPublishesItsFinalOutput() =
        withWorker { worker ->
            val job =
                Reader(
                    worker,
                    "natural-exit",
                    arrayOf(
                        "/bin/sh",
                        "-c",
                        """
                        /usr/bin/setsid /bin/sh -c 'echo detached-ready; while [ ! -e release ]; do sleep 0.05; done; echo detached-done' &
                        exit 7
                        """.trimIndent(),
                    ),
                )
            val live = job.until { _, text -> "detached-ready" in text }
            assertEquals(MachineProtocol.LIVE, live.getInt("state"))
            Reader(worker, "release", arrayOf("/bin/touch", "release"))
                .until { frame, _ -> frame.getInt("state") == MachineProtocol.EXITED }
            val exited = job.until { frame, _ -> frame.getInt("state") == MachineProtocol.EXITED }
            assertEquals(7, exited.getInt("exit"))
            assertEquals(job.offset, exited.getLong("end"))
            assertTrue(job.output.toString().endsWith("detached-done\n"))
        }

    @Test
    fun drainsWithoutReadersThenReconnectsAtOriginalOffsets() =
        withWorker { worker ->
            val id = "output"
            val first =
                worker.commands.stepJob(
                    id,
                    0,
                    false,
                    arrayOf(
                        "/bin/sh",
                        "-c",
                        """
                        head -c 524288 /dev/zero | tr '\000' x
                        printf 'marker:%s\n' "${'$'}1"
                        touch ready
                        """.trimIndent(),
                        "probe",
                        "a; echo not-executed",
                    ),
                    ".",
                )
            assertEquals(MachineProtocol.LIVE, first.getInt("state"))
            val probe =
                Reader(worker, "proof-of-drain", arrayOf("/bin/sh", "-c", "while [ ! -e ready ]; do sleep 0.05; done"))
            assertEquals(
                0,
                probe
                    .until {
                        frame,
                        _,
                        ->
                        frame.getInt("state") == MachineProtocol.EXITED
                    }.getInt("exit"),
            )

            val reader = Reader(worker, id, null)
            val frame = reader.step()
            assertTrue(frame.getLong("offset") > 0)
            val end = 524288L + "marker:a; echo not-executed\n".length
            val final =
                reader.until { next, _ ->
                    next.getInt("state") == MachineProtocol.EXITED &&
                        reader.offset == end
                }
            assertEquals(end, final.getLong("end"))
            assertTrue(reader.output.toString().endsWith("marker:a; echo not-executed\n"))
        }

    @Test
    fun startsOnlyInARealGuestDirectoryUnderWorkspace() =
        withWorker { worker ->
            val setup = Reader(worker, "init-cwd", arrayOf("/bin/sh", "-c", "mkdir inner; ln -s /tmp alias"))
            assertEquals(
                0,
                setup
                    .until {
                        frame,
                        _,
                        ->
                        frame.getInt("state") == MachineProtocol.EXITED
                    }.getInt("exit"),
            )
            val command = arrayOf("/bin/sh", "-c", "pwd; id -u; grep '^NoNewPrivs:' /proc/self/status")
            val valid = Reader(worker, "cwd", command, "inner")
            assertEquals(
                0,
                valid
                    .until {
                        frame,
                        _,
                        ->
                        frame.getInt("state") == MachineProtocol.EXITED
                    }.getInt("exit"),
            )
            assertTrue(valid.output.toString().startsWith("/workspace/inner\n0\nNoNewPrivs:\t1\n"))
            val symlink = Reader(worker, "symlink-cwd", command, "alias")
            assertEquals(MachineProtocol.LAUNCH_FAILED, symlink.step().getInt("state"))
        }

    @Test
    fun missingJobReplyIsolatedFromOtherJobs() =
        withWorker { worker ->
            val missing = worker.commands.stepJob("never-spawned", 0, false, null, ".")
            assertEquals(MachineProtocol.NO_JOB, missing.getInt("state"))
            val other = Reader(worker, "after-missing", arrayOf("/bin/sh", "-c", "echo still-works"))
            val done = other.until { frame, _ -> frame.getInt("state") == MachineProtocol.EXITED }
            assertEquals(0, done.getInt("exit"))
            assertEquals("still-works\n", other.output.toString())
        }

    @Test
    fun confirmedIsolatedWorkerDeathIsInterruption() =
        withWorker { worker ->
            val reader = Reader(worker, "interrupted", arrayOf("/bin/sh", "-c", "echo ready; exec sleep 1000"))
            reader.until { _, text -> "ready" in text }
            worker.close()
            assertTrue(worker.deathConfirmed)
            assertEquals(WorkspaceJobs.State.INTERRUPTED, WorkspaceJobs.lostContact(worker.deathConfirmed).state)
        }

    @Test
    fun androidRecordsWhyTheIsolatedWorkerEnded() =
        withWorker { worker ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val before = System.currentTimeMillis()
            worker.close()
            assertTrue(worker.deathConfirmed)
            // Interrupted jobs take their reason from this record; it can lag the death.
            val deadline = SystemClock.elapsedRealtime() + 2_000
            var reason = exitReason(context, worker.uid, before)
            while (reason == null && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(100)
                reason = exitReason(context, worker.uid, before)
            }
            assertTrue("no exit record for the isolated worker", reason != null)
        }

    private fun withWorker(block: (Machine) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "job-${UUID.randomUUID().toString().take(12)}"
        val store = File(context.noBackupFilesDir, "workspaces/$name")
        try {
            check(LocalWorkspace(context).create(name))
            Machines.bind(context, store).use {
                it.openJobsIfNeeded(0)
                block(it)
            }
        } finally {
            Machines.assertIdle(store)
            check(store.deleteRecursively())
        }
    }

    private class Reader(
        private val worker: Machine,
        private val id: String,
        private var argv: Array<String>?,
        private val cwd: String = ".",
        private val memoryLimit: Long = 0,
    ) {
        var offset = 0L
            private set
        val output = ByteArrayOutputStream()

        fun step(stop: Boolean = false): Bundle {
            val frame = worker.commands.stepJob(id, offset, stop, argv, cwd, memoryLimit)
            argv = null
            val bytes = requireNotNull(frame.getByteArray("output"))
            offset = frame.getLong("offset") + bytes.size
            output.write(bytes)
            return frame
        }

        fun until(
            stop: Boolean = false,
            done: (Bundle, String) -> Boolean,
        ): Bundle {
            val deadline = SystemClock.elapsedRealtime() + 6_000
            while (SystemClock.elapsedRealtime() < deadline) {
                val frame = step(stop)
                if (done(frame, output.toString())) return frame
                SystemClock.sleep(20)
            }
            error("No expected update at offset $offset")
        }
    }
}
