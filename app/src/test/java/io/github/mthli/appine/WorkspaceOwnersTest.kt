package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceOwnersTest {
    private val digest = "ab".repeat(32)
    private val owner = AppOwner("com.example.gateway", digest)

    @Test
    fun ownerRecordRoundTripsItsFields() {
        val record = WorkspaceOwnerRecord("gateway-2", "gateway", owner)
        assertEquals(record, WorkspaceOwnerRecord.decode(record.encode()))
    }

    @Test
    fun signedDigestListRoundTrips() {
        val record =
            WorkspaceOwnerRecord(
                "gateway",
                "key-1",
                AppOwner("com.example.gateway", "$digest:${"cd".repeat(32)}"),
            )
        assertEquals(record, WorkspaceOwnerRecord.decode(record.encode()))
    }

    @Test
    fun malformedOwnerRecordsAreRejected() {
        val valid = WorkspaceOwnerRecord("gateway", "key-1", owner).encode()
        assertNull(WorkspaceOwnerRecord.decode("$valid extra"))
        assertNull(WorkspaceOwnerRecord.decode(valid.replace(digest, digest.uppercase())))
        assertNull(WorkspaceOwnerRecord.decode(valid.replace("com.example.gateway", "com.example%20gateway")))
        assertNull(WorkspaceOwnerRecord.decode(valid.replace("gateway", "../gateway")))
    }
}
