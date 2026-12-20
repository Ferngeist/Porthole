package io.github.mthli.appine

internal const val WORKSPACE_NAME_RULE =
    "Use 1–32 lowercase letters, digits, or hyphens; start with a letter or digit."

/** The same rule LocalWorkspace enforces on open. */
internal fun workspaceNameError(raw: String): String? {
    val name = raw.trim()
    return if (name.isEmpty() || LocalWorkspace.isValidName(name)) null else WORKSPACE_NAME_RULE
}
