package io.github.mthli.appine

/**
 * Adds extra launch environment to a workspace command without a runtime change: `/bin/busybox
 * env` applies the validated NAME=VALUE entries. The reserved names are the ones a workspace
 * command already receives.
 */
internal object WorkspaceCommandEnv {
    private const val MAX_ENV = 32
    private const val MAX_NAME = 64
    private const val MAX_ENTRY_BYTES = 1089
    private const val MAX_TOTAL_BYTES = 4096
    private val RESERVED = setOf("PATH", "HOME", "USER", "PORTHOLE_DATA")
    private val WRAPPER = arrayOf("/bin/busybox", "env")

    fun withEnv(
        argv: Array<String>,
        env: Array<String>,
    ): Array<String>? {
        if (!MachineProtocol.validArgv(argv)) return null
        if (env.isNotEmpty() && (env.size > MAX_ENV || !validEnv(env))) return null
        val wrapped = if (env.isEmpty()) argv else WRAPPER + env + argv
        return wrapped.takeIf { it.size <= MachineProtocol.MAX_ARGUMENTS }
    }

    private fun validEnv(env: Array<String>): Boolean {
        val names = mutableSetOf<String>()
        var total = 0
        for (entry in env) {
            val split = entry.indexOf('=')
            if (split <= 0) return false
            val name = entry.substring(0, split)
            if (!validName(name) || name in RESERVED || !names.add(name)) return false
            if (entry.contains('\u0000') || entry.toByteArray().size > MAX_ENTRY_BYTES) return false
            total += entry.toByteArray().size
        }
        return total <= MAX_TOTAL_BYTES
    }

    private fun validName(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_NAME) return false
        if (name[0] !in 'A'..'Z' && name[0] !in 'a'..'z' && name[0] != '_') return false
        return name.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' }
    }
}
