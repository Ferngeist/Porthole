package io.github.mthli.appine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

class WorkspaceUdpFrameTest {
    private fun parse(
        address: String,
        port: Int = 53,
        enabled: Boolean = true,
        payload: ByteArray = byteArrayOf(1, 2, 3),
    ): UdpDatagram? {
        val bytes = InetAddress.getByName(address).address
        val frame = ByteArray(1 + bytes.size + 2 + payload.size)
        frame[0] = (if (bytes.size == 4) 4 else 6).toByte()
        bytes.copyInto(frame, 1)
        frame[1 + bytes.size] = (port ushr 8).toByte()
        frame[2 + bytes.size] = port.toByte()
        payload.copyInto(frame, 1 + bytes.size + 2)
        return UdpFrame.parse(frame, enabled)
    }

    @Test
    fun hostileWorkerFramesToPrivateDestinationsAreRefusedEvenWithNetworkOn() {
        listOf(
            "10.0.2.2",
            "127.0.0.1",
            "192.168.1.1",
            "169.254.1.1",
            "100.64.0.1",
            "::1",
            "fc00::1",
            "fe80::1",
            "::ffff:10.0.0.1",
        ).forEach { assertNull(it, parse(it)) }
    }

    @Test
    fun globalDestinationsPassOnlyWhileNetworkIsOn() {
        listOf("1.1.1.1", "93.184.216.34", "2606:4700:4700::1111").forEach {
            val datagram = parse(it)
            assertNotNull(it, datagram)
            assertEquals(it, 53, datagram!!.port)
            assertEquals(it, InetAddress.getByName(it), datagram.address)
            assertArrayEquals(byteArrayOf(1, 2, 3), datagram.payload)
            assertNull(it, parse(it, enabled = false))
        }
    }

    @Test
    fun malformedAndInvalidPortFramesAreRefused() {
        assertNull(UdpFrame.parse(ByteArray(0), true))
        assertNull(UdpFrame.parse(byteArrayOf(4, 1, 2, 3), true))
        assertNull(UdpFrame.parse(byteArrayOf(5, 0, 0, 0, 0, 0, 0), true))
        assertNull(parse("1.1.1.1", port = 0))
        assertNull(parse("1.1.1.1", port = 65_536))
    }

    @Test
    fun receiveBufferHoldsTheLargestRelayFrame() {
        val maxPayload = 65_535 - 8
        val address = InetAddress.getByName("2606:4700:4700::1111")
        val payload = ByteArray(maxPayload)
        val frame = UdpFrame.encode(address, 53, payload, maxPayload)
        assertEquals(65_546, UdpFrame.RECEIVE_BUFFER)
        assertEquals(UdpFrame.RECEIVE_BUFFER, frame.size)
        val datagram = UdpFrame.parse(frame, true)
        assertNotNull(datagram)
        assertEquals(maxPayload, datagram!!.payload.size)
    }

    @Test
    fun encodeRoundTripsAddressPortAndPayload() {
        listOf("1.1.1.1", "2606:4700:4700::1111").forEach { text ->
            val address = InetAddress.getByName(text)
            val payload = "query".toByteArray()
            val frame = UdpFrame.encode(address, 5353, payload, payload.size)
            val datagram = UdpFrame.parse(frame, true)
            assertNotNull(text, datagram)
            assertEquals(text, address, datagram!!.address)
            assertEquals(text, 5353, datagram.port)
            assertArrayEquals(text, payload, datagram.payload)
        }
    }
}
