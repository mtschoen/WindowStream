package com.mtschoen.windowstream.viewer.connection

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class BackoffPolicyTest {

    private val policy = BackoffPolicy()

    @Test
    fun `doubles the delay for each successive attempt`() {
        assertEquals(1_000L, policy.delayForAttempt(1))
        assertEquals(2_000L, policy.delayForAttempt(2))
        assertEquals(4_000L, policy.delayForAttempt(3))
        assertEquals(8_000L, policy.delayForAttempt(4))
    }

    @Test
    fun `caps the delay at the maximum`() {
        assertEquals(10_000L, policy.delayForAttempt(5))
        assertEquals(10_000L, policy.delayForAttempt(12))
    }

    @Test
    fun `clamps the exponent so a very high attempt count does not overflow`() {
        assertEquals(10_000L, policy.delayForAttempt(1_000))
    }

    @Test
    fun `honours custom initial and maximum delays`() {
        val custom = BackoffPolicy(
            initialDelayMilliseconds = 250,
            maximumDelayMilliseconds = 900
        )
        assertEquals(250L, custom.delayForAttempt(1))
        assertEquals(500L, custom.delayForAttempt(2))
        assertEquals(900L, custom.delayForAttempt(3))
    }

    @Test
    fun `rejects an attempt number below one`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            policy.delayForAttempt(0)
        }
        assertEquals("attemptNumber must be at least 1 but was 0", failure.message)
    }
}
