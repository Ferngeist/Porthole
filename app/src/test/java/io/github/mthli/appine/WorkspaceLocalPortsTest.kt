package io.github.mthli.appine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

class WorkspaceLocalPortsTest {
    @Volatile private var guestListening = true
    private val ports =
        WorkspaceLocalPorts { _, port, client ->
            if (!guestListening) throw IOException("Nothing is listening")
            Greeting(port, client)
        }

    /** Sends its guest port, then holds the connection open until it is closed. */
    private class Greeting(
        private val port: Int,
        private val client: Socket,
    ) : LocalConnection {
        override fun start(onFinished: () -> Unit) = client.getOutputStream().write("$port\n".toByteArray())

        override fun close() = client.close()
    }

    @After
    fun closePorts() {
        for (workspace in ports.open.value.keys) ports.closeAll(workspace)
    }

    @Test
    fun closingAPortEndsItsConnectionsAndRefusesNewOnes() {
        val local = open("web", freePort())
        connect(local).use { client ->
            val reader = client.getInputStream().bufferedReader()
            assertEquals("${local.port}", reader.readLine())
            ports.close("web", local.port)
            assertEquals(-1, reader.read())
        }
        assertThrows(ConnectException::class.java) { connect(local) }
        assertTrue(ports.open.value.isEmpty())
    }

    @Test
    fun aPortTakenOnThePhoneIsServedOnAnother() {
        ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { taken ->
            val local = open("web", taken.localPort)
            assertNotEquals(taken.localPort, local.localPort)
            connect(local).use {
                assertEquals("${taken.localPort}", it.getInputStream().bufferedReader().readLine())
            }
        }
    }

    @Test
    fun aPortOutlivesConnectionsMadeWhileNothingListensInTheGuest() {
        val local = open("web", freePort())
        guestListening = false
        connect(local).use { assertEquals(-1, it.getInputStream().read()) }
        guestListening = true
        connect(local).use { assertEquals("${local.port}", it.getInputStream().bufferedReader().readLine()) }
    }

    @Test
    fun closingAWorkspaceLeavesAnothersPortsOpen() {
        val port = freePort()
        open("web", port)
        val other = open("other", port)
        ports.closeAll("web")
        assertEquals(mapOf("other" to listOf(other)), ports.open.value)
        connect(other).use { assertEquals("$port", it.getInputStream().bufferedReader().readLine()) }
    }

    @Test
    fun reopeningAPortOnAnotherAddressStopsServingTheFirst() {
        val first = open("web", freePort())
        // Another loopback address stands in for the phone's network address.
        ports.open("web", first.port, OTHER_ADDRESS)
        val moved =
            ports.open.value
                .getValue("web")
                .single()
        assertTrue(moved.onNetwork())
        assertThrows(ConnectException::class.java) { connect(first) }
        Socket(OTHER_ADDRESS, moved.localPort).use {
            it.soTimeout = 5_000
            assertEquals("${first.port}", it.getInputStream().bufferedReader().readLine())
        }
    }

    private fun open(
        workspace: String,
        port: Int,
    ): LocalPort {
        ports.open(workspace, port)
        return ports.open.value
            .getValue(workspace)
            .single()
    }

    private fun connect(local: LocalPort) = Socket(LOOPBACK, local.localPort).apply { soTimeout = 5_000 }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { it.localPort }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val OTHER_ADDRESS = "127.0.0.2"
    }
}
