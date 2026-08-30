package com.mtschoen.windowstream.viewer.connection

/**
 * Renders a [ConnectionState] for the tab-bar status chip and the drawer.
 *
 * Kept out of the Activity so the wording is unit-testable and identical wherever it is shown.
 */
object ConnectionStatusText {

    private const val MILLISECONDS_PER_SECOND: Long = 1_000

    /** One-line description of [state], suitable for the status chip. */
    fun describe(state: ConnectionState): String = when (state) {
        is ConnectionState.Discovering -> "searching"
        is ConnectionState.Connecting -> "connecting to ${state.endpoint.displayName}"
        is ConnectionState.Connected -> "connected to ${state.endpoint.displayName}"
        is ConnectionState.Reconnecting ->
            "reconnecting in ${wholeSecondsOf(state.delayMilliseconds)}s"
        is ConnectionState.Failed -> "failed: ${state.reason}"
    }

    /** True while a retry control can usefully be tapped. */
    fun isRetryable(state: ConnectionState): Boolean = when (state) {
        is ConnectionState.Reconnecting, is ConnectionState.Failed, is ConnectionState.Discovering -> true
        is ConnectionState.Connecting, is ConnectionState.Connected -> false
    }

    /** Rounds up so a sub-second delay never renders as "in 0s". */
    private fun wholeSecondsOf(delayMilliseconds: Long): Long =
        ((delayMilliseconds + MILLISECONDS_PER_SECOND - 1) / MILLISECONDS_PER_SECOND)
            .coerceAtLeast(1)
}
