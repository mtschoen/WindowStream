package com.mtschoen.windowstream.viewer.control

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Records the death of a control connection exactly once, as LATCHING state.
 *
 * A dead socket fails on both sides at once: the reader loop throws, the heartbeat write throws,
 * and every user-initiated send after it throws too. Viewers reconnect off this, so a burst of
 * failures must not turn into a burst of reports; the first caller wins and the rest are no-ops.
 *
 * [failure] is the authoritative signal, and it is a [StateFlow] rather than an event for a
 * reason. The connection's `incoming` flow has `replay = 0`, so an emission with no subscriber is
 * dropped; a server that hangs up immediately after SERVER_HELLO reports before the activity has
 * finished wiring up its observer, and with a fire-and-forget event that report would be lost
 * permanently, leaving the viewer Connected to a dead socket forever. A latched state is still
 * there for whoever subscribes next. The `incoming` emission is kept as a courtesy to live
 * subscribers; nothing should depend on it alone.
 *
 * Closing the socket here is what unblocks the reader, so the whole connection unwinds from
 * whichever side noticed first.
 */
internal class TransportFailureReporter(
    private val incoming: MutableSharedFlow<ControlMessage>,
    private val closeConnection: () -> Unit
) {
    private val failureState = MutableStateFlow<ControlMessage.ErrorMessage?>(null)

    /** The failure that ended this connection, or null while it is healthy. Latches. */
    val failure: StateFlow<ControlMessage.ErrorMessage?> = failureState.asStateFlow()

    /**
     * Latches [code]/[message] as the cause of death and closes the connection, unless a failure
     * was already recorded. Returns true when this call was the one that recorded it.
     */
    suspend fun report(code: String, message: String): Boolean {
        val error = ControlMessage.ErrorMessage(code, message)
        // Latch before emitting: the state is what late observers read, the emission is best effort.
        if (!failureState.compareAndSet(null, error)) {
            return false
        }
        incoming.emit(error)
        // A close that itself fails tells us nothing new: the connection is already gone.
        runCatching { closeConnection() }
        return true
    }

    /** Reports [cause] as a transport failure. */
    suspend fun report(cause: Throwable): Boolean =
        report(TRANSPORT_FAILURE_CODE, cause.message ?: DEFAULT_FAILURE_MESSAGE)

    companion object {
        const val TRANSPORT_FAILURE_CODE: String = "TRANSPORT_FAILURE"
        const val HEARTBEAT_TIMEOUT_CODE: String = "HEARTBEAT_TIMEOUT"
        private const val DEFAULT_FAILURE_MESSAGE: String = "io error"
    }
}
