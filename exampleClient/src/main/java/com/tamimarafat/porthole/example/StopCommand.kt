package com.tamimarafat.porthole.example

import com.tamimarafat.porthole.api.WorkspaceApi

internal const val NO_COMMAND = "noCommand"
internal const val STOP_NOT_GRANTED = "example:notGranted"
internal const val STOP_UNAVAILABLE = "example:unavailable"
internal const val STOP_FAILED = "example:failed"

/** Stops only the example's saved gateway id for [key]; rechecks access when none is saved. */
internal fun stopGatewayCommand(
    client: WorkspaceClient,
    ids: GatewayIds,
    key: String,
): String {
    val id = ids.get(key)
    if (id == null) {
        val reply = client.status(key)
        return when {
            reply.refusal == REFUSAL_UNAVAILABLE -> STOP_UNAVAILABLE
            !reply.granted -> STOP_NOT_GRANTED
            else -> NO_COMMAND
        }
    }
    val stopped = client.stop(id)
    return when {
        stopped.refusal == WorkspaceApi.NOT_GRANTED -> STOP_NOT_GRANTED
        stopped.refusal == REFUSAL_UNAVAILABLE -> STOP_UNAVAILABLE
        stopped.state == null -> STOP_FAILED
        else -> {
            ids.remove(key)
            stopped.state
        }
    }
}
