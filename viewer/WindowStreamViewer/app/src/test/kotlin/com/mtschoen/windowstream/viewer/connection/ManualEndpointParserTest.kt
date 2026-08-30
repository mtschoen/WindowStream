package com.mtschoen.windowstream.viewer.connection

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ManualEndpointParserTest {

    private fun invalidReasonOf(rawText: String): String {
        val result: ManualEndpointParseResult = ManualEndpointParser.parse(rawText)
        return (result as ManualEndpointParseResult.Invalid).reason
    }

    private fun endpointOf(rawText: String): ConnectionEndpoint.Manual {
        val result: ManualEndpointParseResult = ManualEndpointParser.parse(rawText)
        return (result as ManualEndpointParseResult.Parsed).endpoint
    }

    @Test
    fun `parses host and port`() {
        assertEquals(ConnectionEndpoint.Manual("192.168.1.10", 53234), endpointOf("192.168.1.10:53234"))
    }

    @Test
    fun `trims surrounding whitespace`() {
        assertEquals(ConnectionEndpoint.Manual("chonkers", 5000), endpointOf("  chonkers : 5000  "))
    }

    @Test
    fun `splits a bracketed IPv6 literal on the last colon`() {
        assertEquals(ConnectionEndpoint.Manual("[fe80::1]", 53234), endpointOf("[fe80::1]:53234"))
    }

    @Test
    fun `accepts the port range boundaries`() {
        assertEquals(1, endpointOf("host:1").port)
        assertEquals(65535, endpointOf("host:65535").port)
    }

    @Test
    fun `rejects blank text`() {
        assertEquals("Enter an address as host:port", invalidReasonOf("   "))
    }

    @Test
    fun `rejects text with no colon`() {
        assertEquals("Address must be host:port", invalidReasonOf("192.168.1.10"))
    }

    @Test
    fun `rejects a leading colon because the host half would be empty`() {
        assertEquals("Address must be host:port", invalidReasonOf(":53234"))
    }

    @Test
    fun `rejects a non-numeric port`() {
        assertEquals("Port \"abc\" is not a number", invalidReasonOf("host:abc"))
    }

    @Test
    fun `rejects a port below the range`() {
        assertEquals("Port 0 is outside 1-65535", invalidReasonOf("host:0"))
    }

    @Test
    fun `rejects a port above the range`() {
        assertEquals("Port 70000 is outside 1-65535", invalidReasonOf("host:70000"))
    }
}
