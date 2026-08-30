package com.mtschoen.windowstream.viewer.connection

/** The connection lifecycle position reported by [ConnectionSupervisor]. */
sealed class ConnectionState {

    /** No endpoint chosen yet; waiting for mDNS to turn up a server or for manual entry. */
    object Discovering : ConnectionState()

    /** A connect attempt against [endpoint] is in flight. */
    data class Connecting(val endpoint: ConnectionEndpoint) : ConnectionState()

    /** The control connection to [endpoint] is live. */
    data class Connected(val endpoint: ConnectionEndpoint) : ConnectionState()

    /**
     * The connection dropped or a connect attempt failed, and attempt [attemptNumber] is
     * scheduled [delayMilliseconds] from now. Attempts are unlimited for as long as the
     * supervisor lives.
     */
    data class Reconnecting(
        val attemptNumber: Int,
        val delayMilliseconds: Long,
        val reason: String
    ) : ConnectionState()

    /** Terminal until the user retries; [reason] explains what needs fixing. */
    data class Failed(val reason: String) : ConnectionState()
}
