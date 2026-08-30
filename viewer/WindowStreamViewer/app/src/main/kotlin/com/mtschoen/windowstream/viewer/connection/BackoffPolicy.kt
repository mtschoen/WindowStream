package com.mtschoen.windowstream.viewer.connection

/**
 * Exponential reconnect backoff: 1 s, 2 s, 4 s, 8 s, then capped at [maximumDelayMilliseconds].
 *
 * The attempt counter is unbounded, so the exponent is clamped before shifting to keep the
 * intermediate value from overflowing on a long-running session that never recovers.
 */
class BackoffPolicy(
    private val initialDelayMilliseconds: Long = DEFAULT_INITIAL_DELAY_MILLISECONDS,
    private val maximumDelayMilliseconds: Long = DEFAULT_MAXIMUM_DELAY_MILLISECONDS
) {
    /** Delay before attempt [attemptNumber], counting the first retry as attempt 1. */
    fun delayForAttempt(attemptNumber: Int): Long {
        require(attemptNumber >= 1) { "attemptNumber must be at least 1 but was $attemptNumber" }
        val exponent: Int = (attemptNumber - 1).coerceAtMost(MAXIMUM_EXPONENT)
        return (initialDelayMilliseconds shl exponent).coerceAtMost(maximumDelayMilliseconds)
    }

    companion object {
        const val DEFAULT_INITIAL_DELAY_MILLISECONDS: Long = 1_000
        const val DEFAULT_MAXIMUM_DELAY_MILLISECONDS: Long = 10_000

        /** Well past the point where the cap applies; exists only to bound the shift. */
        private const val MAXIMUM_EXPONENT: Int = 20
    }
}
