package com.tamimarafat.porthole.example

import android.app.PendingIntent
import android.content.ContentResolver
import android.os.Bundle
import androidx.core.os.BundleCompat
import com.tamimarafat.porthole.api.WorkspaceApi

internal const val REFUSAL_UNAVAILABLE = "unavailable"

/** Calls Porthole using only public contract version 2. */
internal class WorkspaceClient(
    private val resolver: ContentResolver,
) {
    data class Request(
        val granted: Boolean,
        val workspace: String?,
        val network: Boolean,
        val approval: PendingIntent?,
        val refusal: String?,
    )

    data class Status(
        val granted: Boolean,
        val workspace: String?,
        val network: Boolean,
        val live: List<String>,
        val keepRunning: List<String>,
        val refusal: String?,
    )

    data class Start(
        val command: String?,
        val activation: PendingIntent?,
        val refusal: String?,
    )

    data class Read(
        val state: String?,
        val offset: Long,
        val output: ByteArray,
        val exitCode: Int?,
        val refusal: String?,
    )

    data class Stop(
        val state: String?,
        val refusal: String?,
    )

    fun request(
        key: String,
        network: Boolean,
    ): Request {
        val extras =
            Bundle().apply {
                putString(WorkspaceApi.KEY, key)
                putBoolean(WorkspaceApi.NETWORK, network)
            }
        val reply = call(WorkspaceApi.REQUEST_WORKSPACE, key, extras)
        if (reply == null) return Request(false, null, network, null, REFUSAL_UNAVAILABLE)
        return Request(
            granted = reply.getBoolean(WorkspaceApi.GRANTED),
            workspace = reply.getString(WorkspaceApi.WORKSPACE),
            network = reply.getBoolean(WorkspaceApi.NETWORK, network),
            approval = BundleCompat.getParcelable(reply, WorkspaceApi.APPROVAL, PendingIntent::class.java),
            refusal = reply.getString(WorkspaceApi.REASON),
        )
    }

    fun status(key: String): Status {
        val extras = Bundle().apply { putString(WorkspaceApi.KEY, key) }
        val reply = call(WorkspaceApi.WORKSPACE, key, extras)
        if (reply == null) return Status(false, null, false, emptyList(), emptyList(), REFUSAL_UNAVAILABLE)
        return Status(
            granted = reply.getBoolean(WorkspaceApi.GRANTED),
            workspace = reply.getString(WorkspaceApi.WORKSPACE),
            network = reply.getBoolean(WorkspaceApi.NETWORK),
            live = reply.getStringArray(WorkspaceApi.LIVE).orEmpty().toList(),
            keepRunning = reply.getStringArray(WorkspaceApi.KEEP_RUNNING).orEmpty().toList(),
            refusal = reply.getString(WorkspaceApi.REASON),
        )
    }

    fun run(
        key: String,
        argv: Array<String>,
        keepRunning: Boolean,
    ): Start {
        val extras =
            Bundle().apply {
                putString(WorkspaceApi.KEY, key)
                putStringArray(WorkspaceApi.ARGV, argv)
                putBoolean(WorkspaceApi.KEEP_RUNNING, keepRunning)
                putString(WorkspaceApi.CWD, "")
                putStringArray(WorkspaceApi.ENV, emptyArray())
            }
        val reply = call(WorkspaceApi.RUN, key, extras)
        if (reply == null) return Start(null, null, REFUSAL_UNAVAILABLE)
        val activation = BundleCompat.getParcelable(reply, WorkspaceApi.ACTIVATION, PendingIntent::class.java)
        val command =
            if (reply.getBoolean(WorkspaceApi.ACTIVATION_REQUIRED)) null else reply.getString(WorkspaceApi.COMMAND)
        return Start(command, activation, reply.getString(WorkspaceApi.REASON))
    }

    fun read(
        command: String,
        offset: Long,
    ): Read {
        val extras =
            Bundle().apply {
                putString(WorkspaceApi.COMMAND, command)
                putLong(WorkspaceApi.OFFSET, offset)
            }
        val reply = call(WorkspaceApi.READ, command, extras)
        if (reply == null) return Read(null, offset, ByteArray(0), null, REFUSAL_UNAVAILABLE)
        return Read(
            state = reply.getString(WorkspaceApi.STATE),
            offset = reply.getLong(WorkspaceApi.OFFSET, offset),
            output = reply.getByteArray(WorkspaceApi.OUTPUT) ?: ByteArray(0),
            exitCode = if (reply.containsKey(WorkspaceApi.EXIT_CODE)) reply.getInt(WorkspaceApi.EXIT_CODE) else null,
            refusal = reply.getString(WorkspaceApi.REASON),
        )
    }

    fun stop(command: String): Stop {
        val extras = Bundle().apply { putString(WorkspaceApi.COMMAND, command) }
        val reply = call(WorkspaceApi.STOP, command, extras)
        if (reply == null) return Stop(null, REFUSAL_UNAVAILABLE)
        return Stop(reply.getString(WorkspaceApi.STATE), reply.getString(WorkspaceApi.REASON))
    }

    private fun call(
        method: String,
        arg: String,
        extras: Bundle,
    ): Bundle? {
        extras.putInt(WorkspaceApi.CONTRACT, WorkspaceApi.VERSION)
        val reply = resolver.call(WorkspaceApi.URI, method, arg, extras) ?: return null
        return reply.takeIf { it.getInt(WorkspaceApi.CONTRACT) == WorkspaceApi.VERSION }
    }
}
