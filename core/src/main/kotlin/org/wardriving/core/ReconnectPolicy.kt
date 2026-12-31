// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

/**
 * Bounded exponential-backoff reconnect policy (t_aa416d9c). PURE + unit-testable
 * (no coroutines / no BLE) so the reconnect-retry behavior is proven on the JVM
 * without a radio. Used by the iOS side to pace automatic reconnects after a
 * transient BLE drop: try, fail, wait, try again — up to [maxAttempts], with the
 * delay doubling each failure (capped at [maxDelayMs]) and reset on success.
 *
 * Why bounded: Meshtastic rotates its BLE random address, so a missed live
 * advertisement fails the connect; retrying a few times with growing gaps recovers
 * from a transient drop WITHOUT hammering a dead/out-of-range node forever.
 *
 * PARITY COPY of ios/shared/.../RadioBridge.kt's ReconnectPolicy — kept in sync
 * (same convention as SmartBackoff, which also lives in both core/ and
 * ios/shared/). The iOS shared module is not a JVM-testable gradle project on
 * this host, so the runnable test lives here in :core.
 */
class ReconnectPolicy(
    private val initialDelayMs: Long = 2_000L,
    private val maxDelayMs: Long = 30_000L,
    private val maxAttempts: Int = 6,
) {
    private var attempts = 0

    /** Number of reconnect attempts made so far (0 = fresh). */
    val attemptCount: Int get() = attempts

    /** True once [maxAttempts] failures have been recorded — stop retrying. */
    val exhausted: Boolean get() = attempts >= maxAttempts

    /** Delay before the NEXT attempt (call only when [exhausted] is false). */
    fun nextDelayMs(): Long =
        (initialDelayMs * (1L shl (attempts - 1).coerceAtLeast(0)))
            .coerceAtMost(maxDelayMs)

    /** Record a FAILED attempt; returns whether another attempt is allowed. */
    fun recordFailure(): Boolean {
        attempts++
        return !exhausted
    }

    /** Record a SUCCESS: reset the counter so a later drop starts fresh. */
    fun recordSuccess() { attempts = 0 }

    /** Full reset (e.g. a fresh user-initiated connect). */
    fun reset() { attempts = 0 }
}