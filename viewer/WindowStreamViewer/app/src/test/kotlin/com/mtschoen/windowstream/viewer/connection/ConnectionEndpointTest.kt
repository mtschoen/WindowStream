package com.mtschoen.windowstream.viewer.connection

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConnectionEndpointTest {

    private val chonkers = ConnectionEndpoint.Discovered(
        hostname = "chonkers",
        host = "192.168.1.10",
        port = 53234
    )

    private val chonkersRestarted = ConnectionEndpoint.Discovered(
        hostname = "chonkers",
        host = "192.168.1.10",
        port = 61001
    )

    private val llamabox = ConnectionEndpoint.Discovered(
        hostname = "llamabox",
        host = "192.168.1.20",
        port = 40001
    )

    private val manualA = ConnectionEndpoint.Manual("192.168.1.50", 5000)
    private val manualB = ConnectionEndpoint.Manual("192.168.1.51", 5001)

    @Test
    fun `two discovered endpoints with the same hostname are the same server`() {
        assertTrue(ConnectionEndpoint.representSameServer(chonkers, chonkersRestarted))
    }

    @Test
    fun `two discovered endpoints with different hostnames are different servers`() {
        assertFalse(ConnectionEndpoint.representSameServer(chonkers, llamabox))
    }

    @Test
    fun `two manual endpoints with the same host and port are the same server`() {
        assertTrue(
            ConnectionEndpoint.representSameServer(
                ConnectionEndpoint.Manual("192.168.1.50", 5000),
                manualA
            )
        )
    }

    @Test
    fun `two manual endpoints with different host or port are different servers`() {
        assertFalse(ConnectionEndpoint.representSameServer(manualA, manualB))
        assertFalse(
            ConnectionEndpoint.representSameServer(
                manualA,
                ConnectionEndpoint.Manual(manualA.host, manualA.port + 1)
            )
        )
    }

    @Test
    fun `a discovered endpoint and a manual endpoint are never the same server`() {
        assertFalse(ConnectionEndpoint.representSameServer(chonkers, manualA))
        assertFalse(ConnectionEndpoint.representSameServer(manualA, chonkers))
    }

    @Test
    fun `nothing previously connected is never the same server as something new`() {
        assertFalse(ConnectionEndpoint.representSameServer(null, chonkers))
    }
}
