package com.mtschoen.windowstream.viewer.connection

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class ConnectionSupervisorTest {

    private var nowMilliseconds: Long = 0

    private val supervisor = ConnectionSupervisor(
        currentTimeMilliseconds = { nowMilliseconds }
    )

    private fun server(
        serviceName: String = "chonkers",
        hostname: String = "chonkers",
        address: String = "192.168.1.10",
        controlPort: Int = 53234
    ) = DiscoveredServer(serviceName, hostname, address, controlPort)

    private val chonkers = server()
    private val llamabox = server(
        serviceName = "llamabox",
        hostname = "llamabox",
        address = "192.168.1.20",
        controlPort = 40001
    )

    /** Pulls the attempt id out of the single [ConnectionDirective.Connect] in [directives]. */
    private fun connectAttemptId(directives: List<ConnectionDirective>): Long =
        directives.filterIsInstance<ConnectionDirective.Connect>().single().attemptId

    /** Discovers [discoveredServer] and completes the handshake, leaving the state Connected. */
    private fun establishConnection(discoveredServer: DiscoveredServer): ConnectionEndpoint {
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(discoveredServer))
        val endpoint: ConnectionEndpoint = discoveredServer.toEndpoint()
        supervisor.handle(ConnectionEvent.ConnectSucceeded(endpoint, connectAttemptId(directives)))
        return endpoint
    }

    // ─── Discovery and first connect ─────────────────────────────────────────

    @Test
    fun `starts searching with no known servers`() {
        assertEquals(ConnectionState.Discovering, supervisor.state.value)
        assertEquals(emptyList<DiscoveredServer>(), supervisor.servers.value)
    }

    @Test
    fun `auto-connects to the first server discovered`() {
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers))
        val attemptId = connectAttemptId(directives)
        assertEquals(listOf(ConnectionDirective.Connect(chonkers.toEndpoint(), attemptId)), directives)
        assertEquals(ConnectionState.Connecting(chonkers.toEndpoint()), supervisor.state.value)
        assertEquals(listOf(chonkers), supervisor.servers.value)
    }

    @Test
    fun `does not launch a second connect while one is already in flight`() {
        supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers))
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(llamabox))
        assertEquals(emptyList<ConnectionDirective>(), directives)
        assertEquals(listOf(chonkers, llamabox), supervisor.servers.value)
    }

    @Test
    fun `keeps listing servers discovered while connected`() {
        establishConnection(chonkers)
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(llamabox))
        assertEquals(emptyList<ConnectionDirective>(), directives)
        assertEquals(listOf(chonkers, llamabox), supervisor.servers.value)
    }

    @Test
    fun `re-resolution replaces the cached ephemeral control port`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ServerDiscovered(server(controlPort = 61001)))
        assertEquals(61001, supervisor.servers.value.single().controlPort)
    }

    @Test
    fun `connect success moves to connected`() {
        val endpoint = establishConnection(chonkers)
        assertEquals(ConnectionState.Connected(endpoint), supervisor.state.value)
    }

    @Test
    fun `ignores a connect result for a superseded endpoint`() {
        val attemptId = connectAttemptId(supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers)))
        val stale = llamabox.toEndpoint()
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ConnectSucceeded(stale, attemptId))
        )
        assertEquals(ConnectionState.Connecting(chonkers.toEndpoint()), supervisor.state.value)
    }

    @Test
    fun `ignores connect success while no attempt is in flight`() {
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ConnectSucceeded(chonkers.toEndpoint(), 1L))
        )
        assertEquals(ConnectionState.Discovering, supervisor.state.value)
    }

    /**
     * Regression test: the supervisor used to identify a connect result by endpoint alone, so
     * repeated submission of the identical endpoint let an older attempt's success declare
     * victory for whichever attempt happened to be current, even after a newer attempt had
     * already superseded it. The attempt id is what tells the two apart.
     */
    @Test
    fun `a stale success for a superseded attempt against the identical endpoint is dropped`() {
        val manual = ConnectionEndpoint.Manual("192.168.1.50", 5000)
        val firstAttemptId = connectAttemptId(
            supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("192.168.1.50:5000"))
        )
        // The identical endpoint is submitted again before the first attempt resolves - attempt
        // 2 against the same endpoint value. Endpoint equality alone cannot tell these apart.
        val secondAttemptId = connectAttemptId(
            supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("192.168.1.50:5000"))
        )
        assertNotEquals(firstAttemptId, secondAttemptId)

        // The older attempt's success must not be allowed to control the state machine.
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ConnectSucceeded(manual, firstAttemptId))
        )
        assertEquals(ConnectionState.Connecting(manual), supervisor.state.value)

        // The newer attempt's own result is the one that actually completes the connection.
        supervisor.handle(ConnectionEvent.ConnectSucceeded(manual, secondAttemptId))
        assertEquals(ConnectionState.Connected(manual), supervisor.state.value)
    }

    /**
     * Companion to the test above for the failure path: a stale failure arriving after it was
     * superseded must not knock the newer, still-pending attempt out of Connecting - doing so
     * would make the newer attempt's later success get dropped too, as "no attempt in flight".
     */
    @Test
    fun `a stale failure for a superseded attempt does not derail the newer attempt`() {
        val manual = ConnectionEndpoint.Manual("192.168.1.50", 5000)
        val firstAttemptId = connectAttemptId(
            supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("192.168.1.50:5000"))
        )
        val secondAttemptId = connectAttemptId(
            supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("192.168.1.50:5000"))
        )

        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ConnectFailed(manual, firstAttemptId, "connection refused"))
        )
        assertEquals(ConnectionState.Connecting(manual), supervisor.state.value)

        supervisor.handle(ConnectionEvent.ConnectSucceeded(manual, secondAttemptId))
        assertEquals(ConnectionState.Connected(manual), supervisor.state.value)
    }

    // ─── Failure and backoff ─────────────────────────────────────────────────

    @Test
    fun `connect failure re-browses and schedules a retry at the first backoff step`() {
        val attemptId = connectAttemptId(supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers)))
        val directives = supervisor.handle(
            ConnectionEvent.ConnectFailed(chonkers.toEndpoint(), attemptId, "connection refused")
        )
        assertEquals(
            listOf(
                ConnectionDirective.RestartDiscovery,
                ConnectionDirective.ScheduleRetry(1, 1_000)
            ),
            directives
        )
        assertEquals(
            ConnectionState.Reconnecting(1, 1_000, "connection refused"),
            supervisor.state.value
        )
    }

    /**
     * A resolve served from the OS mDNS cache can hand back the port a restarted server no longer
     * listens on. Retrying that address forever is the failure this guards: the dial proved it
     * wrong, so it stops being dialable until something re-resolves it.
     */
    @Test
    fun `a failed dial makes that address undialable until it is resolved again`() {
        val firstAttemptId = connectAttemptId(supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers)))
        supervisor.handle(
            ConnectionEvent.ConnectFailed(chonkers.toEndpoint(), firstAttemptId, "connection refused")
        )

        assertEquals(
            listOf(ConnectionDirective.ScheduleRetry(2, 2_000)),
            supervisor.handle(ConnectionEvent.RetryTimerElapsed)
        )

        val reResolved = server(controlPort = 64877)
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(reResolved))
        val secondAttemptId = connectAttemptId(directives)
        assertEquals(
            listOf(ConnectionDirective.Connect(reResolved.toEndpoint(), secondAttemptId)),
            directives
        )
    }

    @Test
    fun `a manual endpoint keeps being retried verbatim after a connect failure`() {
        val manual = ConnectionEndpoint.Manual("192.168.1.50", 5000)
        val firstAttemptId = connectAttemptId(
            supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("192.168.1.50:5000"))
        )
        // No RestartDiscovery: the user typed this address, it is not a discovery guess.
        assertEquals(
            listOf(ConnectionDirective.ScheduleRetry(1, 1_000)),
            supervisor.handle(ConnectionEvent.ConnectFailed(manual, firstAttemptId, "connection refused"))
        )
        val retryDirectives = supervisor.handle(ConnectionEvent.RetryTimerElapsed)
        assertEquals(
            listOf(ConnectionDirective.Connect(manual, connectAttemptId(retryDirectives))),
            retryDirectives
        )
    }

    @Test
    fun `ignores a connect failure for a superseded endpoint`() {
        val attemptId = connectAttemptId(supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers)))
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ConnectFailed(llamabox.toEndpoint(), attemptId, "refused"))
        )
        assertEquals(ConnectionState.Connecting(chonkers.toEndpoint()), supervisor.state.value)
    }

    @Test
    fun `ignores a connect failure while no attempt is in flight`() {
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ConnectFailed(chonkers.toEndpoint(), 1L, "refused"))
        )
    }

    @Test
    fun `connection loss tears the session down, restarts discovery, and schedules a retry`() {
        establishConnection(chonkers)
        val directives = supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))
        assertEquals(
            listOf(
                ConnectionDirective.TearDownConnection("TRANSPORT_FAILURE"),
                ConnectionDirective.RestartDiscovery,
                ConnectionDirective.ScheduleRetry(1, 1_000)
            ),
            directives
        )
    }

    @Test
    fun `ignores connection loss while not connected`() {
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ConnectionLost("HEARTBEAT_TIMEOUT"))
        )
        assertEquals(ConnectionState.Discovering, supervisor.state.value)
    }

    @Test
    fun `backoff grows across successive retries while the server stays absent`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ServerLost("chonkers"))
        supervisor.handle(ConnectionEvent.ServerRemovalConfirmed("chonkers"))
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))

        val delays: List<Long> = (1..4).map {
            val directives = supervisor.handle(ConnectionEvent.RetryTimerElapsed)
            (directives.single() as ConnectionDirective.ScheduleRetry).delayMilliseconds
        }
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 10_000L), delays)
    }

    @Test
    fun `ignores a retry timer while not reconnecting`() {
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.RetryTimerElapsed)
        )
    }

    @Test
    fun `resets the attempt counter after a successful reconnect`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))
        supervisor.handle(ConnectionEvent.RetryTimerElapsed)

        val restarted = server(controlPort = 64877)
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(restarted))
        supervisor.handle(ConnectionEvent.ConnectSucceeded(restarted.toEndpoint(), connectAttemptId(directives)))

        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))
        assertEquals(
            ConnectionState.Reconnecting(1, 1_000, "TRANSPORT_FAILURE"),
            supervisor.state.value
        )
    }

    // ─── Server restart: same host, new ephemeral port ───────────────────────

    /**
     * The on-device failure this guards: the server was force-killed, so it sent no mDNS
     * goodbye and NsdManager never reported the service lost. The entry sat in the list
     * advertising the port that died with it, and every retry dialed that dead port.
     */
    @Test
    fun `a retry never dials the cached endpoint the connection was lost on`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))

        // chonkers is still listed - nothing told us otherwise - but its port is not trustworthy.
        assertEquals(listOf(chonkers), supervisor.servers.value)
        assertEquals(
            listOf(ConnectionDirective.ScheduleRetry(2, 2_000)),
            supervisor.handle(ConnectionEvent.RetryTimerElapsed)
        )
    }

    @Test
    fun `only a resolve after the loss makes a server dialable again`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))
        supervisor.handle(ConnectionEvent.RetryTimerElapsed)

        // The restarted server re-announces on a new ephemeral port. No ServerLost is involved:
        // NsdManager never reported one.
        val restarted = server(controlPort = 64877)
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(restarted))
        assertEquals(
            listOf(ConnectionDirective.Connect(restarted.toEndpoint(), connectAttemptId(directives))),
            directives
        )
        assertEquals(64877, (supervisor.state.value as ConnectionState.Connecting).endpoint.port)
    }

    /**
     * Retry after a typo: the preferred server was rediscovered while the state machine sat in
     * Failed, so it is current and Retry should go straight to it on its new port.
     */
    @Test
    fun `retry dials the rediscovered preferred server`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))
        supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("not-an-address"))

        val restarted = server(controlPort = 64877)
        supervisor.handle(ConnectionEvent.ServerDiscovered(restarted))

        val directives = supervisor.handle(ConnectionEvent.UserRetried)
        assertEquals(
            listOf(
                ConnectionDirective.RestartDiscovery,
                ConnectionDirective.Connect(restarted.toEndpoint(), connectAttemptId(directives))
            ),
            directives
        )
    }

    @Test
    fun `a stale entry is not used as the post-grace fallback either`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ServerDiscovered(llamabox))
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))

        nowMilliseconds += ConnectionSupervisor.DEFAULT_PREFERRED_SERVER_GRACE_PERIOD_MILLISECONDS
        assertEquals(
            listOf(ConnectionDirective.ScheduleRetry(2, 2_000)),
            supervisor.handle(ConnectionEvent.RetryTimerElapsed)
        )
    }

    @Test
    fun `rediscovering the restarted server reconnects on its new port`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ServerLost("chonkers"))
        supervisor.handle(ConnectionEvent.ServerRemovalConfirmed("chonkers"))
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))

        val restarted = server(controlPort = 61001)
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(restarted))
        assertEquals(
            listOf(ConnectionDirective.Connect(restarted.toEndpoint(), connectAttemptId(directives))),
            directives
        )
        assertEquals(61001, (supervisor.state.value as ConnectionState.Connecting).endpoint.port)
    }

    @Test
    fun `a retry waits while the preferred server is absent and its grace period runs`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ServerLost("chonkers"))
        supervisor.handle(ConnectionEvent.ServerRemovalConfirmed("chonkers"))
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))
        supervisor.handle(ConnectionEvent.ServerDiscovered(llamabox))

        nowMilliseconds += 5_000
        val directives = supervisor.handle(ConnectionEvent.RetryTimerElapsed)
        assertEquals(listOf(ConnectionDirective.ScheduleRetry(2, 2_000)), directives)
        assertEquals(
            ConnectionState.Reconnecting(2, 2_000, ConnectionSupervisor.WAITING_FOR_SERVER_REASON),
            supervisor.state.value
        )
    }

    @Test
    fun `a retry falls back to another server once the grace period expires`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ServerLost("chonkers"))
        supervisor.handle(ConnectionEvent.ServerRemovalConfirmed("chonkers"))
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))
        supervisor.handle(ConnectionEvent.ServerDiscovered(llamabox))

        nowMilliseconds += ConnectionSupervisor.DEFAULT_PREFERRED_SERVER_GRACE_PERIOD_MILLISECONDS
        val directives = supervisor.handle(ConnectionEvent.RetryTimerElapsed)
        assertEquals(
            listOf(ConnectionDirective.Connect(llamabox.toEndpoint(), connectAttemptId(directives))),
            directives
        )
    }

    @Test
    fun `a retry keeps waiting when the grace period expired but nothing is listed`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ServerLost("chonkers"))
        supervisor.handle(ConnectionEvent.ServerRemovalConfirmed("chonkers"))
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))

        nowMilliseconds += ConnectionSupervisor.DEFAULT_PREFERRED_SERVER_GRACE_PERIOD_MILLISECONDS
        assertEquals(
            listOf(ConnectionDirective.ScheduleRetry(2, 2_000)),
            supervisor.handle(ConnectionEvent.RetryTimerElapsed)
        )
    }

    @Test
    fun `a different server discovered during the grace period does not steal the reconnect`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))

        nowMilliseconds += 5_000
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ServerDiscovered(llamabox))
        )
    }

    @Test
    fun `a different server discovered after the grace period is connected to`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))

        nowMilliseconds += ConnectionSupervisor.DEFAULT_PREFERRED_SERVER_GRACE_PERIOD_MILLISECONDS
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(llamabox))
        assertEquals(
            listOf(ConnectionDirective.Connect(llamabox.toEndpoint(), connectAttemptId(directives))),
            directives
        )
    }

    // ─── Debounced service loss ──────────────────────────────────────────────

    @Test
    fun `a lost service schedules a debounced removal`() {
        establishConnection(chonkers)
        assertEquals(
            listOf(
                ConnectionDirective.ScheduleServerRemoval(
                    "chonkers",
                    ConnectionSupervisor.DEFAULT_SERVER_REMOVAL_DEBOUNCE_MILLISECONDS
                )
            ),
            supervisor.handle(ConnectionEvent.ServerLost("chonkers"))
        )
        assertEquals(listOf(chonkers), supervisor.servers.value)
    }

    @Test
    fun `losing an unknown service schedules nothing`() {
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ServerLost("nobody"))
        )
    }

    @Test
    fun `a confirmed removal drops the server from the list`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ServerLost("chonkers"))
        supervisor.handle(ConnectionEvent.ServerRemovalConfirmed("chonkers"))
        assertEquals(emptyList<DiscoveredServer>(), supervisor.servers.value)
    }

    @Test
    fun `rediscovery inside the debounce window keeps the server listed`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ServerLost("chonkers"))
        supervisor.handle(ConnectionEvent.ServerDiscovered(server(controlPort = 61001)))
        supervisor.handle(ConnectionEvent.ServerRemovalConfirmed("chonkers"))
        assertEquals(61001, supervisor.servers.value.single().controlPort)
    }

    // ─── User-driven selection ───────────────────────────────────────────────

    @Test
    fun `selecting a server connects to it`() {
        val firstAttemptId = connectAttemptId(supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers)))
        supervisor.handle(ConnectionEvent.ConnectFailed(chonkers.toEndpoint(), firstAttemptId, "refused"))
        supervisor.handle(ConnectionEvent.ServerDiscovered(llamabox))

        val directives = supervisor.handle(ConnectionEvent.UserSelectedServer("llamabox"))
        assertEquals(
            listOf(ConnectionDirective.Connect(llamabox.toEndpoint(), connectAttemptId(directives))),
            directives
        )
    }

    @Test
    fun `switching servers while connected tears the old session down first`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ServerDiscovered(llamabox))
        val directives = supervisor.handle(ConnectionEvent.UserSelectedServer("llamabox"))
        assertEquals(
            listOf(
                ConnectionDirective.TearDownConnection(ConnectionSupervisor.SWITCHING_SERVERS_REASON),
                ConnectionDirective.Connect(llamabox.toEndpoint(), connectAttemptId(directives))
            ),
            directives
        )
    }

    @Test
    fun `selecting an unknown server does nothing`() {
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.UserSelectedServer("nobody"))
        )
        assertEquals(ConnectionState.Discovering, supervisor.state.value)
    }

    // ─── Manual endpoints ────────────────────────────────────────────────────

    @Test
    fun `a manual endpoint is connected to as typed`() {
        val expected = ConnectionEndpoint.Manual("192.168.1.50", 5000)
        val directives = supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint(" 192.168.1.50:5000 "))
        assertEquals(
            listOf(ConnectionDirective.Connect(expected, connectAttemptId(directives))),
            directives
        )
        assertEquals(ConnectionState.Connecting(expected), supervisor.state.value)
    }

    @Test
    fun `manual entry while connected tears the old session down first`() {
        establishConnection(chonkers)
        val expected = ConnectionEndpoint.Manual("192.168.1.50", 5000)
        val directives = supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("192.168.1.50:5000"))
        assertEquals(
            listOf(
                ConnectionDirective.TearDownConnection(ConnectionSupervisor.SWITCHING_SERVERS_REASON),
                ConnectionDirective.Connect(expected, connectAttemptId(directives))
            ),
            directives
        )
    }

    @Test
    fun `a pinned manual endpoint is retried verbatim rather than via discovery`() {
        val manual = ConnectionEndpoint.Manual("192.168.1.50", 5000)
        val attemptId = connectAttemptId(
            supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("192.168.1.50:5000"))
        )
        supervisor.handle(ConnectionEvent.ConnectSucceeded(manual, attemptId))
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))

        val directives = supervisor.handle(ConnectionEvent.RetryTimerElapsed)
        assertEquals(
            listOf(ConnectionDirective.Connect(manual, connectAttemptId(directives))),
            directives
        )
    }

    @Test
    fun `discovery never overrides a pinned manual endpoint`() {
        val attemptId = connectAttemptId(
            supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("192.168.1.50:5000"))
        )
        supervisor.handle(
            ConnectionEvent.ConnectFailed(
                ConnectionEndpoint.Manual("192.168.1.50", 5000),
                attemptId,
                "refused"
            )
        )
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers))
        )
        assertEquals(listOf(chonkers), supervisor.servers.value)
    }

    @Test
    fun `unreadable manual entry fails with the parser's reason`() {
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("not-an-address"))
        )
        assertEquals(ConnectionState.Failed("Address must be host:port"), supervisor.state.value)
    }

    /**
     * Regression test: invalid text used to fail the supervisor's state out from under a live
     * session, leaving the connection attached while the state disagreed with it.
     */
    @Test
    fun `invalid manual entry while connected leaves the live session untouched`() {
        val endpoint = establishConnection(chonkers)
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("not-an-address"))
        )
        assertEquals(ConnectionState.Connected(endpoint), supervisor.state.value)
    }

    /**
     * Companion to the test above: since the state never left Connected, Retry must treat it the
     * same as always being ignored while connected, rather than opening a second connection
     * without tearing the first one down.
     */
    @Test
    fun `retry after invalid manual entry while connected does not open a second connection`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("not-an-address"))
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.UserRetried)
        )
    }

    /**
     * Regression test: when invalid text is entered while a connect attempt is in flight, the
     * supervisor transitions to Failed; a subsequent ConnectSucceeded for that in-flight attempt
     * must be ignored rather than adopted into Connected.
     */
    @Test
    fun `connect success is ignored if supervisor moved to failed while connecting`() {
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers))
        val attemptId = connectAttemptId(directives)
        assertEquals(ConnectionState.Connecting(chonkers.toEndpoint()), supervisor.state.value)

        // Invalid manual entry arrives while connect is in flight.
        supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("not-an-address"))
        assertEquals(ConnectionState.Failed("Address must be host:port"), supervisor.state.value)

        // The in-flight connect handshake completes.
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.ConnectSucceeded(chonkers.toEndpoint(), attemptId))
        )
        assertEquals(ConnectionState.Failed("Address must be host:port"), supervisor.state.value)
    }

    /**
     * Companion regression test: a connect failure for an in-flight attempt that was superseded
     * by an invalid manual entry is also ignored once the supervisor is in Failed.
     */
    @Test
    fun `connect failure is ignored if supervisor moved to failed while connecting`() {
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers))
        val attemptId = connectAttemptId(directives)
        assertEquals(ConnectionState.Connecting(chonkers.toEndpoint()), supervisor.state.value)

        supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("not-an-address"))
        assertEquals(ConnectionState.Failed("Address must be host:port"), supervisor.state.value)

        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(
                ConnectionEvent.ConnectFailed(
                    chonkers.toEndpoint(),
                    attemptId,
                    "connection refused"
                )
            )
        )
        assertEquals(ConnectionState.Failed("Address must be host:port"), supervisor.state.value)
    }

    // ─── Retry control ───────────────────────────────────────────────────────

    @Test
    fun `retry restarts discovery and returns to searching when nothing is known`() {
        supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("not-an-address"))
        assertEquals(
            listOf(ConnectionDirective.RestartDiscovery),
            supervisor.handle(ConnectionEvent.UserRetried)
        )
        assertEquals(ConnectionState.Discovering, supervisor.state.value)
    }

    @Test
    fun `retry connects to a listed server when no preference has been established`() {
        supervisor.handle(ConnectionEvent.UserEnteredManualEndpoint("not-an-address"))
        supervisor.handle(ConnectionEvent.ServerDiscovered(chonkers))
        val directives = supervisor.handle(ConnectionEvent.UserRetried)
        assertEquals(
            listOf(
                ConnectionDirective.RestartDiscovery,
                ConnectionDirective.Connect(chonkers.toEndpoint(), connectAttemptId(directives))
            ),
            directives
        )
    }

    @Test
    fun `selecting a stale server waits for a fresh resolve rather than dialing a dead port`() {
        establishConnection(chonkers)
        supervisor.handle(ConnectionEvent.ConnectionLost("TRANSPORT_FAILURE"))

        // Picking a server is an explicit user action, so the backoff restarts at attempt 1.
        assertEquals(
            listOf(ConnectionDirective.ScheduleRetry(1, 1_000)),
            supervisor.handle(ConnectionEvent.UserSelectedServer("chonkers"))
        )
        assertEquals(
            ConnectionState.Reconnecting(
                1,
                1_000,
                ConnectionSupervisor.AWAITING_FRESH_RESOLVE_REASON
            ),
            supervisor.state.value
        )

        val restarted = server(controlPort = 64877)
        val directives = supervisor.handle(ConnectionEvent.ServerDiscovered(restarted))
        assertEquals(
            listOf(ConnectionDirective.Connect(restarted.toEndpoint(), connectAttemptId(directives))),
            directives
        )
    }

    @Test
    fun `retry is ignored while connected`() {
        establishConnection(chonkers)
        assertEquals(
            emptyList<ConnectionDirective>(),
            supervisor.handle(ConnectionEvent.UserRetried)
        )
        assertEquals(
            ConnectionState.Connected(chonkers.toEndpoint()),
            supervisor.state.value
        )
    }
}
