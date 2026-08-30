package com.mtschoen.windowstream.viewer.connection

/**
 * A WindowStream coordinator seen on the local network, in Android-free form.
 *
 * Two identifiers are carried deliberately:
 * - [serviceName] is the mDNS instance name. It is the identity NsdManager reports on both
 *   `onServiceFound` and `onServiceLost`, so it is the key the discovered-server list uses.
 *   mDNS conflict resolution can rename an instance (for example to "chonkers (2)") when a
 *   stale registration is still cached, so it is not stable across a server restart.
 * - [hostname] comes from the TXT record and names the machine. It survives a server restart
 *   and is therefore what reconnection preference matches on, and what the user sees.
 *
 * [controlPort] is the coordinator's TCP control port. It is ephemeral: the server picks a new
 * one on every restart, so a cached value must never be reused for reconnection.
 */
data class DiscoveredServer(
    val serviceName: String,
    val hostname: String,
    val address: String,
    val controlPort: Int
) {
    /** The endpoint to hand to a connect attempt for this server. */
    fun toEndpoint(): ConnectionEndpoint.Discovered = ConnectionEndpoint.Discovered(
        hostname = hostname,
        host = address,
        port = controlPort
    )
}
