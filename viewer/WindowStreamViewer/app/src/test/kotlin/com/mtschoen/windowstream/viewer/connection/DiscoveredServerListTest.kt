package com.mtschoen.windowstream.viewer.connection

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DiscoveredServerListTest {

    private val list = DiscoveredServerList()

    private fun server(
        serviceName: String = "chonkers",
        hostname: String = "chonkers",
        address: String = "192.168.1.10",
        controlPort: Int = 53234
    ) = DiscoveredServer(serviceName, hostname, address, controlPort)

    @Test
    fun `starts empty`() {
        assertEquals(emptyList<DiscoveredServer>(), list.servers)
    }

    @Test
    fun `upsert replaces the entry for a re-resolved service because the port changes`() {
        list.upsert(server(controlPort = 53234))
        list.upsert(server(controlPort = 61001))
        assertEquals(1, list.servers.size)
        assertEquals(61001, list.servers.single().controlPort)
    }

    @Test
    fun `orders servers by hostname`() {
        list.upsert(server(serviceName = "zulu", hostname = "zulu"))
        list.upsert(server(serviceName = "alpha", hostname = "alpha"))
        assertEquals(listOf("alpha", "zulu"), list.servers.map { it.hostname })
    }

    @Test
    fun `markLost returns false for an unknown service`() {
        assertFalse(list.markLost("nobody"))
    }

    @Test
    fun `a lost service stays visible until its removal is confirmed`() {
        list.upsert(server())
        assertTrue(list.markLost("chonkers"))
        assertEquals(1, list.servers.size)
        assertTrue(list.confirmRemoval("chonkers"))
        assertEquals(emptyList<DiscoveredServer>(), list.servers)
    }

    @Test
    fun `rediscovery during the debounce window cancels the removal`() {
        list.upsert(server())
        list.markLost("chonkers")
        list.upsert(server(controlPort = 61001))
        assertFalse(list.confirmRemoval("chonkers"))
        assertEquals(61001, list.servers.single().controlPort)
    }

    @Test
    fun `confirmRemoval on a service that was never lost is a no-op`() {
        list.upsert(server())
        assertFalse(list.confirmRemoval("chonkers"))
        assertEquals(1, list.servers.size)
    }

    @Test
    fun `finds a server by service name`() {
        list.upsert(server())
        assertEquals(53234, list.findByServiceName("chonkers")?.controlPort)
        assertNull(list.findByServiceName("llamabox"))
    }

    @Test
    fun `finds a server by hostname even when the service instance was renamed`() {
        list.upsert(server(serviceName = "chonkers (2)", hostname = "chonkers"))
        assertEquals("chonkers (2)", list.findFreshByHostname("chonkers")?.serviceName)
        assertNull(list.findFreshByHostname("llamabox"))
    }

    // ─── Freshness ────────────────────────────────────────────────────────────

    @Test
    fun `a resolved server starts fresh`() {
        list.upsert(server())
        assertTrue(list.isFresh("chonkers"))
        assertEquals("chonkers", list.firstFresh()?.serviceName)
    }

    @Test
    fun `markAllStale keeps servers listed but makes them undialable`() {
        list.upsert(server())
        list.upsert(server(serviceName = "llamabox", hostname = "llamabox"))

        list.markAllStale()

        assertEquals(2, list.servers.size)
        assertFalse(list.isFresh("chonkers"))
        assertNull(list.findFreshByHostname("chonkers"))
        assertNull(list.firstFresh())
    }

    @Test
    fun `a resolve after markAllStale restores only that server`() {
        list.upsert(server())
        list.upsert(server(serviceName = "llamabox", hostname = "llamabox"))
        list.markAllStale()

        list.upsert(server(controlPort = 64877))

        assertTrue(list.isFresh("chonkers"))
        assertFalse(list.isFresh("llamabox"))
        assertEquals(64877, list.findFreshByHostname("chonkers")?.controlPort)
        assertEquals("chonkers", list.firstFresh()?.serviceName)
    }

    @Test
    fun `an unknown service is not fresh`() {
        assertFalse(list.isFresh("nobody"))
    }

    @Test
    fun `confirming removal also drops freshness`() {
        list.upsert(server())
        list.markLost("chonkers")
        list.confirmRemoval("chonkers")
        assertFalse(list.isFresh("chonkers"))
        assertNull(list.firstFresh())
    }
}
