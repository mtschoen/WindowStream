package com.mtschoen.windowstream.viewer.control

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException

class TimeoutAwareSocketFactoryTest {

    /** Records what it was asked to connect to instead of touching the network. */
    private class RecordingSocket(
        private val failure: Throwable? = null
    ) : java.net.Socket() {
        var requestedAddress: SocketAddress? = null
        var requestedTimeoutMilliseconds: Int? = null
        var closeCount: Int = 0

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            requestedAddress = endpoint
            requestedTimeoutMilliseconds = timeout
            failure?.let { throw it }
        }

        override fun close() {
            closeCount++
        }
    }

    @Test
    fun `connects to the requested host and port with the configured timeout`() {
        val socket = RecordingSocket()
        val factory = TimeoutAwareSocketFactory(
            connectTimeoutMilliseconds = 5_000,
            createSocket = { socket }
        )

        val result = factory("192.168.50.75", 64877)

        assertSame(socket, result)
        assertEquals(InetSocketAddress("192.168.50.75", 64877), socket.requestedAddress)
        assertEquals(5_000, socket.requestedTimeoutMilliseconds)
        assertEquals(0, socket.closeCount)
    }

    /**
     * The regression this exists for: a dial with no timeout blocks forever when the SYN is
     * silently dropped, so the reconnect never fails and never backs off.
     */
    @Test
    fun `the default timeout is bounded rather than infinite`() {
        val socket = RecordingSocket()
        val factory = TimeoutAwareSocketFactory(
            connectTimeoutMilliseconds =
                TimeoutAwareSocketFactory.DEFAULT_CONNECT_TIMEOUT_MILLISECONDS,
            createSocket = { socket }
        )

        factory("192.168.50.75", 64877)

        val timeout: Int = socket.requestedTimeoutMilliseconds ?: 0
        assertTrue(timeout in 1..30_000, "expected a bounded default timeout but got $timeout")
    }

    @Test
    fun `a timed-out connect closes the socket and propagates`() {
        val socket = RecordingSocket(failure = SocketTimeoutException("connect timed out"))
        val factory = TimeoutAwareSocketFactory(
            connectTimeoutMilliseconds = 5_000,
            createSocket = { socket }
        )

        assertThrows(SocketTimeoutException::class.java) {
            factory("192.168.50.75", 64877)
        }
        assertEquals(1, socket.closeCount, "a half-open socket must not be leaked")
    }
}
