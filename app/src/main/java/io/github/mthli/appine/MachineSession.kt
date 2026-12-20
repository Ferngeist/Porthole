package io.github.mthli.appine

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import java.io.File

private const val INIT_KEY_STORE = "store"
private const val INIT_KEY_NETWORK = "network"
private const val INIT_KEY_MEMORY_LIMIT = "memoryLimit"

/** Store, network, and memory-policy session for one isolated worker generation. */
internal class MachineSession(
    private val context: Context,
    private val store: File,
    private val transport: MachineTransport,
    private val state: MachineState,
) {
    private val initLock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var broker: WorkspaceNative.Broker? = null

    @Volatile
    private var network: NetworkBroker? = null

    @Volatile
    private var privatePathErrno = -1

    val ready: Boolean get() = initialized && !state.closing && !transport.deathConfirmed
    val isInitialized: Boolean get() = initialized
    val brokerEndpoint: WorkspaceNative.Broker? get() = broker
    val privatePathError: Int get() = privatePathErrno

    fun openJobsIfNeeded(memoryLimit: Long) {
        check(!state.closing)
        initialize(memoryLimit)
    }

    fun revoke() {
        broker?.revoke()
        network?.revoke()
    }

    fun networkOff() {
        network?.networkOff()
    }

    fun awaitBroker() {
        broker?.join()
    }

    fun brokerReady(): Boolean = broker?.joinReady() ?: true

    fun checkBroker() {
        broker?.checkFailure()
    }

    private fun initialize(memoryLimit: Long) {
        synchronized(initLock) {
            check(!state.closing)
            if (initialized) return
            val remote = checkNotNull(transport.remote)
            val storage = broker ?: WorkspaceNative.Broker(store.path, remote, transport.uid).also { broker = it }
            val internet = network(remote)
            val reply =
                transport.request(
                    MachineProtocol.INIT,
                    Bundle().apply {
                        putBinder(INIT_KEY_STORE, storage.endpoint)
                        putBinder(INIT_KEY_NETWORK, internet.endpoint)
                        putLong(INIT_KEY_MEMORY_LIMIT, memoryLimit)
                    },
                    WORKER_INIT_TIMEOUT_MS,
                )
            privatePathErrno = reply.getInt("privatePathErrno", -1)
            initialized = true
        }
    }

    private fun network(remote: IBinder): NetworkBroker =
        network ?: NetworkBroker(context, remote, transport.uid) {
            WorkspaceNetworkSwitch(context).enabled(store.name)
        }.also { network = it }
}
