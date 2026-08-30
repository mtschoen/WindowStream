package com.mtschoen.windowstream.viewer.connection

/** Everything that can move the connection state machine. */
sealed class ConnectionEvent {

    /** mDNS resolved a server. Re-resolution of a known service replaces its cached port. */
    data class ServerDiscovered(val server: DiscoveredServer) : ConnectionEvent()

    /**
     * NsdManager reported the service gone. This is debounced rather than acted on directly:
     * NsdManager is known to flap lost/found, so removal waits for [ServerRemovalConfirmed].
     */
    data class ServerLost(val serviceName: String) : ConnectionEvent()

    /** The debounce window for a lost service elapsed without it being rediscovered. */
    data class ServerRemovalConfirmed(val serviceName: String) : ConnectionEvent()

    /**
     * The control handshake against [endpoint] completed, for the attempt identified by
     * [attemptId] (echoed back from [ConnectionDirective.Connect]). A result whose [attemptId]
     * is not the one currently in flight is dropped rather than allowed to control a newer
     * attempt against the same or a different endpoint.
     */
    data class ConnectSucceeded(val endpoint: ConnectionEndpoint, val attemptId: Long) : ConnectionEvent()

    /**
     * The connect attempt identified by [attemptId] against [endpoint] threw before the
     * connection went live. See [ConnectSucceeded] for why [attemptId] matters.
     */
    data class ConnectFailed(
        val endpoint: ConnectionEndpoint,
        val attemptId: Long,
        val reason: String
    ) : ConnectionEvent()

    /**
     * A live connection dropped. Raised for the transport-failure and heartbeat-timeout error
     * codes the control connection emits on its incoming flow.
     */
    data class ConnectionLost(val reason: String) : ConnectionEvent()

    /** The user tapped a server row in the drawer. */
    data class UserSelectedServer(val serviceName: String) : ConnectionEvent()

    /** The user submitted the manual host:port field. [rawText] is parsed by the supervisor. */
    data class UserEnteredManualEndpoint(val rawText: String) : ConnectionEvent()

    /** The user tapped the retry control. */
    object UserRetried : ConnectionEvent()

    /** The backoff delay from a [ConnectionDirective.ScheduleRetry] elapsed. */
    object RetryTimerElapsed : ConnectionEvent()
}
