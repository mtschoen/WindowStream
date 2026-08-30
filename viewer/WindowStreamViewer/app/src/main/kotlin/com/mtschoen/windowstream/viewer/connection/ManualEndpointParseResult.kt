package com.mtschoen.windowstream.viewer.connection

/** Outcome of reading the manual `host:port` entry field. */
sealed class ManualEndpointParseResult {

    /** The text named a usable endpoint. */
    data class Parsed(val endpoint: ConnectionEndpoint.Manual) : ManualEndpointParseResult()

    /** The text could not be read; [reason] is shown to the user verbatim. */
    data class Invalid(val reason: String) : ManualEndpointParseResult()
}
