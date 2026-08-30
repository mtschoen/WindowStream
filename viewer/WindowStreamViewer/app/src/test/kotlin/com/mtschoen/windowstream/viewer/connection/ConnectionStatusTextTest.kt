package com.mtschoen.windowstream.viewer.connection

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConnectionStatusTextTest {

    private val discovered = ConnectionEndpoint.Discovered(
        hostname = "chonkers",
        host = "192.168.1.10",
        port = 53234
    )
    private val manual = ConnectionEndpoint.Manual(host = "192.168.1.10", port = 53234)

    @Test
    fun `describes discovering`() {
        assertEquals("searching", ConnectionStatusText.describe(ConnectionState.Discovering))
    }

    @Test
    fun `describes connecting with the discovered hostname`() {
        assertEquals(
            "connecting to chonkers",
            ConnectionStatusText.describe(ConnectionState.Connecting(discovered))
        )
    }

    @Test
    fun `describes a connected manual endpoint as host and port`() {
        assertEquals(
            "connected to 192.168.1.10:53234",
            ConnectionStatusText.describe(ConnectionState.Connected(manual))
        )
    }

    @Test
    fun `describes reconnecting with the remaining whole seconds`() {
        assertEquals(
            "reconnecting in 4s",
            ConnectionStatusText.describe(ConnectionState.Reconnecting(3, 4_000, "transport failure"))
        )
    }

    @Test
    fun `rounds a partial second up`() {
        assertEquals(
            "reconnecting in 2s",
            ConnectionStatusText.describe(ConnectionState.Reconnecting(1, 1_200, "transport failure"))
        )
    }

    @Test
    fun `never renders a zero-second reconnect`() {
        assertEquals(
            "reconnecting in 1s",
            ConnectionStatusText.describe(ConnectionState.Reconnecting(1, 0, "transport failure"))
        )
    }

    @Test
    fun `describes a failure with its reason`() {
        assertEquals(
            "failed: Address must be host:port",
            ConnectionStatusText.describe(ConnectionState.Failed("Address must be host:port"))
        )
    }

    @Test
    fun `retry applies while searching, reconnecting, or failed`() {
        assertTrue(ConnectionStatusText.isRetryable(ConnectionState.Discovering))
        assertTrue(ConnectionStatusText.isRetryable(ConnectionState.Reconnecting(1, 1_000, "x")))
        assertTrue(ConnectionStatusText.isRetryable(ConnectionState.Failed("x")))
    }

    @Test
    fun `retry does not apply while connecting or connected`() {
        assertFalse(ConnectionStatusText.isRetryable(ConnectionState.Connecting(discovered)))
        assertFalse(ConnectionStatusText.isRetryable(ConnectionState.Connected(discovered)))
    }
}
