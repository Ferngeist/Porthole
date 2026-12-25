package io.github.mthli.appine

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeoutException

/** One host-owned lifetime, independent of client Binder sessions. */
internal class WorkspaceJobs private constructor(
    private val context: Application,
) {
    enum class StartCode {
        ACCEPTED,
        ACTIVATION_REQUIRED,
        NOTIFICATIONS_REQUIRED,
        BATTERY_EXEMPTION_REQUIRED,
        SERVICE_UNAVAILABLE,
        INVALID_ARGUMENT,
        BUSY,
        FAILED,
        STALE,
        NOT_GRANTED,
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
        val keepId: String? = null,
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
        val keepRunning: Boolean,
        val owner: AppOwner? = null,
        /** A saved keep-running command with no run in the current history yet. */
        val pending: Boolean = false,
        /** Stable keep-running command id; Stop must use it because a restart changes [jobId]. */
        val keepId: String? = null,
        val command: List<String> = emptyList(),
        /** Wall-clock times; a pending command has neither, and a run cut short by Porthole's death has no end. */
        val startedAt: Long? = null,
        val endedAt: Long? = null,
    )

    data class Located(
        val workspaceId: String,
        val owner: AppOwner?,
    )

    data class CommandRead(
        val state: State,
        val offset: Long,
        val bytes: ByteArray,
        val exitCode: Int?,
    )

    private class Job(
        val id: String,
        val workspaceId: String,
        val name: String,
        val command: List<String>,
        val cwd: String,
        val admittedAt: Long,
        keepId: String? = null,
        val owner: AppOwner? = null,
    ) : JobProgress() {
        /** The keep-running command this run was admitted for; kept after a restart takes over. */
        val savedKeepId: String? = keepId

        /** The keep-running command this run currently belongs to; cleared once a later run takes over or it is stopped. */
        var keepId: String? = keepId
        val startedAt = SystemClock.elapsedRealtime()
        var argv: Array<String>? = null
        val output = WorkspaceJobTail(HOST_TAIL)
        var dispatched = false
        var restored = false
        var outputSavedAt = 0L
        var launch = Launch.NOT_STARTED
        var generation: Generation? = null
        var endedAt: Long? = null
        private var shown = ""
        private var shownEnd = 0L

        /**
         * The last [SHOWN_TAIL] retained bytes, decoded again only after new output; a split UTF-8 sequence at
         * the start decodes as U+FFFD.
         */
        fun tail(): String {
            if (shownEnd != output.end) {
                shownEnd = output.end
                shown = output.read(maxOf(0L, shownEnd - SHOWN_TAIL), SHOWN_TAIL).bytes.toString(Charsets.UTF_8)
            }
            return shown
        }
    }

    /** How far a job's first launch has got; anything but a reply-confirmed launch is uncertain. */
    private enum class Launch {
        NOT_STARTED,
        UNCERTAIN,
        CONFIRMED,
    }

    /** Shared completion for one workspace's revocation: sweeps start it, Detach joins it. */
    internal inner class Revocation(
        private val workspaceId: String,
    ) {
        private val done = CompletableFuture<Unit>()
        private var pending = 0
        private var started = false
        private val work = mutableListOf<() -> Boolean>()
        private val killing = mutableSetOf<Any>()

        /** Repeats [kill] until it confirms that [target], a generation or a stopping job, has ended. */
        internal fun addKill(
            target: Any,
            kill: () -> Boolean,
        ) {
            synchronized(this@WorkspaceJobs) {
                if (!killing.add(target)) return
                pending++
                if (started) revoker.execute { run(kill) } else work.add(kill)
            }
        }

        internal fun start() {
            val queued =
                synchronized(this@WorkspaceJobs) {
                    if (started) return
                    started = true
                    work.toList().also { work.clear() }
                }
            for (kill in queued) revoker.execute { run(kill) }
        }

        private fun run(kill: () -> Boolean) {
            val confirmed =
                try {
                    kill()
                } catch (_: Exception) {
                    false
                }
            if (!confirmed) {
                revoker.schedule({ run(kill) }, KILL_RETRY_MS, MILLISECONDS)
                return
            }
            val finished =
                synchronized(this@WorkspaceJobs) {
                    pending--
                    if (pending == 0) {
                        if (revocations[workspaceId] === this) revocations.remove(workspaceId)
                        true
                    } else {
                        false
                    }
                }
            if (finished) done.complete(Unit)
        }

        /** Waits up to [timeoutMs] for completion; false while incomplete or interrupted. */
        fun await(timeoutMs: Long): Boolean =
            try {
                done.get(timeoutMs, MILLISECONDS)
                true
            } catch (_: TimeoutException) {
                false
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } catch (_: ExecutionException) {
                true
            }
    }

    /** One workspace's worker binding and the loop that steps its live jobs; ends when none are left. */
    private inner class Generation(
        val workspaceId: String,
        val store: File,
    ) {
        @Volatile var worker: Machine? = null
        var closing = false

        @Volatile var fenced = false
        private var acquiring = false
        private val started = System.currentTimeMillis()

        /** The worker's memory in use at its last step, for the other workspaces' share of the pool. */
        @Volatile var memoryUsed = 0L

        /** When the worker first missed a request it has not answered since; null while it answers. */
        var silentSince: Long? = null

        private val memoryLimit: Long
            get() =
                synchronized(this@WorkspaceJobs) {
                    sharedMemoryLimit(
                        pool.size(),
                        generations.values.filter { it !== this }.map { it.memoryUsed },
                    )
                }

        val forget = mutableSetOf<String>()

        /** Open streams hold the machine up after its last command ends, until they drain or close. */
        val streams = WorkspacePortStreams()

        fun tick() {
            val state =
                synchronized(this@WorkspaceJobs) {
                    if (fenced) null else nextBatch().let { it to closing }
                }
            if (state == null) return
            val (batch, ending) = state
            if (ending) {
                close()
                return
            }
            val worker = workerFor(batch) ?: return
            if (worker.deathConfirmed) {
                interrupt(worker)
                executor.schedule({ tick() }, POLL_MS, MILLISECONDS)
                return
            }
            try {
                worker.openJobsIfNeeded(memoryLimit)
                for (id in forget) worker.commands.forgetJob(id)
                forget.clear()
                for (job in batch) {
                    step(job, worker)?.let { memoryUsed = it }
                }
            } catch (_: Exception) {
                stepLost(worker)
            }
            if (!fenced) executor.schedule({ tick() }, POLL_MS, MILLISECONDS)
        }

        private fun stepLost(worker: Machine) {
            if (fenced) return
            synchronized(this@WorkspaceJobs) {
                if (fenced) return
                if (worker.deathConfirmed) {
                    interrupt(worker)
                } else {
                    silentSince = silentSince ?: SystemClock.elapsedRealtime()
                    live.forEach { it.status = lostContact(false) }
                }
            }
        }

        /** Runs one worker step for [job]; launch state is recorded under the jobs lock. */
        private fun step(
            job: Job,
            worker: Machine,
        ): Long? {
            val step = synchronized(this@WorkspaceJobs) { nextStep(job) } ?: return null
            val reply =
                worker.commands.stepJob(
                    job.id,
                    step.offset,
                    step.stop,
                    step.argv,
                    job.cwd,
                    memoryLimit,
                ) {
                    synchronized(this@WorkspaceJobs) {
                        if (job.launch == Launch.UNCERTAIN) job.launch = Launch.CONFIRMED
                    }
                }
            val used = runCatching { reply.getLong("memoryUsed", memoryUsed) }.getOrDefault(memoryUsed)
            synchronized(this@WorkspaceJobs) {
                silentSince = null
                try {
                    ingest(job, reply)
                } catch (_: Exception) {
                    settleUnusable(job, stopped = false)
                }
            }
            return used
        }

        /** Settles never-dispatched stops, then returns the live jobs; empty once the generation closes. */
        private fun nextBatch(): List<Job> {
            if (!closing) {
                live.filter { it.stop && !it.dispatched }.forEach {
                    finish(it, Status(State.STOPPED, finalOffset = 0L))
                }
                closing = live.isEmpty() && streams.isEmpty
            }
            if (!closing) wake.keep()
            return if (closing) emptyList() else live
        }

        /** The generation's worker, bound on first use. A bind failure fails [batch]; a closing reservation defers. */
        private fun workerFor(batch: List<Job>): Machine? {
            this.worker?.let { return it }
            synchronized(this@WorkspaceJobs) {
                if (fenced || closing || acquiring) return null
                acquiring = true
            }
            val machine =
                try {
                    Machines.acquireOrDefer(context, store)
                } catch (_: Exception) {
                    acquireFailed(batch)
                    null
                }
            if (machine == null) {
                synchronized(this@WorkspaceJobs) { acquiring = false }
                if (!fenced) executor.schedule({ tick() }, POLL_MS, MILLISECONDS)
                return null
            }
            val accepted =
                synchronized(this@WorkspaceJobs) {
                    if (fenced) Machines.fence(machine)
                    worker = machine
                    acquiring = false
                    !fenced && !closing
                }
            if (!accepted && !fenced) executor.schedule({ tick() }, POLL_MS, MILLISECONDS)
            return if (accepted) machine else null
        }

        private fun acquireFailed(batch: List<Job>) {
            synchronized(this@WorkspaceJobs) {
                if (!fenced && !closing) batch.forEach { finish(it, Status(State.FAILED, finalOffset = 0)) }
                acquiring = false
            }
        }

        /** Claims [job] for one worker step, or null when it is settled or stopped before dispatch. */
        private fun nextStep(job: Job): Step? {
            if (closing || fenced || job.status.state.terminal) return null
            if (job.stop && !job.dispatched) {
                finish(job, Status(State.STOPPED, finalOffset = 0))
                return null
            }
            if (job.argv != null && job.launch == Launch.NOT_STARTED) job.launch = Launch.UNCERTAIN
            job.dispatched = true
            return Step(job.output.end, job.stop, job.argv)
        }

        private fun ingest(
            job: Job,
            reply: Bundle,
        ) {
            val bytes = reply.getByteArray("output")
            val state = reply.getInt("state")
            val offset = reply.getLong("offset", -1)
            val stopped = state == MachineProtocol.NO_JOB && job.stop
            if (bytes == null || bytes.size > MachineProtocol.CHUNK) {
                settleUnusable(job, stopped)
                return
            }
            val valid = state in VALID_STATES && offset >= job.output.end
            if (!valid) {
                settleUnusable(job, stopped)
                return
            }
            job.output.append(offset, bytes)
            // Saved now and then, so a job cut short by this process's death still shows its last output.
            val now = SystemClock.elapsedRealtime()
            if (bytes.isNotEmpty() && now - job.outputSavedAt >= OUTPUT_SAVE_MS) {
                job.outputSavedAt = now
                history.edit { putString(job.id, entry(job)) }
            }
            job.argv = null // The live generation now owns the immutable admission.
            if (state != MachineProtocol.LIVE && job.output.end == reply.getLong("end", -1)) {
                val status =
                    when (state) {
                        MachineProtocol.EXITED ->
                            reply.getInt("exit").let { exit ->
                                Status(State.EXITED, exit, job.output.end, killedReason(exit, pool.size()))
                            }
                        MachineProtocol.STOPPED -> Status(State.STOPPED, finalOffset = job.output.end)
                        else -> Status(State.FAILED, finalOffset = job.output.end)
                    }
                finish(job, status)
                forget.add(job.id)
            } else {
                job.contactRestored()
            }
        }

        /** A missing or malformed reply settles only that job; other jobs in the batch continue. */
        private fun settleUnusable(
            job: Job,
            stopped: Boolean,
        ) {
            val state = if (stopped) State.STOPPED else State.FAILED
            finish(job, Status(state, finalOffset = job.output.end))
            forget.add(job.id)
        }

        /** Suspends all of this generation's live jobs before they are reported interrupted. */
        private fun interrupt(died: Machine? = null) {
            val ended =
                synchronized(this@WorkspaceJobs) {
                    closing = true
                    streams.closeAll()
                    live.onEach { finish(it, lostContact(true).copy(reason = serviceStopped)) }.map { it.id }
                }
            if (died != null && ended.isNotEmpty()) explain(ended, died.uid, 0)
        }

        /** Ends the generation only once worker teardown is complete; false asks revocation to retry. */
        @Synchronized
        fun kill(): Boolean {
            fenced = true
            val machine = worker
            if (machine == null) {
                val busy = synchronized(this@WorkspaceJobs) { acquiring }
                if (busy) return false
                end()
                return true
            }
            Machines.fence(machine)
            val complete =
                try {
                    machine.closeStep()
                } catch (_: Exception) {
                    // Teardown may still have completed before reporting a broker failure.
                    try {
                        machine.isClosed && machine.closeStep()
                    } catch (_: Exception) {
                        false
                    }
                }
            if (!complete) return false
            end(machine)
            return true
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
            val machine = worker
            val abnormal =
                synchronized(this@WorkspaceJobs) { live.isNotEmpty() || !streams.isEmpty } ||
                    machine?.deathConfirmed == true
            if (machine == null || !abnormal) {
                end()
                if (machine != null) release(machine)
                return
            }
            val complete =
                try {
                    machine.closeStep()
                } catch (_: Exception) {
                    if (worker?.deathConfirmed == true) {
                        interrupt()
                    } else {
                        synchronized(this@WorkspaceJobs) { live.forEach { it.status = lostContact(false) } }
                    }
                    false
                }
            if (!complete) {
                executor.schedule({ tick() }, POLL_MS, MILLISECONDS)
                return
            }
            end()
        }

        private fun release(machine: Machine) {
            try {
                machine.releaseStep()
            } catch (_: Exception) {
                // Machines keeps the entry's teardown retry owner alive after a failed release.
            }
        }

        private fun end(died: Machine? = null) {
            interrupt(died)
            synchronized(this@WorkspaceJobs) {
                if (generations[workspaceId] === this) generations.remove(workspaceId)
                if (generations.isEmpty()) {
                    idleUntil = SystemClock.elapsedRealtime() + IDLE_MS
                    wake.release()
                }
            }
        }

        private val live: List<Job>
            get() = jobs.values.filter { it.generation === this && !it.status.state.terminal }
    }

    /** Follows each requested stop until its command has ended, even if the worker never answers. */
    private inner class Stops {
        fun requestLocked(job: Job) {
            job.requestStop()
            val generation = job.generation ?: return
            val revocation = revocations.getOrPut(job.workspaceId) { Revocation(job.workspaceId) }
            revocation.addKill(job) { ended(job, generation) }
            revocation.start()
        }

        /**
         * True once [job] has ended. A worker that answers ends it with a normal stop; one that stays
         * silent is killed, which also ends the workspace's other commands.
         */
        private fun ended(
            job: Job,
            generation: Generation,
        ): Boolean {
            val silent =
                synchronized(this@WorkspaceJobs) {
                    if (job.status.state.terminal) return true
                    val since = generation.silentSince
                    generation.fenced || (since != null && SystemClock.elapsedRealtime() - since >= SILENCE_MS)
                }
            return silent && generation.kill()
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
                args.size !in 1..MachineProtocol.MAX_ARGUMENTS -> StartCode.INVALID_ARGUMENT
                !MachineProtocol.valid(args, cwd) -> StartCode.INVALID_ARGUMENT
                workspaceId in blockedWorkspaces -> StartCode.BUSY
                foreground.value == null -> StartCode.ACTIVATION_REQUIRED
                existing?.closing == true || existing?.fenced == true || existing?.worker?.deathConfirmed == true ->
                    StartCode.BUSY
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
    private val stops = Stops()
    private val keepRunning = KeepRunningStore(context)

    /** The isolated workers by workspace. */
    internal val liveWorkers: Map<String, Machine>
        @Synchronized get() = generations.mapNotNull { (id, generation) -> generation.worker?.let { id to it } }.toMap()

    /** What holds the phone's memory now, by workspace; cheaper than [list], which carries output. */
    val usage: JobsUsage
        @Synchronized get() {
            val live = jobs.values.filter { !it.status.state.terminal }
            val liveKeeps = live.mapNotNullTo(mutableSetOf()) { it.keepId }
            val waiting = keepRunning.all().filter { it.id !in liveKeeps }
            val workspaces =
                (generations.keys + waiting.map { it.workspaceId }).sorted().map { id ->
                    val generation = generations[id]
                    WorkspaceUsage(
                        workspaceId = id,
                        running = live.count { it.workspaceId == id },
                        waiting = waiting.count { it.workspaceId == id },
                        connected = generation?.streams?.isEmpty == false,
                        memoryUsed = generation?.memoryUsed ?: 0L,
                    )
                }
            return JobsUsage(workspaces.filter { it.running > 0 || it.waiting > 0 || it.connected }, pool.size())
        }
    private val history = context.getSharedPreferences("workspace-job-history-v3", Context.MODE_PRIVATE)
    private val jobs = linkedMapOf<String, Job>()
    private val generations = mutableMapOf<String, Generation>()
    private val blockedWorkspaces = mutableSetOf<String>()
    private val revocations = mutableMapOf<String, Revocation>()
    private val executor = ScheduledThreadPoolExecutor(MAX_WORKSPACES)
    private val revoker =
        ScheduledThreadPoolExecutor(MAX_WORKSPACES) { runnable -> Thread(runnable, "porthole-revoke") }

    /** keepId to the claim of the retry that is scheduled but not admitted yet. Guarded by this. */
    private val pendingRestarts = mutableMapOf<String, String?>()
    private val restartControl = RestartControl()
    internal val restarts =
        KeepRunningRestarts(
            executor,
            onSchedule = restartControl::arm,
            onResume = restartControl::resume,
        )
    private val foreground = MutableStateFlow<WorkspaceJobService?>(null)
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
        val ownerPackage = saved.optStringOrNull("ownerPackage")
        val ownerDigest = saved.optStringOrNull("ownerDigest")
        val owner =
            if (ownerPackage != null && ownerDigest != null) {
                AppOwner(ownerPackage, ownerDigest)
            } else {
                null
            }
        val job =
            Job(
                id,
                saved.getString("workspace"),
                saved.getString("name"),
                List(argv.length(), argv::getString),
                saved.getString("cwd"),
                saved.getLong("admitted"),
                owner = owner,
            )
        val end = saved.optLongOrNull("end")
        val tail = saved.optString("tail").toByteArray()
        job.output.append(maxOf(0L, (end ?: tail.size.toLong()) - tail.size), tail)
        val state = saved.optString("state").takeIf { it.isNotEmpty() }?.let { State.valueOf(it) }
        val reason =
            if (state == null) {
                runCatching { exitReason(context, Process.myUid(), job.admittedAt, Process.myPid()) }
                    .getOrNull()
                    ?.let(::exitReasonText)
            } else {
                saved.optStringOrNull("reason")
            }
        job.status = Status(state ?: State.INTERRUPTED, saved.optIntOrNull("exit"), end, reason)
        job.restored = true
        job.endedAt = saved.optLongOrNull("ended")
        if (state == null) history.edit { putString(id, entry(job)) }
        return job
    }

    fun openJobs(): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, WorkspaceJobActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )

    /** The visible host starts a one-shot user diagnostic and brings up the foreground service when needed. */
    suspend fun startFromHost(
        workspaceId: String,
        store: File,
        argv: List<String>,
        cwd: String,
    ): Start {
        if (!WorkspaceJobService.notificationsEnabled(context)) return Start(StartCode.NOTIFICATIONS_REQUIRED)
        val initial = withContext(Dispatchers.IO) { start(workspaceId, store, argv, cwd) }
        if (initial.code != StartCode.ACTIVATION_REQUIRED) return initial
        if (!WorkspaceJobService.requestForeground(context, foreground)) {
            val code =
                if (WorkspaceJobService.notificationsEnabled(context)) {
                    StartCode.ACTIVATION_REQUIRED
                } else {
                    StartCode.NOTIFICATIONS_REQUIRED
                }
            return Start(code)
        }
        val result = withContext(Dispatchers.IO) { start(workspaceId, store, argv, cwd) }
        return if (result.code == StartCode.ACTIVATION_REQUIRED) Start(StartCode.SERVICE_UNAVAILABLE) else result
    }

    /**
     * Admits one run. A new keep-running command is saved first, so what is admitted comes back
     * after a restart; a restart of a saved one requires the entry to still exist and no live run.
     */
    internal fun start(
        workspaceId: String,
        store: File,
        argv: List<String>,
        cwd: String,
        keep: KeepRunningCommand? = null,
        owner: AppOwner? = null,
        restart: Boolean = false,
        claim: String? = null,
    ): Start {
        if (restart) {
            val id = keep?.id ?: return Start(StartCode.STALE)
            return restartControl.restart(id, claim, timed = claim != null)
        }
        synchronized(this) {
            val args = argv.toTypedArray()
            val existing = generations[workspaceId]
            admission.refuseStart(workspaceId, args, cwd, existing)?.let { return Start(it) }
            return admitLocked(workspaceId, store, argv, cwd, keep, owner, existing, fresh = keep != null)
        }
    }

    /** Admits under the jobs lock; callers already checked the admission rules. */
    private fun admitLocked(
        workspaceId: String,
        store: File,
        argv: List<String>,
        cwd: String,
        keep: KeepRunningCommand?,
        owner: AppOwner?,
        existing: Generation?,
        fresh: Boolean,
    ): Start {
        val args = argv.toTypedArray()
        if (fresh && !keepRunning.save(keep!!)) return Start(StartCode.FAILED)
        val id = UUID.randomUUID().toString()
        val job =
            Job(
                id,
                workspaceId,
                store.name,
                argv,
                cwd,
                System.currentTimeMillis(),
                keep?.id,
                owner ?: keep?.owner,
            )
        job.argv = args
        if (!admission.recordAdmission(job)) {
            if (fresh) keepRunning.remove(keep!!.id)
            return Start(StartCode.FAILED)
        }
        if (keep != null) jobs.values.filter { it.keepId == keep.id }.forEach { it.keepId = null }
        val generation = existing ?: Generation(workspaceId, store)
        job.generation = generation
        jobs[id] = job
        wake.keep()
        if (existing == null) {
            generations[workspaceId] = generation
            executor.execute { generation.tick() }
        }
        return Start(StartCode.ACCEPTED, id, keep?.id)
    }

    /** Timed retries and service resumes: all pending-claim and admission rules under one lock. */
    private inner class RestartControl {
        /** Arms [id]'s retry after [upMs]; [claim] is the terminal run (null for a deferred resume). */
        fun arm(
            id: String,
            upMs: Long,
            claim: String?,
        ) {
            synchronized(this@WorkspaceJobs) {
                val command = keepRunning.get(id)
                if (command == null) {
                    pendingRestarts.remove(id)
                    return
                }
                val delay = KeepRunningBackoff.next(command.delayMs, upMs)
                // Null when the entry was stopped; a failed commit still arms the retry.
                if (keepRunning.updateDelay(id, delay) == null) {
                    pendingRestarts.remove(id)
                    return
                }
                pendingRestarts[id] = claim
                // shortcut: a plain timer, so a restart is late while the CPU sleeps; upgrade to AlarmManager if that shows up.
                executor.schedule({ restart(id, claim, timed = true) }, delay, MILLISECONDS)
            }
        }

        /** The service came up: start each saved command without a pending retry, after sweeping owners. */
        fun resume() {
            AppWorkspaces.get(context).owners()
            val saved =
                synchronized(this@WorkspaceJobs) {
                    val commands = keepRunning.all()
                    pendingRestarts.keys.retainAll(commands.mapTo(mutableSetOf()) { it.id })
                    commands.map { it.id }
                }
            for (id in saved) restart(id, null, timed = false)
        }

        /**
         * One timed ([timed]) or resumed restart, decided atomically under the registry → jobs
         * lock order Detach uses: the saved entry, its owner, live runs and the pending claim are
         * checked together, and the claim is cleared or handed to a new timer with the decision.
         */
        fun restart(
            id: String,
            claim: String?,
            timed: Boolean,
        ): Start =
            AppWorkspaces.get(context).underRegistry { owned ->
                synchronized(this@WorkspaceJobs) { restartLocked(id, claim, timed, owned) }
            }

        private fun restartLocked(
            id: String,
            claim: String?,
            timed: Boolean,
            owned: (String, AppOwner?) -> Boolean,
        ): Start {
            val command = keepRunning.get(id)
            if (command == null || !owned(command.workspaceId, command.owner)) {
                if (command == null) pendingRestarts.remove(id) else discard(id)
                return Start(StartCode.STALE)
            }
            if (claimBlocked(id, claim, timed)) return Start(StartCode.STALE)
            return admitRestart(id, claim, command)
        }

        private fun claimBlocked(
            id: String,
            claim: String?,
            timed: Boolean,
        ): Boolean {
            val pending = pendingRestarts[id]
            val hasPending = pendingRestarts.containsKey(id)
            return when {
                timed && (!hasPending || pending != claim) -> true
                !timed && hasPending -> true
                jobs.values.any { it.keepId == id && !it.status.state.terminal } -> {
                    if (hasPending) pendingRestarts.remove(id)
                    true
                }
                else -> false
            }
        }

        private fun admitRestart(
            id: String,
            claim: String?,
            command: KeepRunningCommand,
        ): Start {
            val dir = runCatching { LocalWorkspace(context).existing(command.workspaceId) }.getOrNull()
            val result =
                if (dir == null) {
                    discard(id)
                    Start(StartCode.STALE)
                } else {
                    val existing = generations[command.workspaceId]
                    val refused =
                        admission.refuseStart(
                            command.workspaceId,
                            command.argv.toTypedArray(),
                            command.cwd,
                            existing,
                        )
                    if (refused != null) {
                        Start(refused)
                    } else {
                        admitLocked(
                            command.workspaceId,
                            dir,
                            command.argv,
                            command.cwd,
                            command,
                            command.owner,
                            existing,
                            fresh = false,
                        )
                    }
                }
            finish(id, claim, result.code)
            return result
        }

        private fun discard(id: String) {
            keepRunning.remove(id)
            pendingRestarts.remove(id)
        }

        private fun finish(
            id: String,
            claim: String?,
            code: StartCode,
        ) {
            when (code) {
                StartCode.ACCEPTED,
                StartCode.STALE,
                -> pendingRestarts.remove(id)
                StartCode.INVALID_ARGUMENT -> discard(id)
                StartCode.ACTIVATION_REQUIRED -> {
                    // No foreground service: the service's next start resumes it.
                    jobs.values.filter { it.keepId == id }.forEach { it.keepId = null }
                    pendingRestarts.remove(id)
                }
                else -> arm(id, 0, claim)
            }
        }
    }

    val isActive: Boolean get() = foreground.value != null

    /** Streams to the guest ports of the workspaces' running machines. */
    inner class Ports {
        /**
         * Reserves a stream to the guest's loopback [port] under the jobs lock without blocking
         * on the worker; the caller connects it outside the registry and jobs locks.
         */
        fun reserve(
            workspaceId: String,
            port: Int,
        ): Reserved {
            // Reserved under the lock that decides closing, so the machine cannot close under the stream.
            val (worker, streams, ends) =
                synchronized(this@WorkspaceJobs) {
                    val generation = generations[workspaceId]?.takeIf { !it.closing && !it.fenced }
                    val worker = generation?.worker?.takeIf { !it.deathConfirmed && !it.closing }
                    if (generation == null || worker == null || port !in 1..WorkspacePortUri.MAX_PORT) {
                        throw FileNotFoundException("The workspace has no running machine or the port is invalid")
                    }
                    Triple(worker, generation.streams, generation.streams.reserve())
                }
            return Reserved(worker, streams, ends, port)
        }

        /** A stream reserved under the lock; [connect] blocks on the worker. */
        inner class Reserved(
            private val worker: Machine,
            private val streams: WorkspacePortStreams,
            private val ends: WorkspaceRelay.Ends,
            private val port: Int,
        ) {
            private var consumed = false

            fun connect(): ParcelFileDescriptor {
                synchronized(this) {
                    check(!consumed) { "Workspace stream is already closed" }
                    consumed = true
                }
                return streams.connect(ends, worker, port)
            }

            /** Releases the reservation when it will not be connected. */
            fun close() {
                synchronized(this) {
                    if (consumed) return
                    consumed = true
                }
                streams.cancel(ends)
            }
        }

        /**
         * A stream to the guest's loopback [port] in the workspace's running machine, which any
         * command may have started. It ends with the listener, the commands or the machine, and
         * the machine stays up while it is open. Blocks on the worker, so never call it on the main thread.
         */
        fun open(
            workspaceId: String,
            port: Int,
        ): ParcelFileDescriptor = reserve(workspaceId, port).connect()
    }

    val ports = Ports()

    /** Ports the user opened to a browser; they hold no machine up by themselves. */
    val localPorts =
        WorkspaceLocalPorts { workspace, port, client ->
            WorkspaceRelay.join(client, ports.open(workspace, port))
        }

    @Synchronized
    fun list(): List<Row> {
        val linked = jobs.values.mapNotNullTo(mutableSetOf()) { it.keepId }
        val pending =
            keepRunning
                .all()
                .filter { it.id !in linked }
                .map {
                    Row(
                        jobId = it.id,
                        workspaceName = it.workspaceId,
                        status = Status(State.INTERRUPTED),
                        output = "",
                        keepRunning = true,
                        owner = it.owner,
                        pending = true,
                        keepId = it.id,
                        command = it.argv,
                    )
                }
        val history =
            jobs.values
                .map {
                    Row(
                        it.id,
                        it.name,
                        it.status,
                        it.tail(),
                        it.keepId != null,
                        it.owner,
                        keepId = it.keepId,
                        command = it.command,
                        startedAt = it.admittedAt,
                        endedAt = it.endedAt,
                    )
                }.asReversed()
        return pending + history
    }

    /** Everything still held of a job's output; rows carry only the last [SHOWN_TAIL] bytes of it. */
    @Synchronized
    fun retainedOutput(jobId: String): String =
        jobs[jobId]
            ?.output
            ?.read(0, HOST_TAIL)
            ?.bytes
            ?.toString(Charsets.UTF_8)
            .orEmpty()

    /** App-owner access to commands and workspace revocation. */
    inner class AppCommands {
        /**
         * Starts a command for an app owner, activating the foreground service first when needed.
         * Ownership is checked and the command admitted together under the registry lock.
         */
        suspend fun startFromApp(
            workspaceId: String,
            store: File,
            argv: List<String>,
            cwd: String,
            keepRunning: Boolean,
            caller: AppCaller,
        ): Start {
            val blocked = startBlocked(workspaceId, keepRunning, caller)
            if (blocked != null) return Start(blocked)
            val keep =
                if (keepRunning) {
                    KeepRunningCommand(UUID.randomUUID().toString(), workspaceId, argv, cwd, owner = caller.owner())
                } else {
                    null
                }
            val ownedStart = {
                AppWorkspaces.get(context).underRegistry { owned ->
                    if (!owned(workspaceId, caller.owner())) {
                        Start(StartCode.NOT_GRANTED)
                    } else {
                        start(workspaceId, store, argv, cwd, keep, caller.owner())
                    }
                }
            }
            val initial = withContext(Dispatchers.IO) { ownedStart() }
            val result =
                if (initial.code == StartCode.ACTIVATION_REQUIRED) {
                    if (!activateForeground()) return Start(StartCode.SERVICE_UNAVAILABLE)
                    withContext(Dispatchers.IO) { ownedStart() }
                } else {
                    initial
                }
            return if (result.code == StartCode.ACTIVATION_REQUIRED) Start(StartCode.SERVICE_UNAVAILABLE) else result
        }

        private fun startBlocked(
            workspaceId: String,
            keepRunning: Boolean,
            caller: AppCaller,
        ): StartCode? =
            when {
                !AppWorkspaces.get(context).owns(caller, workspaceId) -> StartCode.NOT_GRANTED
                !WorkspaceJobService.notificationsEnabled(context) -> StartCode.NOTIFICATIONS_REQUIRED
                keepRunning && !ignoresBatteryOptimizations(context) -> StartCode.BATTERY_EXEMPTION_REQUIRED
                else -> null
            }

        /** Brings up the foreground service from a visible Porthole surface; false when it cannot start. */
        suspend fun activateForeground(): Boolean {
            if (foreground.value != null) return true
            if (!WorkspaceJobService.notificationsEnabled(context)) return false
            return WorkspaceJobService.requestForeground(context, foreground)
        }

        /** Finds a command by id or stable keep-running id across all workspaces. */
        fun locateCommand(id: String): Located? =
            synchronized(this@WorkspaceJobs) {
                jobs[id]?.let { Located(it.workspaceId, it.owner) }
                    ?: jobs.values.lastOrNull { it.keepId == id }?.let { Located(it.workspaceId, it.owner) }
                    ?: keepRunning.get(id)?.let { Located(it.workspaceId, it.owner) }
            }

        /** Reads an owner's command; null when the command is unknown or not that app's. */
        fun readCommand(
            owner: AppOwner,
            id: String,
            offset: Long,
        ): CommandRead? =
            synchronized(this@WorkspaceJobs) {
                val job = if (offset < 0) null else ownedJobLocked(owner, id)
                job?.let {
                    val slice = it.output.read(offset, MachineProtocol.CHUNK)
                    val exitCode = if (it.status.state == State.EXITED) it.status.exitCode else null
                    CommandRead(it.status.state, slice.offset, slice.bytes, exitCode)
                }
            }

        /** Stops an owner's command and clears its keep running; null when not that app's. */
        fun stopCommand(
            owner: AppOwner,
            id: String,
        ): State? =
            synchronized(this@WorkspaceJobs) {
                val job = ownedJobLocked(owner, id)
                if (job != null) {
                    job.keepId?.let { keepId ->
                        if (keepRunning.get(keepId)?.owner == owner || keepRunning.get(keepId) == null) {
                            cancelSavedLocked { it.id == keepId }
                        }
                    }
                    job.keepId = null
                    stops.requestLocked(job)
                    job.status.state
                } else {
                    val saved = keepRunning.get(id)?.takeIf { it.owner == owner } ?: return null
                    cancelSavedLocked { it.id == saved.id }
                    State.STOPPED
                }
            }

        fun liveCommandIds(
            workspaceId: String,
            owner: AppOwner,
        ): List<String> =
            synchronized(this@WorkspaceJobs) {
                jobs.values
                    .filter { it.workspaceId == workspaceId && it.owner == owner && !it.status.state.terminal }
                    .map { it.keepId ?: it.id }
                    .distinct()
            }

        fun keepRunningCommandIds(
            workspaceId: String,
            owner: AppOwner,
        ): List<String> =
            keepRunning
                .all()
                .filter { it.workspaceId == workspaceId && it.owner == owner }
                .map { it.id }

        fun blockAdmission(workspaceId: String) {
            synchronized(this@WorkspaceJobs) { blockedWorkspaces.add(workspaceId) }
        }

        fun unblockAdmission(workspaceId: String) {
            synchronized(this@WorkspaceJobs) { blockedWorkspaces.remove(workspaceId) }
        }

        /**
         * Stops commands in a workspace and closes its streams: all of them when [owner] is null
         * (owner gone or delete), otherwise only that owner's (Detach). With [destroy], the
         * workspace's machine generation is always killed so storage can be removed only after
         * worker and broker teardown.
         */
        fun stopWorkspace(
            workspaceId: String,
            owner: AppOwner? = null,
            destroy: Boolean = false,
        ): Revocation? {
            val revocation =
                synchronized(this@WorkspaceJobs) {
                    cancelSavedLocked { it.workspaceId == workspaceId && (owner == null || it.owner == owner) }
                    val owned =
                        jobs.values.filter { it.workspaceId == workspaceId && (owner == null || it.owner == owner) }
                    owned.forEach { it.keepId = null }
                    owned.filter { !it.status.state.terminal }.forEach { stops.requestLocked(it) }
                    val targets =
                        if (destroy) {
                            listOfNotNull(generations[workspaceId])
                        } else {
                            owned
                                .filter { !it.status.state.terminal && it.launch == Launch.UNCERTAIN }
                                .mapNotNull { it.generation }
                                .distinct()
                        }
                    generations[workspaceId]?.streams?.closeAll()
                    if (targets.isEmpty()) {
                        revocations[workspaceId]
                    } else {
                        val shared = revocations.getOrPut(workspaceId) { Revocation(workspaceId) }
                        targets.forEach { generation ->
                            generation.fenced = true
                            generation.worker?.let { Machines.fence(it) }
                            shared.addKill(generation) { generation.kill() }
                        }
                        shared
                    }
                }
            revocation?.start()
            return revocation
        }

        /** Joins the workspace's shared revocation; Detach is the only caller that waits. */
        fun awaitRevocation(
            workspaceId: String,
            timeoutMs: Long,
        ): Boolean {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                val revocation = synchronized(this@WorkspaceJobs) { revocations[workspaceId] } ?: return true
                if (Looper.myLooper() == Looper.getMainLooper()) return false
                revocation.start()
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) return false
                if (!revocation.await(remaining)) return false
            }
        }

        private fun ownedJobLocked(
            owner: AppOwner,
            id: String,
        ): Job? =
            jobs[id]?.takeIf { it.owner == owner }
                ?: jobs.values.lastOrNull { it.owner == owner && it.keepId == id }
    }

    internal val appCommands = AppCommands()

    @Synchronized
    fun stopFromHost(jobId: String) {
        val job = jobs[jobId]
        if (job != null) {
            // A persistent row may display an older run of a command that has already restarted;
            // the saved id keeps Stop aimed at the command rather than the obsolete run.
            val keepId = job.keepId ?: job.savedKeepId
            if (keepId != null) {
                cancelSavedLocked { it.id == keepId }
                jobs.values.filter { it.keepId == keepId }.forEach {
                    it.keepId = null
                    stops.requestLocked(it)
                }
            }
            job.keepId = null
            stops.requestLocked(job)
            return
        }
        if (keepRunning.get(jobId) != null || jobs.values.any { it.keepId == jobId }) {
            cancelSavedLocked { it.id == jobId }
            jobs.values.filter { it.keepId == jobId }.forEach {
                it.keepId = null
                stops.requestLocked(it)
            }
            return
        }
        // A pending saved command has no run yet; its stable id is the row id.
        cancelSavedLocked { it.id == jobId }
    }

    /** Clears matching saved intent and pending retries, and stops runs that belong to them. */
    private fun cancelSavedLocked(predicate: (KeepRunningCommand) -> Boolean) {
        val ids = keepRunning.all().filter(predicate).mapTo(mutableSetOf()) { it.id }
        if (ids.isEmpty()) return
        ids.forEach {
            keepRunning.remove(it)
            pendingRestarts.remove(it)
        }
        jobs.values.filter { it.keepId in ids }.forEach {
            it.keepId = null
            stops.requestLocked(it)
        }
    }

    @Synchronized
    fun foregroundStarted(service: WorkspaceJobService) {
        serviceStopped = null
        idleUntil = SystemClock.elapsedRealtime() + IDLE_MS
        foreground.value = service
    }

    @Synchronized
    fun stopWhenIdle(service: WorkspaceJobService) {
        val idle = generations.isEmpty() && SystemClock.elapsedRealtime() >= idleUntil
        // Waiting out a restart's backoff keeps the service up, so the command comes back.
        if (foreground.value == service && idle && keepRunning.all().isEmpty()) {
            if (service.stopSelfResult(service.latestStartId)) foreground.value = null
        }
    }

    @Synchronized
    fun foregroundDestroyed(service: WorkspaceJobService) {
        if (foreground.value != service) return
        foreground.value = null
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
        job.generation = null
        job.endedAt = System.currentTimeMillis()
        history.edit { putString(job.id, entry(job)) }
        job.keepId?.takeUnless { job.stop }?.let {
            restarts.schedule(
                it,
                SystemClock.elapsedRealtime() - job.startedAt,
                job.id,
            )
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
            .put("ended", job.endedAt ?: JSONObject.NULL)
            .put("state", if (job.status.state.terminal) job.status.state.name else "")
            .put("exit", job.status.exitCode ?: JSONObject.NULL)
            .put("end", job.status.finalOffset ?: JSONObject.NULL)
            .put("reason", job.status.reason ?: JSONObject.NULL)
            .apply {
                job.owner?.let {
                    put("ownerPackage", it.packageName)
                    put("ownerDigest", it.certDigest)
                }
            }.put("tail", job.tail())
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
        private const val KILL_RETRY_MS = 250L

        /** Long enough to outlast a busy worker's missed requests, short enough for Detach to wait out. */
        private const val SILENCE_MS = 8_000L
        private val VALID_STATES =
            setOf(
                MachineProtocol.LIVE,
                MachineProtocol.EXITED,
                MachineProtocol.STOPPED,
                MachineProtocol.LAUNCH_FAILED,
            )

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
