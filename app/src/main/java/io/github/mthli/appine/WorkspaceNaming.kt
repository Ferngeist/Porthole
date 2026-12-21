package io.github.mthli.appine

import java.util.Locale

/** App workspaces are named from the app label, made unique, so the app's key stays private. */
internal object WorkspaceNaming {
    private const val MAX_NAME = 32
    private const val MAX_ATTEMPTS = 10_000

    fun unique(
        label: String,
        taken: Set<String>,
    ): String {
        val base = slug(label)
        if (base !in taken) return base
        for (number in 2..MAX_ATTEMPTS) {
            val suffix = "-$number"
            val candidate = base.take(MAX_NAME - suffix.length).trimEnd('-') + suffix
            if (candidate !in taken && LocalWorkspace.isValidName(candidate)) return candidate
        }
        error("No free workspace name")
    }

    fun slug(label: String): String {
        val out = StringBuilder()
        var dash = false
        for (char in label.lowercase(Locale.ROOT)) {
            if (char in 'a'..'z' || char in '0'..'9') {
                out.append(char)
                dash = false
            } else if (!dash && out.isNotEmpty()) {
                out.append('-')
                dash = true
            }
        }
        val trimmed =
            out
                .toString()
                .trim('-')
                .take(MAX_NAME)
                .trim('-')
        return trimmed.ifEmpty { "app" }
    }
}
