package io.github.mthli.appine

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.MILLISECONDS

/** Correlates requests for one worker generation, which cannot reconnect after losing its binding. */
internal class MachineRequests<T>(
    private val generation: String,
    private val workerUid: () -> Int,
) {
    private class Request<T>(
        val code: Int,
        val reply: CompletableFuture<T>,
    )

    private val pending = mutableMapOf<Long, Request<T>>()
    private var nextRequest = 0L
    private var disconnected: IOException? = null

    fun request(
        code: Int,
        timeoutMs: Long,
        send: (Long) -> Unit,
    ): T {
        val reply = CompletableFuture<T>()
        val id =
            synchronized(this) {
                disconnected?.let { throw it }
                (++nextRequest).also { pending[it] = Request(code, reply) }
            }
        try {
            send(id)
            return reply.get(timeoutMs, MILLISECONDS)
        } finally {
            synchronized(this) { pending.remove(id) }
        }
    }

    @Synchronized
    fun complete(
        generation: String?,
        uid: Int,
        code: Int,
        id: Long,
        reply: T,
    ) {
        if (generation != this.generation || uid != workerUid()) return
        val request = pending[id] ?: return
        if (request.code != code) return
        pending.remove(id)
        request.reply.complete(reply)
    }

    @Synchronized
    fun disconnect(error: IOException) {
        if (disconnected != null) return
        disconnected = error
        for (request in pending.values) request.reply.completeExceptionally(error)
        pending.clear()
    }
}
