package io.github.mthli.appine

/** The stream URI path for one workspace's port: `workspace/<name>/port/<port>`. */
internal object WorkspacePortUri {
    data class Target(
        val workspace: String,
        val port: Int,
    )

    private const val SEGMENTS = 4
    private val PORT = Regex("^[1-9][0-9]{0,4}$")

    fun path(
        workspace: String,
        port: Int,
    ): String = "workspace/$workspace/port/$port"

    /** The target named by [segments], or null unless every part is canonical. */
    fun parse(segments: List<String>): Target? {
        if (segments.size != SEGMENTS || segments[0] != "workspace" || segments[2] != "port") return null
        val port = segments[3].takeIf(PORT::matches)?.toInt()?.takeIf { it in 1..MAX_PORT } ?: return null
        return segments[1].takeIf(LocalWorkspace::isValidName)?.let { Target(it, port) }
    }

    const val MAX_PORT = 65_535
}
