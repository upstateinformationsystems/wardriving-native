// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * t_aa416d9c — iOS BLE connect-reliability: prove the bounded exponential-backoff
 * reconnect policy paces retries after a transient drop without hammering a dead
 * node, and resets on success. Pure JVM (no radio): this is the reconnect-retry
 * unit test the task requires for the shared-Kotlin change.
 *
 * Parity copy lives in core/ (same convention as SmartBackoff); the iOS shared
 * module is not JVM-testable on this host, so the runnable test lives here.
 */
class ReconnectPolicyTest {

    @Test
    fun `fresh policy is not exhausted and starts at the initial delay`() {
        val p = ReconnectPolicy()
        assertEquals(0, p.attemptCount)
        assertFalse(p.exhausted)
        assertEquals(2_000L, p.nextDelayMs())
    }

    @Test
    fun `delay doubles each failure up to the cap`() {
        val p = ReconnectPolicy(initialDelayMs = 2_000L, maxDelayMs = 30_000L, maxAttempts = 10)
        assertEquals(2_000L, p.nextDelayMs())   // before any failure
        p.recordFailure()
        assertEquals(2_000L, p.nextDelayMs())   // attempt 1 done -> next delay still 2s (1 shl 0)
        p.recordFailure()
        assertEquals(4_000L, p.nextDelayMs())   // 2s * 2^1
        p.recordFailure()
        assertEquals(8_000L, p.nextDelayMs())   // 2s * 2^2
        p.recordFailure()
        assertEquals(16_000L, p.nextDelayMs())  // 2s * 2^3
        p.recordFailure()
        assertEquals(30_000L, p.nextDelayMs())  // 2s * 2^4 = 32s -> capped at 30s
        p.recordFailure()
        assertEquals(30_000L, p.nextDelayMs())  // stays capped
    }

    @Test
    fun `exhausts after maxAttempts failures and stops allowing retries`() {
        val p = ReconnectPolicy(maxAttempts = 3)
        assertTrue(p.recordFailure())   // 1st failure -> allowed
        assertTrue(p.recordFailure())   // 2nd failure -> allowed
        assertFalse(p.recordFailure())  // 3rd failure -> exhausted, no more retries
        assertTrue(p.exhausted)
        assertEquals(3, p.attemptCount)
    }

    @Test
    fun `success resets the counter so a later drop starts fresh`() {
        val p = ReconnectPolicy(maxAttempts = 3)
        p.recordFailure()
        p.recordFailure()
        assertEquals(2, p.attemptCount)
        p.recordSuccess()
        assertEquals(0, p.attemptCount)
        assertFalse(p.exhausted)
        assertEquals(2_000L, p.nextDelayMs())   // back to the initial delay
    }

    @Test
    fun `reset clears the counter (fresh user-initiated connect)`() {
        val p = ReconnectPolicy(maxAttempts = 2)
        p.recordFailure()
        p.recordFailure()
        assertTrue(p.exhausted)
        p.reset()
        assertEquals(0, p.attemptCount)
        assertFalse(p.exhausted)
    }

    @Test
    fun `custom initial and cap are honored`() {
        val p = ReconnectPolicy(initialDelayMs = 500L, maxDelayMs = 1_500L, maxAttempts = 5)
        assertEquals(500L, p.nextDelayMs())
        p.recordFailure()
        assertEquals(500L, p.nextDelayMs())   // 500 * 2^0
        p.recordFailure()
        assertEquals(1_000L, p.nextDelayMs()) // 500 * 2^1
        p.recordFailure()
        assertEquals(1_500L, p.nextDelayMs()) // 500 * 2^2 = 2000 -> capped 1500
    }
}