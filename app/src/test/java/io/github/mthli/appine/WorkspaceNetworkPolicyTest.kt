package io.github.mthli.appine

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

class WorkspaceNetworkPolicyTest {
    private val rawSocket = 3

    private fun refusal(
        address: String,
        enabled: Boolean = true,
        type: Int = WorkspaceNetworkPolicy.SOCK_STREAM,
        port: Int = 443,
    ) = WorkspaceNetworkPolicy.refusal(enabled, type, InetAddress.getByName(address).address, port)

    @Test
    fun aWorkspaceWithNetworkOffReachesNothing() {
        assertEquals(WorkspaceNetworkPolicy.EACCES, refusal("93.184.216.34", enabled = false))
        assertEquals(WorkspaceNetworkPolicy.EACCES, refusal("2606:4700:4700::1111", enabled = false))
    }

    @Test
    fun onlyGlobalAddressesAreReachable() {
        val global =
            listOf(
                "8.8.8.8",
                "172.15.0.1",
                "172.32.0.1",
                "100.63.255.255",
                "100.128.0.1",
                "2606:4700:4700::1111",
                "64:ff9b::808:808",
                "2002:808:808::1",
            )
        val local =
            listOf(
                "0.0.0.0",
                "10.0.0.1",
                "127.0.0.1",
                "169.254.1.1",
                "172.16.0.1",
                "172.31.255.255",
                "192.168.1.1",
                "100.64.0.1",
                "100.127.255.255",
                "192.0.2.1",
                "198.18.0.1",
                "198.51.100.1",
                "203.0.113.1",
                "224.0.0.1",
                "255.255.255.255",
                "::",
                "::1",
                "fc00::1",
                "fe80::1",
                "ff02::1",
                "2001:db8::1",
                "64:ff9b::a00:1",
                "2002:a00:1::1",
                "::ffff:10.0.0.1",
                "::ffff:192.168.1.1",
            )
        global.forEach { assertEquals(it, 0, refusal(it)) }
        local.forEach { assertEquals(it, WorkspaceNetworkPolicy.ENETUNREACH, refusal(it)) }
    }

    @Test
    fun malformedRequestsAreRefusedBeforeAnySocketExists() {
        val ok = byteArrayOf(8, 8, 8, 8)
        assertEquals(WorkspaceNetworkPolicy.EINVAL, WorkspaceNetworkPolicy.refusal(true, rawSocket, ok, 53))
        assertEquals(
            WorkspaceNetworkPolicy.EINVAL,
            WorkspaceNetworkPolicy.refusal(true, WorkspaceNetworkPolicy.SOCK_DGRAM, ok, 0),
        )
        assertEquals(
            WorkspaceNetworkPolicy.EINVAL,
            WorkspaceNetworkPolicy.refusal(true, WorkspaceNetworkPolicy.SOCK_DGRAM, ok, 65536),
        )
        assertEquals(
            WorkspaceNetworkPolicy.EINVAL,
            WorkspaceNetworkPolicy.refusal(true, WorkspaceNetworkPolicy.SOCK_DGRAM, ByteArray(5), 53),
        )
        assertEquals(0, WorkspaceNetworkPolicy.refusal(true, WorkspaceNetworkPolicy.SOCK_DGRAM, ok, 53))
    }
}
