package com.mtschoen.windowstream.viewer.control

import java.net.InetSocketAddress
import java.net.Socket

/**
 * Opens a control socket with a bounded connect timeout.
 *
 * `Socket(InetAddress, port)` blocks for as long as the OS wants to keep retrying the SYN, which
 * on Windows with a firewall silently dropping packets to a closed port means the viewer hangs
 * on the dial indefinitely: no failure, no backoff, no next attempt. Every connect therefore
 * goes through `connect(SocketAddress, timeout)` instead, so a dead endpoint fails fast enough
 * to become a ConnectFailed and let the reconnect backoff continue.
 *
 * Note that hostname resolution happens when [InetSocketAddress] is constructed and is NOT
 * covered by this timeout; it is instant for the IP literals mDNS supplies.
 */
internal class TimeoutAwareSocketFactory(
    private val connectTimeoutMilliseconds: Int,
    private val createSocket: () -> Socket = { Socket() }
) : (String, Int) -> Socket {

    override fun invoke(host: String, port: Int): Socket {
        val socket: Socket = createSocket()
        try {
            socket.connect(InetSocketAddress(host, port), connectTimeoutMilliseconds)
        } catch (throwable: Throwable) {
            // A half-open socket is of no use to anyone and would leak a file descriptor.
            runCatching { socket.close() }
            throw throwable
        }
        return socket
    }

    companion object {
        /** Long enough for a busy LAN host, short enough that backoff keeps moving. */
        const val DEFAULT_CONNECT_TIMEOUT_MILLISECONDS: Int = 5_000
    }
}
