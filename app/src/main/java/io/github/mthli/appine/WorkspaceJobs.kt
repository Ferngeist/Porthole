package io.github.mthli.appine

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS

/** One host-owned lifetime, independent of client Binder sessions. */
internal class WorkspaceJobs private constructor(
    private val context: Application,
) {
    enum class StartCode {
        ACCEPTED,
        ACTIVATION_REQUIRED,
        BATTERY_EXEMPTION_REQUIRED,
        INVALID_ARGUMENT,
        BUSY,
        FAILED,
    }

    enum class State(
        val terminal: Boolean = false,
    ) {
        STARTING,
        RUNNING,
        STOPPING,
        UNREACHABLE,
        EXITED(true),
        STOPPED(true),
        INTERRUPTED(true),
        FAILED(true),
    }

    data class Start(
        val code: StartCode,
        val jobId: String? = null,
    )

    data class Status(
        val state: State,
        val exitCode: Int? = null,
        val finalOffset: Long? = null,
        val reason: String? = null,
    )

    data class Output(
        val bytes: ByteArray,
        val nextOffset: Long,
        val gap: Boolean,
    )

    data class Row(
        val jobId: String,
        val workspaceName: String,
        val status: Status,
        val output: String,
        val canRunAgain: Boolean,
        val keepRunning: Boolean,
    )

    private class Job(
        val id: String,
        val workspaceId: String,
        val name: String,
        val command: List<String>,
        val cwd: String,
        val admittedAt: Long,
        /** The keep-running command this run belongs to; cleared once a later run takes over or it is stopped. */
        var keepId: String? = null,
    ) : JobProgress() {
        val startedAt = SystemClock.elapsedRealtime()
        var argv: Array<String>? = null
        val output = WorkspaceJobTail(HOST_TAIL)
        var dispatched = false
        var restored = false
        var outputSavedAt = 0L
    }

    /** One workspace's worker binding and the loop that steps its live jobs; ends when none are left. */
    private inner class Generation(
        val workspaceId: String,
        val store: File,
    ) {
        @Volatile var worker: WorkspaceWorker? = null
        var closing = false
        private val started = System.currentTimeMillis()

        /** The worker's memory in use at its last step, for the other workspaces' share of the pool. */
        @Volatile var memoryUsed = 0L

        private fun memoryLimit(): Long =
            synchronized(this@WorkspaceJobs) {
                sharedMemoryLimit(pool.size(), generations.values.filter { it !== this }.map { it.memoryUsed })
            }

        val forget = mutableSetOf<String>()

        /** Open streams hold the machine up after its last command ends, until they drain or close. */
        val streams = WorkspacePortStreams()

        fun tick() {
            val (batch, ending) = synchronized(this@WorkspaceJobs) { nextBatch().let { it to closing } }
            if (ending) {
                close()
                return
            }
            val worker = workerFor(batch) ?: return
            if (worker.deathConfirmed) {
                interrupt(worker)
                schedule()
                return
            }
            try {
                worker.openJobsIfNeeded(memoryLimit())
                for (id in forget) worker.forgetJob(id)
                forget.clear()
                for (job in batch) {
                    val step = synchronized(this@WorkspaceJobs) { nextStep(job) } ?: continue
                    val reply = worker.stepJob(job.id, step.offset, step.stop, step.argv, job.cwd, memoryLimit())
                    memoryUsed = reply.getLong("memoryUsed", memoryUsed)
                    synchronized(this@WorkspaceJobs) { ingest(job, reply) }
                }
            } catch (_: Exception) {
                synchronized(this@WorkspaceJobs) {
                    if (worker.deathConfirmed) {
                        interrupt(worker)
                    } else {
                        live().forEach { it.status = lostContact(false) }
                    }
                }
            }
            schedule()
        }

        /** Settles never-dispatched stops, then returns the live jobs; empty once the generation closes. */
        private fun nextBatch(): List<Job> {
            if (!closing) {
                live().filter { it.stop && !it.dispatched }.forEach {
                    finish(it, Status(State.STOPPED, finalOffset = 0L))
                }
                closing = live().isEmpty() && streams.isEmpty
            }
            if (!closing) wake.keep()
            return if (closing) emptyList() else live()
        }

        /** The generation's worker, bound on first use; a bind failure fails [batch] and retries later. */
        private fun workerFor(batch: List<Job>): WorkspaceWorker? =
            this.worker ?: try {
                WorkspaceWorker.assertIdle(store)
                WorkspaceWorker.bind(context, store).also { this.worker = it }
            } catch (_: Exception) {
                synchronized(this@WorkspaceJobs) { batch.forEach { finish(it, Status(State.FAILED, finalOffset = 0)) } }
                schedule()
                null
            }

        /** Claims [job] for one worker step, or null when it is settled or stopped before dispatch. */
        private fun nextStep(job: Job): Step? {
            if (closing || job.status.state.terminal) return null
            if (job.stop && !job.dispatched) {
                finish(job, Status(State.STOPPED, finalOffset = 0))
                return null
            }
            job.dispatched = true
            return Step(job.output.end, job.stop, job.argv)
        }

        private fun ingest(
            job: Job,
            reply: Bundle,
        ) {
            val bytes = requireNotNull(reply.getByteArray("output"))
            val offset = reply.getLong("offset", -1)
            val state = reply.getInt("state")
            check(bytes.size <= WorkerJobProtocol.CHUNK && offset >= job.output.end)
            job.output.append(offset, bytes)
            // Saved now and then, so a job cut short by this process's death still shows its last output.
            val now = SystemClock.elapsedRealtime()
            if (bytes.isNotEmpty() && now - job.outputSavedAt >= OUTPUT_SAVE_MS) {
                job.outputSavedAt = now
                history.edit { putString(job.id, entry(job)) }
            }
            job.argv = null // The live generation now owns the immutable admission.
            if (state != WorkerJobProtocol.LIVE && job.output.end == reply.getLong("end", -1)) {
                val status =
                    when (state) {
                        WorkerJobProtocol.EXITED ->
                            reply.getInt("exit").let { exit ->
                                Status(State.EXITED, exit, job.output.end, killedReason(exit, pool.size()))
                            }
                        WorkerJobProtocol.STOPPED -> Status(State.STOPPED, finalOffset = job.output.end)
                        WorkerJobProtocol.LAUNCH_FAILED -> Status(State.FAILED, finalOffset = job.output.end)
                        else -> error("Unexpected worker job state")
                    }
                finish(job, status)
                forget.add(job.id)
            } else {
                job.contactRestored()
            }
        }

        /** Ends the live jobs; when [died] ended on its own, Android's exit record later says why. */
        private fun interrupt(died: WorkspaceWorker? = null) {
            val ended =
                synchronized(this@WorkspaceJobs) {
                    closing = true
                    streams.closeAll()
                    live().onEach { finish(it, lostContact(true).copy(reason = serviceStopped)) }.map { it.id }
                }
            if (died != null && ended.isNotEmpty()) explain(ended, died.uid, 0)
        }

        private fun explain(
            ids: List<String>,
            uid: Int,
            attempt: Int,
        ) {
            val reason = runCatching { exitReason(context, uid, started) }.getOrNull()
            if (reason != null) {
                synchronized(this@WorkspaceJobs) { ids.mapNotNull(jobs::get).forEach { annotate(it, reason) } }
            } else if (attempt < EXIT_LOOKUPS) {
                executor.schedule({ explain(ids, uid, attempt + 1) }, EXIT_LOOKUP_MS, MILLISECONDS)
            }
        }

        private fun close() {
            try {
                worker?.close()
            } catch (_: Exception) {
                if (worker?.deathConfirmed == true) {
                    interrupt()
                } else {
                    synchronized(this@WorkspaceJobs) { live().forEach { it.status = lostContact(false) } }
                }
                schedule()
                return
            }
            synchronized(this@WorkspaceJobs) {
                interrupt()
                generations.remove(workspaceId)
                if (generations.isEmpty()) {
                    idleUntil = SystemClock.elapsedRealtime() + IDLE_MS
                    wake.release()
                }
            }
        }

        private fun live(): List<Job> =
            jobs.values.filter { it.workspaceId == workspaceId && !it.status.state.terminal }

        private fun schedule() {
            executor.schedule({ tick() }, POLL_MS, MILLISECONDS)
        }
    }

    private inner class Admission {
        /** The first reason a start cannot be admitted, checked in the published order; null admits it. */
        fun refuseStart(
            workspaceId: String,
            args: Array<String>,
            cwd: String,
            existing: Generation?,
        ): StartCode? =
            when {
                args.size !in 1..WorkerJobProtocol.MAX_ARGUMENTS -> StartCode.INVALID_ARGUMENT
                !WorkerJobProtocol.valid(args, cwd) -> StartCode.INVALID_ARGUMENT
                foreground == null -> StartCode.ACTIVATION_REQUIRED
                existing?.closing == true || existing?.worker?.deathConfirmed == true -> StartCode.BUSY
                existing == null && generations.size >= MAX_WORKSPACES -> StartCode.BUSY
                jobs.values.count { !it.status.state.terminal && it.workspaceId == workspaceId } >=
                    MAX_LIVE_PER_WORKSPACE -> StartCode.BUSY
                else -> null
            }

        /**
         * Durably records [job] before it is admitted, evicting the oldest terminal entry when the
         * history is full. Returns false, with history unchanged, when the disk commit fails.
         */
        fun recordAdmission(job: Job): Boolean {
            val evict = if (jobs.size >= HISTORY_ENTRIES) jobs.values.first { it.status.state.terminal } else null
            val update = history.edit().putString(job.id, entry(job))
            if (evict != null) update.remove(evict.id)
            if (!update.commit()) {
                // SharedPreferences changes its in-memory snapshot even when disk commit fails.
                history.edit {
                    remove(job.id)
                    if (evict != null) putString(evict.id, entry(evict))
                }
                return false
            }
            if (evict != null) jobs.remove(evict.id)
            return true
        }
    }

    private val admission = Admission()
    private val keepRunning = KeepRunningStore(context)

    /** Test hook: the isolated workers by workspace. */
    internal val liveWorkers: Map<String, JobWorker>
        @Synchronized get() = generations.mapNotNull { (id, generation) -> generation.worker?.let { id to it } }.toMap()
    private val history = context.getSharedPreferences("workspace-job-history-v3", Context.MODE_PRIVATE)
    private val jobs = linkedMapOf<String, Job>()
    private val generations = mutableMapOf<String, Generation>()
    private val executor = ScheduledThreadPoolExecutor(MAX_WORKSPACES)
    internal val restarts =
        KeepRunningRestarts(
            keepRunning,
            executor,
            directory = { runCatching { LocalWorkspace(context).existing(it) }.getOrNull() },
            admit = { command, dir -> start(command.workspaceId, dir, command.argv, command.cwd, command).code },
            untrack = { id ->
                synchronized(this) { jobs.values.filter { it.keepId == id }.forEach { it.keepId = null } }
            },
            tracked = { synchronized(this) { jobs.values.mapNotNull { it.keepId }.toSet() } },
        )
    private var foreground: WorkspaceJobService? = null
    private var idleUntil = 0L
    private val wake = JobWakeLock(context)

    private val pool = MemoryPool(context) { generations.values.sumOf { it.memoryUsed } }
    private var serviceStopped: String? = null

    init {
        history.all
            .map { (id, entry) -> restore(id, JSONObject(entry as String)) }
            .sortedBy { it.admittedAt }
            .forEach { jobs[it.id] = it }
    }

    /** A saved entry without a terminal state was cut short by the death of this app's process. */
    private fun restore(
        id: String,
        saved: JSONObject,
    ): Job {
        val argv = saved.getJSONArray("argv")
        val job =
            Job(
                id,
                saved.getString("workspace"),
                saved.getString("name"),
                List(argv.length(), argv::getString),
                saved.getString("cwd"),
                saved.getLong("admitted"),
            )
        val end = saved.optLongOrNull("end")
        val tail = saved.optString("tail").toByteArray()
        job.output.append(maxOf(0L, (end ?: tail.size.toLong()) - tail.size), tail)
        val state = saved.optString("state").takeIf { it.isNotEmpty() }?.let { State.valueOf(it) }
        val reason = if (state == null) previousDeath(job.admittedAt) else saved.optStringOrNull("reason")
        job.status = Status(state ?: State.INTERRUPTED, saved.optIntOrNull("exit"), end, reason)
        job.restored = true
        if (state == null) history.edit { putString(id, entry(job)) }
        return job
    }

    private fun previousDeath(since: Long): String? =
        runCatching { exitReason(context, Process.myUid(), since, Process.myPid()) }
            .getOrNull()
            ?.let(::exitReasonText)

    fun activation(): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, WorkspaceJobActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )

    fun start(
        workspaceId: String,
        store: File,
        argv: List<String>,
        cwd: String,
        keepRunning: Boolean = false,
    ): Start {
        if (keepRunning && !ignoresBatteryOptimizations(context)) {
            return Start(StartCode.BATTERY_EXEMPTION_REQUIRED)
        }
        val keep = if (keepRunning) KeepRunningCommand(UUID.randomUUID().toString(), workspaceId, argv, cwd) else null
        return start(workspaceId, store, argv, cwd, keep)
    }

    /**
     * Admits one run. A [keep] that is not yet saved is saved first, so what is admitted comes back
     * after a restart; a restart of a saved one passes it already saved.
     */
    @Synchronized
    private fun start(
        workspaceId: String,
        store: File,
        argv: List<String>,
        cwd: String,
        keep: KeepRunningCommand?,
    ): Start {
        val args = argv.toTypedArray()
        val existing = generations[workspaceId]
        admission.refuseStart(workspaceId, args, cwd, existing)?.let { return Start(it) }
        val fresh = keep != null && keepRunning.get(keep.id) == null
        if (fresh && !keepRunning.save(keep!!)) return Start(StartCode.FAILED)
        val id = UUID.randomUUID().toString()
        val job = Job(id, workspaceId, store.name, argv, cwd, System.currentTimeMillis(), keep?.id)
        job.argv = args
        if (!admission.recordAdmission(job)) {
            if (fresh) keepRunning.remove(keep!!.id)
            return Start(StartCode.FAILED)
        }
        if (keep != null) jobs.values.filter { it.keepId == keep.id }.forEach { it.keepId = null }
        jobs[id] = job
        wake.keep()
        if (existing == null) {
            val generation = Generation(workspaceId, store)
            generations[workspaceId] = generation
            executor.execute { generation.tick() }
        }
        return Start(StartCode.ACCEPTED, id)
    }

    @Synchronized
    fun isActive(): Boolean = foreground != null

    /** Streams to the guest ports of the workspaces' running machines. */
    inner class Ports {
        /**
         * A stream to the guest's loopback [port] in the workspace's running machine, which any
         * command may have started. It ends with the listener, the commands or the machine, and
         * the machine stays up while it is open. Blocks on the worker, so never call it on the main thread.
         */
        fun open(
            workspaceId: String,
            port: Int,
        ): ParcelFileDescriptor {
            // Reserved under the lock that decides closing, so the machine cannot close under the stream.
            val (worker, streams, ends) =
                synchronized(this@WorkspaceJobs) {
                    val generation = generations[workspaceId]?.takeIf { !it.closing }
                    val worker = generation?.worker?.takeIf { !it.deathConfirmed }
                    if (generation == null || worker == null || port !in 1..WorkspacePortUri.MAX_PORT) {
                        throw FileNotFoundException("The workspace has no running machine or the port is invalid")
                    }
                    Triple(worker, generation.streams, generation.streams.reserve())
                }
            return streams.connect(ends, worker, port)
        }
    }

    val ports = Ports()

    @Synchronized
    fun list(): List<Row> =
        jobs.values
            .map {
                Row(
                    it.id,
                    it.name,
                    it.status,
                    tail(it),
                    it.status.state.terminal && it.command.isNotEmpty(),
                    it.keepId != null,
                )
            }.asReversed()

    /** Starts a finished or interrupted job's command again in the same workspace and directory. */
    fun runAgain(jobId: String): Start {
        val job = synchronized(this) { jobs[jobId] } ?: return Start(StartCode.INVALID_ARGUMENT)
        val store =
            try {
                LocalWorkspace(context).existing(job.workspaceId)
            } catch (_: IllegalStateException) {
                return Start(StartCode.FAILED)
            }
        return start(job.workspaceId, store, job.command, job.cwd)
    }

    /** The last [SHOWN_TAIL] retained bytes; a split UTF-8 sequence at the start decodes as U+FFFD. */
    private fun tail(job: Job): String =
        job.output
            .read(maxOf(0L, job.output.end - SHOWN_TAIL), SHOWN_TAIL)
            .bytes
            .toString(Charsets.UTF_8)

    @Synchronized
    fun stopFromHost(jobId: String) {
        val job = jobs[jobId] ?: return
        // Stopping is the only thing that ends keep running; clear it before the run can end and restart.
        job.keepId?.let(keepRunning::remove)
        job.keepId = null
        job.requestStop()
    }

    @Synchronized
    fun foregroundStarted(service: WorkspaceJobService) {
        foreground = service
        serviceStopped = null
        idleUntil = SystemClock.elapsedRealtime() + IDLE_MS
    }

    @Synchronized
    fun stopWhenIdle(service: WorkspaceJobService) {
        val idle = generations.isEmpty() && SystemClock.elapsedRealtime() >= idleUntil
        // Waiting out a restart's backoff keeps the service up, so the command comes back.
        if (foreground == service && idle && keepRunning.all().isEmpty()) {
            foreground = null
            if (!service.stopSelfResult(service.latestStartId)) foreground = service
        }
    }

    @Synchronized
    fun foregroundDestroyed(service: WorkspaceJobService) {
        if (foreground != service) return
        foreground = null
        // The service only stops itself once idle, so live jobs mean Android stopped it.
        if (generations.isNotEmpty()) serviceStopped = SERVICE_STOPPED
        generations.values.forEach { it.closing = true }
    }

    private data class Step(
        val offset: Long,
        val stop: Boolean,
        val argv: Array<String>?,
    )

    private fun finish(
        job: Job,
        status: Status,
    ) {
        job.argv = null
        job.status = status
        history.edit { putString(job.id, entry(job)) }
        job.keepId?.takeUnless { job.stop }?.let {
            restarts.schedule(it, SystemClock.elapsedRealtime() - job.startedAt)
        }
    }

    private fun annotate(
        job: Job,
        reason: Int,
    ) {
        job.status = job.status.copy(reason = exitReasonText(reason))
        history.edit { putString(job.id, entry(job)) }
    }

    private fun entry(job: Job): String =
        JSONObject()
            .put("workspace", job.workspaceId)
            .put("name", job.name)
            .put("argv", JSONArray(job.command))
            .put("cwd", job.cwd)
            .put("admitted", job.admittedAt)
            .put("state", if (job.status.state.terminal) job.status.state.name else "")
            .put("exit", job.status.exitCode ?: JSONObject.NULL)
            .put("end", job.status.finalOffset ?: JSONObject.NULL)
            .put("reason", job.status.reason ?: JSONObject.NULL)
            .put("tail", tail(job))
            .toString()

    companion object {
        @Volatile private var instance: WorkspaceJobs? = null

        fun get(context: Context): WorkspaceJobs =
            instance ?: synchronized(this) {
                instance ?: WorkspaceJobs(context.applicationContext as Application).also { instance = it }
            }

        /**
         * A worker may use what the others leave of [pool], and never less than an equal share: when
         * the pool runs out, only a workspace above its equal share is over its limit and loses a program.
         */
        internal fun sharedMemoryLimit(
            pool: Long,
            othersUsed: List<Long>,
        ): Long = maxOf(pool - othersUsed.sum(), pool / (othersUsed.size + 1))

        internal fun lostContact(deathConfirmed: Boolean): Status =
            Status(if (deathConfirmed) State.INTERRUPTED else State.UNREACHABLE)

        private const val MAX_WORKSPACES = 4
        private const val MAX_LIVE_PER_WORKSPACE = 8
        private const val HISTORY_ENTRIES = 64
        private const val HOST_TAIL = 128 * 1024
        private const val SHOWN_TAIL = 4 * 1024
        private const val IDLE_MS = 30_000L
        private const val POLL_MS = 40L
        private const val OUTPUT_SAVE_MS = 5_000L
        private const val SERVICE_STOPPED =
            "Android stopped Porthole's background jobs. Allow background running to keep them going."
        private const val EXIT_LOOKUPS = 10
        private const val EXIT_LOOKUP_MS = 200L

        private fun JSONObject.optLongOrNull(key: String): Long? = if (isNull(key)) null else getLong(key)

        private fun JSONObject.optIntOrNull(key: String): Int? = if (isNull(key)) null else getInt(key)

        private fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else getString(key)
    }

    internal open class JobProgress {
        var status = Status(State.STARTING)
        var stop = false
            private set

        fun requestStop(): Status {
            if (!status.state.terminal) {
                stop = true
                if (status.state != State.UNREACHABLE) status = Status(State.STOPPING)
            }
            return status
        }

        fun contactRestored() {
            if (!status.state.terminal) status = Status(if (stop) State.STOPPING else State.RUNNING)
        }
    }
}
