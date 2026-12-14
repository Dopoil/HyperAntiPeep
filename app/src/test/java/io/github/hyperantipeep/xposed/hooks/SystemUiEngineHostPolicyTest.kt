package io.github.hyperantipeep.xposed.hooks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemUiEngineHostPolicyTest {

    @Test
    fun hotPathFloodOnlyDispatchesSingleFlightRegistration() {
        val gate = BridgeRegistrationGate()

        // Simulate 500 rapid calls from SystemUI 120Hz notification/freeform drag frames
        var acquired = 0
        for (i in 0 until 500) {
            if (gate.tryAcquire(nowMs = 1_000L + i)) {
                acquired++
            }
        }
        assertEquals("Only one in-flight registration may run concurrently", 1, acquired)
        assertFalse(gate.isRegistered)

        // Dispatch abort cleanly releases the single-flight lock
        gate.onDispatchAborted()
        assertTrue(gate.tryAcquire(nowMs = 2_000L))
    }

    @Test
    fun exponentialBackoffAndCircuitBreakerPreventBinderStormAndLogSpam() {
        val gate = BridgeRegistrationGate(
            maxFastRetries = 6,
            baseRetryDelayMs = 1_000L,
            circuitBreakerCooldownMs = 60_000L,
        )
        val expectedDelays = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L)
        var now = 10_000L

        for ((index, expectedDelay) in expectedDelays.withIndex()) {
            assertTrue("Attempt ${index + 1} should acquire at t=$now", gate.tryAcquire(now))
            val action = gate.onFailed(now)
            assertFalse(action.circuitOpened)
            assertEquals(expectedDelay, action.retryDelayMs)
            assertEquals(index + 1, action.attemptNumber)
            // Warning logged ONLY on the very first failure
            assertEquals(index == 0, action.shouldLogWarning)

            // Any hot-path call before backoff expires must be skipped immediately
            assertFalse(gate.tryAcquire(now))
            assertFalse(gate.tryAcquire(now + expectedDelay - 1L))
            now += expectedDelay
        }

        // 7th consecutive failure trips the 60s circuit breaker
        assertTrue(gate.tryAcquire(now))
        val tripped = gate.onFailed(now)
        assertTrue(tripped.circuitOpened)
        assertNull(tripped.retryDelayMs)
        assertTrue("Circuit breaker open should log once", tripped.shouldLogWarning)

        // During the 60s circuit-breaker cooldown, hundreds of hot-path frames are ignored
        for (offset in 0L until 60_000L step 100L) {
            assertFalse(gate.tryAcquire(now + offset))
        }

        // After 60s cooldown, one low-frequency probe is allowed; subsequent circuit failures stay quiet
        now += 60_000L
        assertTrue(gate.tryAcquire(now))
        val secondTripped = gate.onFailed(now)
        assertTrue(secondTripped.circuitOpened)
        assertFalse("Subsequent circuit-open failures must not spam warnings", secondTripped.shouldLogWarning)

        // Once system_server becomes ready and registration succeeds, gate permanently short-circuits
        now += 60_000L
        assertTrue(gate.tryAcquire(now))
        gate.onSucceeded()
        assertTrue(gate.isRegistered)
        assertFalse(gate.tryAcquire(now + 1_000_000L))
    }
}
