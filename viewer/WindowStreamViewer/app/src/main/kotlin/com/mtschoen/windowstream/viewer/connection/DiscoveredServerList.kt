package com.mtschoen.windowstream.viewer.connection

/**
 * The set of servers currently believed to be on the network, keyed by mDNS service name.
 *
 * Re-resolution replaces the cached entry wholesale rather than merging, because the
 * coordinator's TCP control port is ephemeral and a re-resolve is the only way to learn the
 * new one.
 *
 * Removal is two-phase. NsdManager flaps `onServiceLost` / `onServiceFound` for services that
 * never actually went away, so [markLost] only arms a removal; the entry stays visible until
 * [confirmRemoval] fires after the debounce window. An [upsert] in between disarms it.
 *
 * Entries are additionally either FRESH or STALE. A server that is force-killed sends no mDNS
 * goodbye, so `onServiceLost` never fires and the entry sits there advertising a control port
 * that died with it. [markAllStale] is what a connection loss calls: after it, an entry only
 * counts again once a resolve that happened AFTER the loss has replaced it. Everything stays
 * listed for the UI either way; staleness only gates what may be dialed.
 */
class DiscoveredServerList {

    private val entries: MutableMap<String, DiscoveredServer> = linkedMapOf()
    private val pendingRemovals: MutableSet<String> = mutableSetOf()
    private val freshServiceNames: MutableSet<String> = mutableSetOf()

    /** Known servers, ordered by the hostname shown to the user. Includes stale entries. */
    val servers: List<DiscoveredServer>
        get() = entries.values.sortedBy { it.hostname }

    /**
     * Adds or replaces the entry for the server's service name, disarms any pending removal, and
     * marks it fresh: this came from a live resolve, so its control port is current.
     */
    fun upsert(server: DiscoveredServer) {
        pendingRemovals.remove(server.serviceName)
        entries[server.serviceName] = server
        freshServiceNames.add(server.serviceName)
    }

    /**
     * Marks every entry stale. Their cached control ports cannot be trusted until a resolve
     * refreshes them, because the coordinator picks a new ephemeral port on every restart.
     */
    fun markAllStale() {
        freshServiceNames.clear()
    }

    /**
     * Marks every entry with this TXT-record hostname stale. Used when a dial against it failed:
     * that address is proven bad, whatever the resolve claimed, so it must not be dialed again
     * until something re-resolves it.
     */
    fun markStaleByHostname(hostname: String) {
        freshServiceNames.removeAll(
            entries.values.filter { it.hostname == hostname }.map { it.serviceName }.toSet()
        )
    }

    /** Whether [serviceName] has been resolved since the last [markAllStale]. */
    fun isFresh(serviceName: String): Boolean = serviceName in freshServiceNames

    /**
     * Arms a debounced removal for [serviceName].
     * Returns false when the service is unknown, in which case there is nothing to schedule.
     */
    fun markLost(serviceName: String): Boolean {
        if (!entries.containsKey(serviceName)) {
            return false
        }
        pendingRemovals.add(serviceName)
        return true
    }

    /**
     * Removes [serviceName] if its removal is still armed.
     * Returns false when the service was rediscovered during the debounce window.
     */
    fun confirmRemoval(serviceName: String): Boolean {
        if (!pendingRemovals.remove(serviceName)) {
            return false
        }
        entries.remove(serviceName)
        freshServiceNames.remove(serviceName)
        return true
    }

    /** The entry for [serviceName], fresh or not, or null when it is not currently known. */
    fun findByServiceName(serviceName: String): DiscoveredServer? = entries[serviceName]

    /** The first FRESH entry whose TXT-record hostname is [hostname]. */
    fun findFreshByHostname(hostname: String): DiscoveredServer? =
        entries.values.firstOrNull { it.hostname == hostname && isFresh(it.serviceName) }

    /** The first FRESH entry in hostname order, or null when nothing has been resolved lately. */
    fun firstFresh(): DiscoveredServer? = servers.firstOrNull { isFresh(it.serviceName) }
}
