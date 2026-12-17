package io.github.mthli.appine

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.concurrent.thread

/** Isolated worker for either fixed maintenance or one live workspace job generation. */
class AppineWorkerService : Service() {
    private var generation: String? = null
    private var host: IBinder? = null
    private var started = false
    private var jobs: AppineWorkerJobs? = null
    private val main = Handler(Looper.getMainLooper())
    private val messenger =
        Messenger(
            Handler(Looper.getMainLooper()) { request ->
                val caller = request.replyTo
                if (request.sendingUid != applicationInfo.uid ||
                    caller == null ||
                    request.data.getString("generation") != generation
                ) {
                    return@Handler true
                }
                if (request.what == TERMINATE && (host == null || host == caller.binder)) {
                    exitProcess()
                } else if (request.what == IDENTIFY && host == null) {
                    try {
                        caller.binder.linkToDeath({ exitProcess() }, 0)
                        host = caller.binder
                        send(caller, IDENTIFY, Bundle())
                    } catch (_: RemoteException) {
                        exitProcess()
                    }
                } else if (host == caller.binder) {
                    when (request.what) {
                        DIAGNOSE, COMMIT_NOTE ->
                            if (!started) {
                                val store = request.data.getBinder("store") ?: return@Handler true
                                started = true
                                val action = request.what
                                thread(name = "porthole-alpine") {
                                    val result = Bundle()
                                    // Failures from native start/run must be reported to the caller.
                                    @Suppress("TooGenericExceptionCaught")
                                    try {
                                        NativeLibrary.ensureLoaded()
                                        val machine =
                                            WorkspaceNative.start(
                                                WorkspaceNative.Client(store),
                                                0,
                                                null,
                                            )
                                        check(machine != 0L) { "Cannot start Alpine" }
                                        try {
                                            result.putString("output", runFixed(machine, action))
                                            if (action ==
                                                DIAGNOSE
                                            ) {
                                                result.putInt("privatePathErrno", privatePathErrno())
                                            }
                                        } finally {
                                            NativeMachine.stop(machine)
                                        }
                                    } catch (error: Exception) {
                                        result.putString(
                                            "error",
                                            (error.message ?: error.javaClass.simpleName).take(MAX_OUTPUT),
                                        )
                                    }
                                    send(caller, action, result)
                                }
                            }
                        WorkerJobProtocol.INIT ->
                            if (!started || jobs != null) {
                                val store = request.data.getBinder("store") ?: return@Handler true
                                val requestId = request.data.getLong(REQUEST_ID_KEY)
                                started = true
                                val engine = jobs ?: AppineWorkerJobs(::exitProcess).also { jobs = it }
                                engine.init(
                                    store,
                                    request.data.getBinder("network"),
                                    request.data.getLong("memoryLimit"),
                                ) { reply ->
                                    main.post { send(caller, WorkerJobProtocol.INIT, reply, requestId) }
                                }
                            }
                        WorkerJobProtocol.STEP -> {
                            val requestId = request.data.getLong(REQUEST_ID_KEY)
                            jobs?.step(request.data) { reply ->
                                main.post { send(caller, WorkerJobProtocol.STEP, reply, requestId) }
                            }
                        }
                        WorkerJobProtocol.NETWORK_OFF -> jobs?.networkOff()
                        WorkerJobProtocol.FORGET -> request.data.getString("job")?.let { jobs?.forget(it) }
                        WorkerJobProtocol.LISTENING ->
                            jobs?.let { engine ->
                                val requestId = request.data.getLong(REQUEST_ID_KEY)
                                engine.listening(request.data.getInt("port")) { reply ->
                                    main.post { send(caller, WorkerJobProtocol.LISTENING, reply, requestId) }
                                }
                            }
                        WorkerJobProtocol.BRIDGE ->
                            bridge(request, caller, WorkerJobProtocol.BRIDGE, jobs?.let { it::bridge })
                    }
                }
                true
            },
        )

