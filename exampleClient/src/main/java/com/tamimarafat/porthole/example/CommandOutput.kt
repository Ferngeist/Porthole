package com.tamimarafat.porthole.example

import android.os.SystemClock
import com.tamimarafat.porthole.api.WorkspaceApi
import java.io.ByteArrayOutputStream

internal data class CommandSummary(
    val text: String,
    val state: String?,
    val exitCode: Int?,
    val refusal: String?,
    val timedOut: Boolean,
)

/** Reads [WorkspaceApi.READ] from offset 0 until the command ends or, for services, produces output. */
internal object CommandOutput {
    private const val MAX_BYTES = 8 * 1024
    private const val TIMEOUT_MS = 15_000L
    private const val POLL_MS = 50L

    fun readUntilFinished(
        client: WorkspaceClient,
        command: String,
    ): CommandSummary = read(client, command, stopOnOutput = false)

    fun readUntilOutput(
        client: WorkspaceClient,
        command: String,
    ): CommandSummary = read(client, command, stopOnOutput = true)

    private fun read(
        client: WorkspaceClient,
        command: String,
        stopOnOutput: Boolean,
    ): CommandSummary {
        val output = ByteArrayOutputStream()
        var offset = 0L
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (true) {
            val frame = client.read(command, offset)
            if (frame.refusal != null) return summary(output, frame, timedOut = false)
            if (frame.output.isNotEmpty()) output.write(frame.output)
            offset = frame.offset + frame.output.size
            val done = frame.state != WorkspaceApi.STATE_RUNNING
            val ready = stopOnOutput && output.size() > 0
            if (done || ready || output.size() >= MAX_BYTES) return summary(output, frame, timedOut = false)
            if (SystemClock.elapsedRealtime() >= deadline) return summary(output, frame, timedOut = true)
            SystemClock.sleep(POLL_MS)
        }
    }

    private fun summary(
        output: ByteArrayOutputStream,
        frame: WorkspaceClient.Read,
        timedOut: Boolean,
    ): CommandSummary =
        CommandSummary(
            text = output.toString(Charsets.UTF_8.name()),
            state = frame.state,
            exitCode = frame.exitCode,
            refusal = frame.refusal,
            timedOut = timedOut,
        )

    fun describe(summary: CommandSummary): String {
        val suffix = if (summary.timedOut) " [timeout]" else ""
        val retry = if (summary.refusal != null) " [${summary.refusal}]" else ""
        val exit = summary.exitCode?.let { " $it" } ?: ""
        val state = summary.state?.let { "[$it$exit]" } ?: ""
        return "${summary.text}$state$retry$suffix"
    }
}
