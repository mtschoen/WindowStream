package com.mtschoen.windowstream.viewer.connection

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Decides which server the viewer should be talking to, and when to try again after it stops.
 *
 * The supervisor is deliberately free of Android, sockets, and sleeping. Every transition is a
 * synchronous function of the current state plus one [ConnectionEvent]; anything that has to
 * wait or perform I/O comes back as a [ConnectionDirective] for the host to run and feed the
 * resulting event back in. Time enters only through [currentTimeMilliseconds].
 *
 * Reconnection policy:
 * - Attempts are unlimited for as long as the supervisor lives, spaced by [BackoffPolicy].
 * - A server found through mDNS is reconnected to by rediscovery, never by reusing its cached
 *   port: the coordinator's TCP control port is ephemeral and changes on every server restart.
 * - For a grace period after a drop, only the server with the same TXT-record hostname is
 *   accepted. Once that window passes, any discovered server will do. This keeps a viewer from
 *   hopping to a neighbouring machine the instant its own server is restarted.
 * - A manually entered endpoint pins the supervisor: it is retried verbatim and discovery never
 *   overrides it, until the user picks a discovered server instead.
 *
 * [handle] is synchronized because events arrive from several coroutines (discovery, the connect
 * attempt, the control connection's incoming flow, and the UI thread).
 */
class ConnectionSupervisor(
    private val currentTimeMilliseconds: () -> Long,
    private val backoffPolicy: BackoffPolicy = BackoffPolicy(),
    private val preferredServerGracePeriodMilliseconds: Long =
        DEFAULT_PREFERRED_SERVER_GRACE_PERIOD_MILLISECONDS,
    private val serverRemovalDebounceMilliseconds: Long =
        DEFAULT_SERVER_REMOVAL_DEBOUNCE_MILLISECONDS
) {
    private val serverList = DiscoveredServerList()

    private val stateFlow: MutableStateFlow<ConnectionState> =
        MutableStateFlow(ConnectionState.Discovering)
    private val serversFlow: MutableStateFlow<List<DiscoveredServer>> =
        MutableStateFlow(emptyList())

    /** Where the connection currently stands. */
    val state: StateFlow<ConnectionState> = stateFlow.asStateFlow()

    /** Servers currently believed to be on the network, ordered by hostname. */
    val servers: StateFlow<List<DiscoveredServer>> = serversFlow.asStateFlow()

    private var preferredHostname: String? = null
    private var pinnedManualEndpoint: ConnectionEndpoint.Manual? = null
    private var preferenceExpiresAtMilliseconds: Long = 0
    private var attemptNumber: Int = 0

    // Monotonic identity for the connect attempt currently in flight. Distinct from
    // [attemptNumber] above, which counts retries for backoff spacing and resets to zero on
    // every fresh connect: two different attempts against the identical endpoint can carry the
    // same attemptNumber, so it cannot tell a superseded result from a current one. This counter
    // never resets, which is what lets onConnectSucceeded/onConnectFailed drop a result whose
    // attempt id does not match the one [startConnect] most recently issued.
    private var nextConnectAttemptId: Long = 0
    private var currentConnectAttemptId: Long = 0

    /** Applies [event] and returns the work the host must perform. */
    @Synchronized
    fun handle(event: ConnectionEvent): List<ConnectionDirective> = when (event) {
        is ConnectionEvent.ServerDiscovered -> onServerDiscovered(event.server)
        is ConnectionEvent.ServerLost -> onServerLost(event.serviceName)
        is ConnectionEvent.ServerRemovalConfirmed -> onServerRemovalConfirmed(event.serviceName)
        is ConnectionEvent.ConnectSucceeded -> onConnectSucceeded(event.endpoint, event.attemptId)
        is ConnectionEvent.ConnectFailed -> onConnectFailed(event.endpoint, event.attemptId, event.reason)
        is ConnectionEvent.ConnectionLost -> onConnectionLost(event.reason)
        is ConnectionEvent.UserSelectedServer -> onUserSelectedServer(event.serviceName)
        is ConnectionEvent.UserEnteredManualEndpoint -> onUserEnteredManualEndpoint(event.rawText)
        ConnectionEvent.UserRetried -> onUserRetried()
        ConnectionEvent.RetryTimerElapsed -> onRetryTimerElapsed()
    }

    private fun onServerDiscovered(server: DiscoveredServer): List<ConnectionDirective> {
        serverList.upsert(server)
        serversFlow.value = serverList.servers
        val current: ConnectionState = stateFlow.value
        val isSearching: Boolean =
            current is ConnectionState.Discovering || current is ConnectionState.Reconnecting
        if (!isSearching) {
            return emptyList()
        }
        if (!shouldAutoConnectTo(server)) {
            return emptyList()
        }
        return startConnect(server.toEndpoint())
    }

    private fun onServerLost(serviceName: String): List<ConnectionDirective> =
        if (serverList.markLost(serviceName)) {
            listOf(
                ConnectionDirective.ScheduleServerRemoval(
                    serviceName = serviceName,
                    delayMilliseconds = serverRemovalDebounceMilliseconds
                )
            )
        } else {
            emptyList()
        }

    private fun onServerRemovalConfirmed(serviceName: String): List<ConnectionDirective> {
        if (serverList.confirmRemoval(serviceName)) {
            serversFlow.value = serverList.servers
        }
        return emptyList()
    }

    private fun onConnectSucceeded(endpoint: ConnectionEndpoint, attemptId: Long): List<ConnectionDirective> {
        val current: ConnectionState = stateFlow.value
        if (current !is ConnectionState.Connecting ||
            current.endpoint != endpoint ||
            attemptId != currentConnectAttemptId
        ) {
            return emptyList()
        }
        attemptNumber = 0
        stateFlow.value = ConnectionState.Connected(endpoint)
        return emptyList()
    }

    private fun onConnectFailed(
        endpoint: ConnectionEndpoint,
        attemptId: Long,
        reason: String
    ): List<ConnectionDirective> {
        val current: ConnectionState = stateFlow.value
        if (current !is ConnectionState.Connecting ||
            current.endpoint != endpoint ||
            attemptId != currentConnectAttemptId
        ) {
            return emptyList()
        }
        if (endpoint !is ConnectionEndpoint.Discovered) {
            // A manual endpoint is the user's instruction, not a guess; keep retrying it verbatim.
            return scheduleNextAttempt(reason)
        }
        // The dial proved this address wrong whatever the resolve claimed - a resolve served from
        // the OS mDNS cache can hand back the port a restarted server no longer listens on. Mark
        // it unusable and re-browse, so retries fall through to rediscovery instead of hammering
        // the same dead port until something happens to re-resolve it.
        serverList.markStaleByHostname(endpoint.hostname)
        return listOf(ConnectionDirective.RestartDiscovery) + scheduleNextAttempt(reason)
    }

    private fun onConnectionLost(reason: String): List<ConnectionDirective> {
        if (stateFlow.value !is ConnectionState.Connected) {
            return emptyList()
        }
        // Every cached control port just became suspect: the server that owned them is gone, and
        // a restarted one comes back on a different ephemeral port. Nothing may be dialed again
        // until a resolve refreshes it.
        serverList.markAllStale()
        return listOf(
            ConnectionDirective.TearDownConnection(reason),
            ConnectionDirective.RestartDiscovery
        ) + scheduleNextAttempt(reason)
    }

    private fun onUserSelectedServer(serviceName: String): List<ConnectionDirective> {
        val server: DiscoveredServer =
            serverList.findByServiceName(serviceName) ?: return emptyList()
        attemptNumber = 0
        pinnedManualEndpoint = null
        preferredHostname = server.hostname
        val teardown: List<ConnectionDirective> = teardownIfConnected()
        if (!serverList.isFresh(serviceName)) {
            // The row is still on screen but its port died with the last connection. Wait for the
            // restarted discovery to resolve it rather than dialing a number we know is wrong.
            return teardown + scheduleNextAttempt(AWAITING_FRESH_RESOLVE_REASON)
        }
        return teardown + startConnect(server.toEndpoint())
    }

    private fun onUserEnteredManualEndpoint(rawText: String): List<ConnectionDirective> =
        when (val result: ManualEndpointParseResult = ManualEndpointParser.parse(rawText)) {
            is ManualEndpointParseResult.Invalid -> {
                // Invalid text must never disturb a live session: the connection stays attached
                // and the supervisor's state keeps agreeing with it. Failing it out from under a
                // Connected session would leave Retry free to open a second connection without
                // ever tearing the first one down, so this is a no-op while Connected - the state
                // only moves to Failed when there was nothing live to protect.
                if (stateFlow.value !is ConnectionState.Connected) {
                    stateFlow.value = ConnectionState.Failed(result.reason)
                }
                emptyList()
            }
            is ManualEndpointParseResult.Parsed -> {
                attemptNumber = 0
                teardownIfConnected() + startConnect(result.endpoint)
            }
        }

    private fun onUserRetried(): List<ConnectionDirective> {
        if (stateFlow.value is ConnectionState.Connected) {
            return emptyList()
        }
        attemptNumber = 0
        val endpoint: ConnectionEndpoint? = chooseReconnectEndpoint()
        if (endpoint != null) {
            return listOf(ConnectionDirective.RestartDiscovery) + startConnect(endpoint)
        }
        // Nothing dialable is known. Restarting the browse is the only thing that can change
        // that, so retry means retry discovery.
        stateFlow.value = ConnectionState.Discovering
        return listOf(ConnectionDirective.RestartDiscovery)
    }

    private fun onRetryTimerElapsed(): List<ConnectionDirective> {
        if (stateFlow.value !is ConnectionState.Reconnecting) {
            return emptyList()
        }
        val endpoint: ConnectionEndpoint? = chooseReconnectEndpoint()
        if (endpoint != null) {
            return startConnect(endpoint)
        }
        return scheduleNextAttempt(WAITING_FOR_SERVER_REASON)
    }

    /**
     * Whether a freshly discovered server should be connected to without the user asking.
     * A pinned manual endpoint suppresses this entirely.
     */
    private fun shouldAutoConnectTo(server: DiscoveredServer): Boolean {
        if (pinnedManualEndpoint != null) {
            return false
        }
        val preferred: String = preferredHostname ?: return true
        if (server.hostname == preferred) {
            return true
        }
        return currentTimeMilliseconds() >= preferenceExpiresAtMilliseconds
    }

    /**
     * The endpoint a retry should target, or null when nothing dialable is known and the retry
     * should just back off again.
     *
     * Only FRESH entries qualify. After a connection loss that means nothing qualifies until
     * discovery resolves something, so a fresh [ConnectionEvent.ServerDiscovered] is what
     * actually triggers the next dial; the backoff timer only keeps the state machine ticking.
     * A pinned manual endpoint is exempt: the user typed it, so it is retried verbatim.
     */
    private fun chooseReconnectEndpoint(): ConnectionEndpoint? {
        pinnedManualEndpoint?.let { return it }
        val preferred: String? = preferredHostname
        if (preferred != null) {
            val match: DiscoveredServer? = serverList.findFreshByHostname(preferred)
            if (match != null) {
                return match.toEndpoint()
            }
            if (currentTimeMilliseconds() < preferenceExpiresAtMilliseconds) {
                return null
            }
        }
        return serverList.firstFresh()?.toEndpoint()
    }

    private fun startConnect(endpoint: ConnectionEndpoint): List<ConnectionDirective> {
        when (endpoint) {
            is ConnectionEndpoint.Discovered -> {
                preferredHostname = endpoint.hostname
                pinnedManualEndpoint = null
            }
            is ConnectionEndpoint.Manual -> {
                preferredHostname = null
                pinnedManualEndpoint = endpoint
            }
        }
        nextConnectAttemptId += 1
        currentConnectAttemptId = nextConnectAttemptId
        stateFlow.value = ConnectionState.Connecting(endpoint)
        return listOf(ConnectionDirective.Connect(endpoint, currentConnectAttemptId))
    }

    private fun scheduleNextAttempt(reason: String): List<ConnectionDirective> {
        attemptNumber += 1
        if (attemptNumber == 1) {
            preferenceExpiresAtMilliseconds =
                currentTimeMilliseconds() + preferredServerGracePeriodMilliseconds
        }
        val delayMilliseconds: Long = backoffPolicy.delayForAttempt(attemptNumber)
        stateFlow.value = ConnectionState.Reconnecting(
            attemptNumber = attemptNumber,
            delayMilliseconds = delayMilliseconds,
            reason = reason
        )
        return listOf(
            ConnectionDirective.ScheduleRetry(
                attemptNumber = attemptNumber,
                delayMilliseconds = delayMilliseconds
            )
        )
    }

    private fun teardownIfConnected(): List<ConnectionDirective> =
        if (stateFlow.value is ConnectionState.Connected) {
            listOf(ConnectionDirective.TearDownConnection(SWITCHING_SERVERS_REASON))
        } else {
            emptyList()
        }

    companion object {
        const val DEFAULT_PREFERRED_SERVER_GRACE_PERIOD_MILLISECONDS: Long = 15_000
        const val DEFAULT_SERVER_REMOVAL_DEBOUNCE_MILLISECONDS: Long = 2_000

        const val SWITCHING_SERVERS_REASON: String = "switching servers"
        const val WAITING_FOR_SERVER_REASON: String = "waiting for the server to reappear"
        const val AWAITING_FRESH_RESOLVE_REASON: String = "waiting for the server to re-announce"
    }
}
