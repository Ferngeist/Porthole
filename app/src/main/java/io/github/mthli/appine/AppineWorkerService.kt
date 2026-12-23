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
import java.io.File

/** Isolated worker for one host machine, its commands, file broker and network broker. */
class AppineWorkerService : Service() {
    private var generation: String? = null
    private var host: IBinder? = null
    private var machine: AppineWorkerMachine? = null
    private val main = Handler(Looper.getMainLooper())
    private val messenger =
        Messenger(
            Handler(Looper.getMainLooper()) { request ->
                handle(request)
                true
            },
        )

    private fun handle(request: Message) {
        val caller = request.replyTo
        if (request.sendingUid != applicationInfo.uid ||
            caller == null ||
            request.data.getString("generation") != generation
        ) {
            return
        }
        if (request.what == TERMINATE && (host == null || host == caller.binder)) {
            exitProcess()
            return
        }
        if (request.what == IDENTIFY && host == null) {
            try {
                caller.binder.linkToDeath({ exitProcess() }, 0)
                host = caller.binder
                send(caller, IDENTIFY, Bundle())
            } catch (_: RemoteException) {
                exitProcess()
            }
            return
        }
        if (host == caller.binder) dispatch(request, caller)
    }

    private fun dispatch(
        request: Message,
        caller: Messenger,
    ) {
        val requestId = request.data.getLong(REQUEST_ID_KEY)
        when (request.what) {
            MachineProtocol.INIT -> init(request, caller, requestId)
            MachineProtocol.SPAWN -> spawn(request, caller, requestId)
            MachineProtocol.STEP ->
                engine().step(request.data) { reply ->
                    main.post { send(caller, MachineProtocol.STEP, reply, requestId) }
                }
            MachineProtocol.FORGET -> request.data.getString("id")?.let { engine().forget(it) }
            MachineProtocol.BRIDGE -> bridge(request, caller, requestId)
        }
    }

    private fun init(
        request: Message,
        caller: Messenger,
        requestId: Long,
    ) {
        @Suppress("DEPRECATION")
        val store = request.data.getParcelable<ParcelFileDescriptor>("store") ?: return
        val network = request.data.getBinder("network")
        val memoryLimit = request.data.getLong("memoryLimit")
        engine().init(store, network, memoryLimit) { reply ->
            main.post { send(caller, MachineProtocol.INIT, reply, requestId) }
        }
    }

    private fun spawn(
        request: Message,
        caller: Messenger,
        requestId: Long,
    ) {
        engine().spawn(request.data) { reply ->
            main.post { send(caller, MachineProtocol.SPAWN, reply, requestId) }
        }
    }

    private fun bridge(
        request: Message,
        caller: Messenger,
        requestId: Long,
    ) {
        @Suppress("DEPRECATION")
        val descriptor = request.data.getParcelable<ParcelFileDescriptor>("fd") ?: return
        val port = request.data.getInt("port")
        if (port !in 1..MAX_PORT) {
            descriptor.close()
            return
        }
        engine().bridge(port, descriptor) { reply ->
            main.post { send(caller, MachineProtocol.BRIDGE, reply, requestId) }
        }
    }

    private fun engine(): AppineWorkerMachine =
        machine ?: AppineWorkerMachine(::exitProcess, ::privatePathErrno).also { machine = it }

    override fun onBind(intent: Intent): IBinder {
        check(Process.myUid() != applicationInfo.uid) { "Workspace must run under an isolated UID" }
        generation = requireNotNull(intent.action)
        return messenger.binder
    }

    // Drops only caches the kernel can rebuild; guest memory is bounded by the INIT memory limit.
    override fun onTrimMemory(level: Int) {
        machine?.trimMemory()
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

    internal companion object {
        const val IDENTIFY = MachineProtocol.IDENTIFY
        const val TERMINATE = MachineProtocol.TERMINATE
        const val PRIVATE_FIXTURE = "porthole-isolation-fixture"
        private const val MAX_PORT = 65_535
    }
}

private const val REQUEST_ID_KEY = "request"
