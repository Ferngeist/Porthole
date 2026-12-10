package io.github.mthli.appine

/**
 * Loads libappine.so (implemented in hosts/android/src/lib.rs) and configures its logging.
 *
 * Every other JNI object and each caller that enters through another library handle calls
 * [ensureLoaded] first, so [init] has run before the first native call.
 */
internal object NativeLibrary {
    private var loaded = false

    /**
     * Loads the library (a no-op after the first call) and sends stderr to logcat; debug builds
     * also turn on the kernel layer's verbose log.
     */
    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        System.loadLibrary("appine")
        init(BuildConfig.DEBUG)
        loaded = true
    }

    @JvmStatic
    private external fun init(verbose: Boolean)
}
