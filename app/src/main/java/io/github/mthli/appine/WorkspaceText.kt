package io.github.mthli.appine

internal const val WORKSPACE_NAME_RULE =
    "Use 1–32 lowercase letters, digits, or hyphens; start with a letter or digit."

/** The same rule LocalWorkspace enforces on open. */
internal fun workspaceNameError(raw: String): String? {
    val name = raw.trim()
    return if (name.isEmpty() || LocalWorkspace.isValidName(name)) null else WORKSPACE_NAME_RULE
}

internal fun noteByteCount(note: String): Int = note.encodeToByteArray().size

internal data class AlpineReport(
    val version: String,
    val architecture: String,
)

/** Parses the fixed `cat /etc/alpine-release && uname -m` diagnostic. */
internal fun parseAlpineReport(output: String): AlpineReport? {
    val lines = output.lines().map(String::trim).filter(String::isNotEmpty)
    val version = lines.firstOrNull() ?: return null
    return AlpineReport(version, lines.getOrNull(1) ?: "Unknown")
}
