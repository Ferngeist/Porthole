package com.tamimarafat.porthole.api

import android.net.Uri

/**
 * Contract version 2 for app-owned Porthole workspaces, served by Porthole's exported provider.
 *
 * Every call identifies the caller by its Binder UID, package and signing certificate; Porthole
 * checks that identity itself and ignores caller-supplied identity values. Clients declare the
 * provider authority [AUTHORITY] under `<queries>` and request [PERMISSION] in their manifest.
 *
 * Calls use [URI] with extras carrying [CONTRACT] = [VERSION] (except [CONTRACT], which takes no
 * extras):
 * - [REQUEST_WORKSPACE] takes [KEY] and [NETWORK]; replies with [WORKSPACE], [GRANTED],
 *   [NETWORK], or an approval [APPROVAL] `PendingIntent` the app launches from the foreground.
 * - [WORKSPACE] takes [KEY]; replies with [WORKSPACE], [GRANTED], [NETWORK], [LIVE] and
 *   [KEEP_RUNNING] command ids.
 * - [RUN] takes [KEY], [ARGV], optional [KEEP_RUNNING], [CWD] and [ENV]; replies with [COMMAND],
 *   or [REASON], and [ACTIVATION_REQUIRED] with an [ACTIVATION] `PendingIntent` when the app must
 *   launch Porthole's foreground service before retrying.
 * - [READ] takes [COMMAND] and [OFFSET]; replies with [STATE], [OFFSET], [OUTPUT] and, when
 *   finished, [EXIT_CODE]. Read until [STATE] is not [STATE_RUNNING].
 * - [STOP] takes [COMMAND]; replies with [STATE].
 *
 * A stream URI from [streamUri] opened with `ContentResolver.openFileDescriptor` in mode `rw` is a
 * bidirectional byte stream to the guest's loopback [port] in the caller's workspace.
 */
object WorkspaceApi {
    const val PERMISSION = "com.tamimarafat.porthole.permission.CONNECT_SERVICE"
    const val AUTHORITY = "com.tamimarafat.porthole.discovery"
    val URI: Uri = Uri.parse("content://$AUTHORITY/workspace")

    const val VERSION = 2

    /** Replies carry [CONTRACT]; calls after [CONTRACT] carry [VERSION] in this extra. */
    const val CONTRACT = "contract"
    const val REQUEST_WORKSPACE = "requestWorkspace"
    const val WORKSPACE = "workspace"
    const val RUN = "run"
    const val READ = "read"
    const val STOP = "stop"

    const val KEY = "key"
    const val NETWORK = "network"
    const val GRANTED = "granted"
    const val APPROVAL = "approval"

    /** Workspace status: the workspace name and whether its network switch is on. */
    const val LIVE = "live"
    const val KEEP_RUNNING = "keepRunning"

    /** [RUN] arguments. */
    const val ARGV = "argv"
    const val CWD = "cwd"
    const val ENV = "env"

    const val COMMAND = "command"
    const val OFFSET = "offset"
    const val OUTPUT = "output"
    const val STATE = "state"
    const val EXIT_CODE = "exitCode"
    const val REASON = "reason"

    const val STATE_RUNNING = "running"
    const val STATE_EXITED = "exited"
    const val STATE_CANCELLED = "cancelled"
    const val STATE_FAILED = "failed"
    const val STATE_GONE = "gone"

    /** [REASON] values for refused calls. */
    const val NOT_GRANTED = "notGranted"
    const val INVALID_ARGUMENT = "invalidArgument"
    const val BUSY = "busy"
    const val FAILED = "failed"

    /**
     * When true, [RUN] also returns [ACTIVATION], a PendingIntent the app launches to let Porthole
     * start its foreground service; the app retries [RUN] after it returns.
     */
    const val ACTIVATION_REQUIRED = "activationRequired"
    const val ACTIVATION = "activation"

    /**
     * A stream to the guest's loopback [port] in the workspace owned by the caller under [key],
     * opened with ContentResolver.openFileDescriptor in mode "rw".
     */
    fun streamUri(
        key: String,
        port: Int,
    ): Uri =
        URI
            .buildUpon()
            .appendPath(key)
            .appendPath("port")
            .appendPath(port.toString())
            .build()
}