    /** Relays the request's descriptor through [attach], the running engine's bridge; closes it without one. */
    private fun bridge(
        request: Message,
        caller: Messenger,
        code: Int,
        attach: ((Int, ParcelFileDescriptor, (Bundle) -> Unit) -> Unit)?,
    ) {
        @Suppress("DEPRECATION")
        val descriptor = request.data.getParcelable<ParcelFileDescriptor>("fd") ?: return
        val port = request.data.getInt("port")
        if (attach == null || port !in 1..MAX_SERVICE_PORT) {
            descriptor.close()
            return
        }
        val requestId = request.data.getLong(REQUEST_ID_KEY)
        attach(port, descriptor) { reply -> main.post { send(caller, code, reply, requestId) } }
    }

    override fun onBind(intent: Intent): IBinder {
        check(Process.myUid() != applicationInfo.uid) { "Workspace must run under an isolated UID" }
        generation = requireNotNull(intent.action)
        return messenger.binder
    }

    // Drops only caches the kernel can rebuild; guest memory is bounded by the INIT memory limit.
    override fun onTrimMemory(level: Int) {
        jobs?.trimMemory()
    }

    override fun onUnbind(intent: Intent): Boolean {
        exitProcess()
        return false
    }

    private fun send(
        to: Messenger,
        code: Int,
        result: Bundle,
        request: Long = 0,
    ) {
        try {
            to.send(
                Message.obtain().apply {
                    what = code
                    data =
                        result.apply {
                            putString("generation", generation)
                            putLong(REQUEST_ID_KEY, request)
                        }
                },
            )
        } catch (_: RemoteException) {
            exitProcess()
        }
    }

    private fun exitProcess() = Process.killProcess(Process.myPid())

    // No supplied paths; instrumentation can create a benign fixture at this fixed filename.
    private fun privatePathErrno(): Int =
        try {
            val file = File(applicationInfo.dataDir, "files/$PRIVATE_FIXTURE")
            Os.close(Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0))
            0
        } catch (error: ErrnoException) {
            error.errno
        }

    private fun runFixed(
        machine: Long,
        action: Int,
    ): String {
        val script =
            when (action) {
                DIAGNOSE -> "test -s /etc/alpine-release && cat /etc/alpine-release && uname -m"
                COMMIT_NOTE -> "mv -fT -- ${LocalWorkspace.STAGED_NOTE} ${LocalWorkspace.NOTE} && sync -f /root"
                else -> error("Not a workspace action")
            }
        val console = NativeConsole.openConsole(machine, 24, 120)
        check(console >= 0) { "Cannot open Alpine console" }
        try {
            val shell = "/bin/busybox"
            val pid =
                NativeConsole.spawn(
                    machine,
                    console,
                    shell,
                    arrayOf(shell, "sh", "-c", script),
                    arrayOf("PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"),
                )
            check(pid > 0) { "Cannot run Alpine diagnostic" }
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (true) {
                val size = NativeConsole.read(machine, console, buffer)
                check(size >= 0) { "Alpine console closed unexpectedly" }
                if (size == 0) break
                output.write(buffer, 0, minOf(size, MAX_OUTPUT - output.size()))
            }
            val text = output.toString(Charsets.UTF_8.name()).trim()
            val exit = NativeConsole.waitFor(machine, pid)
            check(exit == 0) { "Alpine exited $exit: $text" }
            return text
        } finally {
            NativeConsole.closeConsole(machine, console)
        }
    }

    internal companion object {
        const val IDENTIFY = 1
        const val DIAGNOSE = 2
        const val COMMIT_NOTE = 3
        const val TERMINATE = 4
        const val PRIVATE_FIXTURE = "porthole-isolation-fixture"
        private const val MAX_SERVICE_PORT = 65_535
        private const val MAX_OUTPUT = 4096
    }
}

private const val REQUEST_ID_KEY = "request"
