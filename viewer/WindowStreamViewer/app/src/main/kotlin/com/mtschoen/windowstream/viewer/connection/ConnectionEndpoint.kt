package com.mtschoen.windowstream.viewer.connection

/**
 * A control endpoint a connection attempt can target.
 *
 * The two variants differ in how they are recovered after a connection is lost.
 * A [Discovered] endpoint must be re-resolved through mDNS, because the coordinator's TCP
 * control port is ephemeral and changes on every server restart. A [Manual] endpoint was typed
 * by the user, so it is retried verbatim.
 */
sealed class ConnectionEndpoint {

    /** The address to open a socket to. */
    abstract val host: String

    /** The TCP control port to open a socket to. */
    abstract val port: Int

    /** Short label for the connection status chip and the server list. */
    abstract val displayName: String

    /** A server found through mDNS discovery. */
    data class Discovered(
        val hostname: String,
        override val host: String,
        override val port: Int
    ) : ConnectionEndpoint() {
        override val displayName: String get() = hostname
    }

    /** A host and port the user typed into the manual-entry field. */
    data class Manual(
        override val host: String,
        override val port: Int
    ) : ConnectionEndpoint() {
        override val displayName: String get() = "$host:$port"
    }

    companion object {
        /**
         * Whether [previous] and [next] identify the same physical server.
         *
         * Native window handles are only meaningful on the server that issued them, so anything
         * that replays state captured against [previous] (such as a window-reopen plan) must
         * check this before applying it to a connection against [next].
         *
         * A [Discovered] server's identity is its mDNS hostname: its address and port are
         * re-resolved on every reconnect and are not stable. A [Manual] endpoint's identity is
         * its host and port verbatim, since the user typed them and nothing rediscovers them.
         * A null [previous] (nothing was connected before) and a [Discovered]/[Manual] mismatch
         * both count as different servers - there is no way to prove they are the same machine.
         */
        fun representSameServer(previous: ConnectionEndpoint?, next: ConnectionEndpoint): Boolean =
            when {
                previous == null -> false
                previous is Discovered && next is Discovered -> previous.hostname == next.hostname
                previous is Manual && next is Manual ->
                    previous.host == next.host && previous.port == next.port
                else -> false
            }
    }
}
