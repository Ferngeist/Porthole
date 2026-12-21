package io.github.mthli.appine.servicehost

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import io.github.mthli.appine.AppCaller
import io.github.mthli.appine.AppWorkspaces
import io.github.mthli.appine.LocalWorkspace
import io.github.mthli.appine.MachineProtocol
import io.github.mthli.appine.PackageIdentity
import io.github.mthli.appine.WorkspaceActivationActivity
import io.github.mthli.appine.WorkspaceCommandEnv
import io.github.mthli.appine.WorkspaceJobActivity
import io.github.mthli.appine.WorkspaceJobs
import io.github.mthli.appine.WorkspacePortUri
import io.github.mthli.appine.batteryExemptionRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException
import com.tamimarafat.porthole.api.WorkspaceApi as Api

/** Contract version 2 calls over the existing exported provider shell. */
internal class WorkspaceApiHandler(
    private val context: Context,
) {
    private val workspaces by lazy { AppWorkspaces.get(context) }
    private val jobs by lazy { WorkspaceJobs.get(context) }
    private val appCommands by lazy { jobs.appCommands }

    fun call(
        method: String,
        arg: String?,
        extras: Bundle?,
        packageName: String?,
    ): Bundle? {
        if (method != Api.CONTRACT && extras?.getInt(Api.CONTRACT, -1) != Api.VERSION) return null
        val reply = Bundle().apply { putInt(Api.CONTRACT, Api.VERSION) }
        if (method == Api.CONTRACT) return reply
        val caller = currentCaller(packageName) ?: return reply.apply { putString(Api.REASON, Api.NOT_GRANTED) }
        when (method) {
            Api.REQUEST_WORKSPACE -> requestReply(caller, arg, extras, reply)
            Api.WORKSPACE -> statusReply(caller, arg, extras, reply)
            Api.RUN -> runReply(caller, arg, extras, reply)
            Api.READ -> readReply(caller, arg, extras, reply)
            Api.STOP -> stopReply(caller, arg, extras, reply)
        }
        return reply
    }

    fun openFile(
        uri: Uri,
        mode: String,
        packageName: String?,
    ): ParcelFileDescriptor {
        val target = WorkspacePortUri.parse(uri.pathSegments)?.takeIf { mode == "rw" }
        val caller = currentCaller(packageName)
        if (target == null || caller == null) throw FileNotFoundException("Workspace stream unavailable")
        return workspaces.openStream(caller, target.workspace, target.port)
    }

    private fun requestReply(
        caller: AppCaller,
        arg: String?,
        extras: Bundle?,
        reply: Bundle,
    ) {
        val key = arg ?: extras?.getString(Api.KEY)
        val network = extras?.getBoolean(Api.NETWORK, false) ?: false
        val outcome = workspaces.request(caller, key, network)
        outcome.workspace?.let { reply.putString(Api.WORKSPACE, it) }
        reply.putBoolean(Api.GRANTED, outcome.granted)
        reply.putBoolean(Api.NETWORK, outcome.network)
        outcome.approval?.let { reply.putParcelable(Api.APPROVAL, approvalIntent(it)) }
        outcome.reason?.let { reply.putString(Api.REASON, it) }
    }

    private fun statusReply(
        caller: AppCaller,
        arg: String?,
        extras: Bundle?,
        reply: Bundle,
    ) {
        val status = workspaces.resolve(caller, arg ?: extras?.getString(Api.KEY))
        if (status == null) {
            reply.putBoolean(Api.GRANTED, false)
            reply.putString(Api.REASON, Api.NOT_GRANTED)
            return
        }
        reply.putString(Api.WORKSPACE, status.workspace)
        reply.putBoolean(Api.GRANTED, true)
        reply.putBoolean(Api.NETWORK, status.network)
        reply.putStringArray(Api.LIVE, appCommands.liveCommandIds(status.workspace, status.owner).toTypedArray())
        reply.putStringArray(
            Api.KEEP_RUNNING,
            appCommands.keepRunningCommandIds(status.workspace, status.owner).toTypedArray(),
        )
    }

    private fun runReply(
        caller: AppCaller,
        arg: String?,
        extras: Bundle?,
        reply: Bundle,
    ) {
        val status = workspaces.resolve(caller, arg ?: extras?.getString(Api.KEY))
        if (status == null) {
            reply.putString(Api.REASON, Api.NOT_GRANTED)
            return
        }
        val argv = extras?.getStringArray(Api.ARGV)
        val cwd = extras?.getString(Api.CWD) ?: ""
        val env = extras?.getStringArray(Api.ENV) ?: emptyArray()
        val effective = argv?.let { WorkspaceCommandEnv.withEnv(it, env) }
        if (effective == null || !MachineProtocol.valid(effective, cwd)) {
            reply.putString(Api.REASON, Api.INVALID_ARGUMENT)
            return
        }
        val store = runCatching { LocalWorkspace(context).existing(status.workspace) }.getOrNull()
        if (store == null) {
            reply.putString(Api.REASON, Api.FAILED)
            return
        }
        val keep = extras?.getBoolean(Api.KEEP_RUNNING, false) ?: false
        val start =
            runBlocking(Dispatchers.IO) {
                appCommands.startFromApp(
                    status.workspace,
                    store,
                    effective.toList(),
                    cwd,
                    keep,
                    caller,
                )
            }
        startReply(start, reply)
    }

    private fun startReply(
        start: WorkspaceJobs.Start,
        reply: Bundle,
    ) {
        when (start.code) {
            WorkspaceJobs.StartCode.ACCEPTED -> reply.putString(Api.COMMAND, start.keepId ?: start.jobId)
            WorkspaceJobs.StartCode.INVALID_ARGUMENT -> reply.putString(Api.REASON, Api.INVALID_ARGUMENT)
            WorkspaceJobs.StartCode.BUSY -> reply.putString(Api.REASON, Api.BUSY)
            WorkspaceJobs.StartCode.FAILED, WorkspaceJobs.StartCode.STALE -> reply.putString(Api.REASON, Api.FAILED)
            WorkspaceJobs.StartCode.NOT_GRANTED -> reply.putString(Api.REASON, Api.NOT_GRANTED)
            WorkspaceJobs.StartCode.ACTIVATION_REQUIRED,
            WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED,
            WorkspaceJobs.StartCode.BATTERY_EXEMPTION_REQUIRED,
            WorkspaceJobs.StartCode.SERVICE_UNAVAILABLE,
            -> {
                reply.putBoolean(Api.ACTIVATION_REQUIRED, true)
                reply.putString(Api.REASON, Api.ACTIVATION_REQUIRED)
                reply.putParcelable(Api.ACTIVATION, activationIntent(start.code))
            }
        }
    }

    private fun readReply(
        caller: AppCaller,
        arg: String?,
        extras: Bundle?,
        reply: Bundle,
    ) {
        val id = arg ?: extras?.getString(Api.COMMAND)
        val located = id?.let(appCommands::locateCommand)
        if (id == null || located == null || located.owner != caller.owner()) {
            goneReply(reply)
            return
        }
        if (!workspaces.owns(caller, located.workspaceId)) {
            reply.putString(Api.REASON, Api.NOT_GRANTED)
            goneReply(reply)
            return
        }
        val offset = extras?.getLong(Api.OFFSET, 0) ?: 0
        val read = appCommands.readCommand(caller.owner(), id, offset)
        if (read == null) {
            goneReply(reply)
            return
        }
        reply.putString(Api.STATE, stateText(read.state))
        reply.putLong(Api.OFFSET, read.offset)
        reply.putByteArray(Api.OUTPUT, read.bytes)
        read.exitCode?.let { reply.putInt(Api.EXIT_CODE, it) }
    }

    private fun stopReply(
        caller: AppCaller,
        arg: String?,
        extras: Bundle?,
        reply: Bundle,
    ) {
        val id = arg ?: extras?.getString(Api.COMMAND)
        val located = id?.let(appCommands::locateCommand)
        if (id == null || located == null || located.owner != caller.owner()) {
            reply.putString(Api.STATE, Api.STATE_GONE)
            return
        }
        if (!workspaces.owns(caller, located.workspaceId)) {
            reply.putString(Api.REASON, Api.NOT_GRANTED)
            reply.putString(Api.STATE, Api.STATE_GONE)
            return
        }
        val state = appCommands.stopCommand(caller.owner(), id)
        reply.putString(Api.STATE, state?.let(::stateText) ?: Api.STATE_GONE)
    }

    private fun goneReply(reply: Bundle) {
        reply.putString(Api.STATE, Api.STATE_GONE)
        reply.putLong(Api.OFFSET, 0)
        reply.putByteArray(Api.OUTPUT, ByteArray(0))
    }

    private fun activationIntent(code: WorkspaceJobs.StartCode): PendingIntent {
        val intent =
            when (code) {
                WorkspaceJobs.StartCode.NOTIFICATIONS_REQUIRED -> Intent(context, WorkspaceJobActivity::class.java)
                WorkspaceJobs.StartCode.BATTERY_EXEMPTION_REQUIRED -> batteryExemptionRequest(context)
                else -> Intent(context, WorkspaceActivationActivity::class.java)
            }
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun approvalIntent(token: String): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            WorkspaceApprovalActivity.workspaceIntent(context, token),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
        )

    private fun currentCaller(packageName: String?): AppCaller? {
        val manager = context.packageManager
        val uid = Binder.getCallingUid()
        val name = packageName ?: manager.getPackagesForUid(uid)?.singleOrNull() ?: return null
        return PackageIdentity.resolveCaller(manager, name, uid)
    }

    private fun stateText(state: WorkspaceJobs.State): String =
        when (state) {
            WorkspaceJobs.State.STARTING,
            WorkspaceJobs.State.RUNNING,
            WorkspaceJobs.State.STOPPING,
            WorkspaceJobs.State.UNREACHABLE,
            -> Api.STATE_RUNNING
            WorkspaceJobs.State.EXITED -> Api.STATE_EXITED
            WorkspaceJobs.State.STOPPED -> Api.STATE_CANCELLED
            WorkspaceJobs.State.INTERRUPTED, WorkspaceJobs.State.FAILED -> Api.STATE_FAILED
        }

    companion object {
        val METHODS =
            setOf(Api.CONTRACT, Api.REQUEST_WORKSPACE, Api.WORKSPACE, Api.RUN, Api.READ, Api.STOP)
    }
}
