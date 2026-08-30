package com.mtschoen.windowstream.viewer.discovery

import java.net.InetAddress

data class ServerInformation(
    val hostname: String,
    val host: InetAddress,
    val controlPort: Int,
    val protocolMajorVersion: Int,
    val protocolMinorRevision: Int,
    /**
     * The mDNS instance name this server was resolved under, which is the identity NsdManager
     * reports on service loss. Empty for a hand-constructed record that did not come from live
     * discovery.
     */
    val serviceName: String = ""
)
