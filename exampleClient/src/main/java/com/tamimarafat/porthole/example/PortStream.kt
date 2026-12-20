package com.tamimarafat.porthole.example

import android.content.ContentResolver
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.tamimarafat.porthole.api.WorkspaceApi
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.IOException

/** Opens a contract v2 port stream in rw mode and performs one HTTP/1.0 request. */
internal object PortStream {
    private const val MAX_RESPONSE_BYTES = 8 * 1024
    private const val RESPONSE_TIMEOUT_MS = 10_000L
    private const val REQUEST = "GET / HTTP/1.0\r\nHost: localhost\r\n\r\n"

    fun exchange(
        resolver: ContentResolver,
        key: String,
        port: Int,
    ): String {
        val stream =
            resolver.openFileDescriptor(WorkspaceApi.streamUri(key, port), "rw")
                ?: throw IOException("No workspace stream")
        return stream.use { readResponse(it.fileDescriptor) }
    }

    private fun writeRequest(fd: FileDescriptor) {
        val bytes = REQUEST.toByteArray()
        var written = 0
        while (written < bytes.size) {
            val count = Os.write(fd, bytes, written, bytes.size - written)
            if (count <= 0) throw IOException("Request write made no progress")
            written += count
        }
        Os.shutdown(fd, OsConstants.SHUT_WR)
    }

    private fun readResponse(fd: FileDescriptor): String {
        writeRequest(fd)
        val poll =
            StructPollfd().apply {
                this.fd = fd
                events = OsConstants.POLLIN.toShort()
            }
        val deadline = SystemClock.elapsedRealtime() + RESPONSE_TIMEOUT_MS
        val buffer = ByteArray(MAX_RESPONSE_BYTES)
        val response = ByteArrayOutputStream()
        var closed = false
        var done = false
        while (!done && response.size() < buffer.size) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0 || Os.poll(arrayOf(poll), remaining.toInt()) <= 0) {
                done = true
            } else {
                val count = Os.read(fd, buffer, 0, buffer.size - response.size())
                if (count <= 0) {
                    closed = count == 0
                    done = true
                } else {
                    response.write(buffer, 0, count)
                }
            }
        }
        return response.toString(Charsets.UTF_8.name()) + if (closed) "[closed]" else "[timeout]"
    }
}
