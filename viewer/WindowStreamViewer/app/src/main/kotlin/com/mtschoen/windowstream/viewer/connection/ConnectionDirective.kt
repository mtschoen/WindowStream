package com.mtschoen.windowstream.viewer.connection

/**
 * Work the host (an Activity) must perform on the supervisor's behalf.
 *
 * The supervisor never sleeps, opens sockets, or touches Android APIs; it returns directives and
 * expects the corresponding event to be fed back in. That keeps every transition synchronous and
 * unit-testable with no wall-clock dependency.
 */
sealed class ConnectionDirective {

    /**
     * Open a control connection to [endpoint], then feed back
     * [ConnectionEvent.ConnectSucceeded] or [ConnectionEvent.ConnectFailed] carrying [attemptId]
     * verbatim.
     *
     * [attemptId] identifies this attempt and no other, including a prior or later attempt
     * against the identical [endpoint]: the supervisor uses it to drop a result that arrives
     * from a superseded attempt instead of letting it control the outcome of the current one.
     * Any connect attempt still in flight for a different attempt id should be abandoned.
     */
    data class Connect(val endpoint: ConnectionEndpoint, val attemptId: Long) : ConnectionDirective()

    /**
     * Wait [delayMilliseconds], then feed back [ConnectionEvent.RetryTimerElapsed].
     * A later [Connect] directive supersedes a pending retry.
     */
    data class ScheduleRetry(val attemptNumber: Int, val delayMilliseconds: Long) : ConnectionDirective()

    /**
     * Wait [delayMilliseconds], then feed back [ConnectionEvent.ServerRemovalConfirmed] for
     * [serviceName]. Rediscovery in the meantime cancels the removal inside the supervisor, so
     * the host may deliver the confirmation unconditionally.
     */
    data class ScheduleServerRemoval(
        val serviceName: String,
        val delayMilliseconds: Long
    ) : ConnectionDirective()

    /**
     * Close the current control connection and every stream, decoder, and panel hanging off it.
     * Emitted before a reconnect and before switching to a different server.
     */
    data class TearDownConnection(val reason: String) : ConnectionDirective()

    /**
     * Stop mDNS discovery and start it again.
     *
     * A force-killed server sends no mDNS goodbye, so NsdManager keeps believing the service is
     * present and may never fire `onServiceFound` again when it re-announces under the same
     * name. Without a restarted browse the viewer would wait forever for a resolve that is
     * never coming, so this is what makes a fresh port observable at all.
     */
    object RestartDiscovery : ConnectionDirective()
}
