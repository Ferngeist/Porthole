package io.github.mthli.appine

private const val MAX_JOB_CWD_BYTES = 1024
private const val MAX_JOB_ARGV_BYTES = 16 * 1024
private const val UTF8_ONE_BYTE_LIMIT = 0x80
private const val UTF8_TWO_BYTE_LIMIT = 0x800
private const val UTF8_SUPPLEMENTARY_BYTES = 4
private const val UTF8_THREE_BYTE_LENGTH = 3

/** The one private protocol between the host and an isolated worker. */
internal object MachineProtocol {
    const val IDENTIFY = 1
    const val TERMINATE = 2
    const val INIT = 3
    const val SPAWN = 4
    const val STEP = 5
    const val FORGET = 6
    const val BRIDGE = 7

    const val TAIL = 128 * 1024
    const val CHUNK = 16 * 1024
    const val MAX_JOBS = 32
    const val MAX_ARGUMENTS = 64
    const val LIVE = 1
    const val EXITED = 2
    const val STOPPED = 3
    const val LAUNCH_FAILED = 4
    const val NO_JOB = 5

    fun valid(
        argv: Array<out String>,
        cwd: String,
    ): Boolean = validArgv(argv) && validCwd(cwd)

    fun validArgv(argv: Array<out String>): Boolean {
        if (argv.isEmpty() || argv.size > MAX_ARGUMENTS) return false
        if (argv[0].isEmpty() || argv[0].startsWith('-')) return false
        // At most MAX_ARGUMENTS sizes of at most 4096 each, so the sum cannot overflow.
        val sizes = argv.map { utf8Length(it, 4096) }
        return sizes.none { it < 0 } && sizes.sum() <= MAX_JOB_ARGV_BYTES
    }

    private fun validCwd(cwd: String): Boolean =
        utf8Length(cwd, MAX_JOB_CWD_BYTES) >= 0 && !cwd.startsWith('/') && ".." !in cwd.split('/')

    private fun utf8Length(
        value: String,
        max: Int,
    ): Int {
        if (value.length > max) return -1
        // -1 marks a rejected value (NUL, lone surrogate or over max) and ends the scan.
        var length = 0
        var index = 0
        while (length >= 0 && index < value.length) {
            val c = value[index++]
            val bytes =
                when {
                    c == '\u0000' -> -1
                    c.code < UTF8_ONE_BYTE_LIMIT -> 1
                    c.code < UTF8_TWO_BYTE_LIMIT -> 2
                    c.isHighSurrogate() && index < value.length && value[index++].isLowSurrogate() ->
                        UTF8_SUPPLEMENTARY_BYTES
                    c.isSurrogate() -> -1
                    else -> UTF8_THREE_BYTE_LENGTH
                }
            length = if (bytes < 0 || length + bytes > max) -1 else length + bytes
        }
        return length
    }
}
