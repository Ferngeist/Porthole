package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PendingRequestsTest {
    private val pending = PendingRequests(clock = { 0L })
    private val flooder = AppCaller("com.example.flooder", 10_001, "ab".repeat(32), "Flooder")
    private val other = AppCaller("com.example.other", 10_002, "cd".repeat(32), "Other")

    @Test
    fun floodingAppKeepsOnlyItsNewestRequests() {
        val untouched = ask(other, "gateway")
        val tokens = (1..100).map { ask(flooder, "key-$it") }

        assertEquals(tokens.takeLast(PendingRequests.MAX_PER_APP), tokens.filter { pending.approval(it) != null })
        assertNotNull(pending.approval(untouched))
    }

    @Test
    fun repeatingAKeyReplacesOnlyThatRequest() {
        val tokens = (1..PendingRequests.MAX_PER_APP).map { ask(flooder, "key-$it") }
        val repeated = ask(flooder, "key-3")

        assertNull(pending.approval(tokens[2]))
        assertNotNull(pending.approval(repeated))
        assertNotNull(pending.approval(tokens[0]))
    }

    private fun ask(
        caller: AppCaller,
        key: String,
    ): String = pending.issue(caller, key, network = false, workspace = key, existing = false)
}
