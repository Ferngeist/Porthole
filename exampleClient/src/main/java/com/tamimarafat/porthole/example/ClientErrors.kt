package com.tamimarafat.porthole.example

/** Rechecks `workspace` before treating a failure as revoked access. */
internal fun checkAccess(status: WorkspaceClient.Status) {
    if (status.refusal == REFUSAL_UNAVAILABLE) throw ClientFailure(R.string.workspace_unavailable)
    if (!status.granted) throw GrantLost()
}

internal class ClientFailure(
    val messageRes: Int,
) : Exception()

internal class GrantLost : Exception()
