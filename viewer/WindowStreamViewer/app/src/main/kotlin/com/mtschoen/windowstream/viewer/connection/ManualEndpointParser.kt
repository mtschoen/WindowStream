package com.mtschoen.windowstream.viewer.connection

/**
 * Reads the manual `host:port` entry field.
 *
 * The port is split on the LAST colon so a bracketed IPv6 literal such as `[::1]:53234`
 * survives. The host half is handed on as typed; resolving it is the socket's job.
 */
object ManualEndpointParser {

    private const val MINIMUM_PORT: Int = 1
    private const val MAXIMUM_PORT: Int = 65535

    fun parse(rawText: String): ManualEndpointParseResult {
        val trimmed: String = rawText.trim()
        if (trimmed.isEmpty()) {
            return ManualEndpointParseResult.Invalid("Enter an address as host:port")
        }
        val separatorIndex: Int = trimmed.lastIndexOf(':')
        if (separatorIndex <= 0) {
            return ManualEndpointParseResult.Invalid("Address must be host:port")
        }
        // The trimmed text starts with a non-whitespace character and the separator is not at
        // index 0, so the host half always has content.
        val host: String = trimmed.substring(0, separatorIndex).trim()
        val portText: String = trimmed.substring(separatorIndex + 1).trim()
        val port: Int = portText.toIntOrNull()
            ?: return ManualEndpointParseResult.Invalid("Port \"$portText\" is not a number")
        if (port < MINIMUM_PORT || port > MAXIMUM_PORT) {
            return ManualEndpointParseResult.Invalid(
                "Port $port is outside $MINIMUM_PORT-$MAXIMUM_PORT"
            )
        }
        return ManualEndpointParseResult.Parsed(ConnectionEndpoint.Manual(host = host, port = port))
    }
}
