package io.github.mthli.appine

/** Debug-only test hook exported by the test-hooks build; release has no native probe. */
internal object WorkspaceProbeNative {
    init {
        System.loadLibrary("appine")
    }

    @JvmStatic external fun probeReaim(machine: Long): Int
}
