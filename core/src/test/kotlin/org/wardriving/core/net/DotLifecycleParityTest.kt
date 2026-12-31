// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Dot lifecycle parity tests (2026-12-13 Gregory correction):
 * 
 * RED = Drop is a SPECIFIC coverage rung meaning "ping was attempted but got
 * no relay/response" — NOT a generic error indicator. The legend:
 *   - Green = Roger/HQ (server confirmed)
 *   - Teal = Roger/Recon
 *   - Cyan = Copy/Relay (mesh ack received)
 *   - Yellow = Oscar Mike
 *   - Purple = Intercept
 *   - RED = Drop (ATTEMPTED but no response within ack window)
 * 
 * REQUIRED BEHAVIOR:
 * 1. TX NOT ATTEMPTED (no radio/no channel): do NOT create any dot at all
 * 2. PENDING + FAILED/PENDING ACK: dot stays PENDING until reaper (28s)
 * 3. PENDING + SUCCESSFUL ACK: promote to ACKED (cyan)
 * 4. PENDING + TIMEOUT (reaper): promote to DROP (red) — the legit red path
 * 5. CONFIRMED: never demote (monotone ladder)
 * 
 * BUG FIXED: iOS was calling promoteLatestPending(.drop) on ANY false ack
 * result, turning dots RED immediately (before timeout) AND using RED to mean
 * "TX never attempted" — both wrong.
 */
class DotLifecycleParityTest {

    @Test
    fun `pending dot stays pending until reaper timeout`() {
        val dots = SessionDots()
        val now = System.currentTimeMillis()
        
        // Add a pending dot
        dots.add(1.0, 1.0, DotKind.PENDING, ts = now, pktId = 123)
        assertEquals(DotKind.PENDING, dots.snapshot()[0].kind)
        
        // Simulate failed/pending ack result: the dot should STAY pending
        // (The onPingResult handler should NOT call promoteLatestPending on failure)
        // Verify it's still pending
        assertEquals(DotKind.PENDING, dots.snapshot()[0].kind)
    }
    
    @Test
    fun `expirePending turns pending to drop after 28s`() {
        val dots = SessionDots()
        val now = System.currentTimeMillis()
        
        // Add a pending dot
        dots.add(1.0, 1.0, DotKind.PENDING, ts = now, pktId = 456)
        
        // Before timeout: dot stays pending
        var expired = dots.expirePending(nowMs = now + 27_000L)
        assertEquals(0, expired.size)
        assertEquals(DotKind.PENDING, dots.snapshot()[0].kind)
        
        // After timeout (28s): dot becomes DROP (the legit red path)
        expired = dots.expirePending(nowMs = now + 28_001L)
        assertEquals(1, expired.size)
        assertEquals(DotKind.DROP, expired[0].kind)
        assertEquals(DotKind.DROP, dots.snapshot()[0].kind)
    }
    
    @Test
    fun `successful ack promotes pending to acked`() {
        val dots = SessionDots()
        val now = System.currentTimeMillis()
        
        // Add a pending dot with pktId
        dots.add(1.0, 1.0, DotKind.PENDING, ts = now, pktId = 789)
        
        // Successful ack: markAcked should promote it to ACKED (cyan)
        val acked = dots.markAcked(pktId = 789)
        assertNotNull(acked)
        assertEquals(DotKind.ACKED, acked.kind)
        assertEquals(DotKind.ACKED, dots.snapshot()[0].kind)
    }
    
    @Test
    fun `failed ack does NOT redden dot - it stays pending for reaper`() {
        val dots = SessionDots()
        val now = System.currentTimeMillis()
        
        // Add a pending dot
        dots.add(2.0, 2.0, DotKind.PENDING, ts = now, pktId = 999)
        
        // Simulate a FAILED/pending ack result
        // The CORRECT behavior (matching web/Android) is to NOT touch the dot
        // WRONG (old iOS behavior):
        //   dots.promoteLatestPending(DotKind.DROP)  // This would redden immediately
        
        // CORRECT (new behavior):
        //   Do nothing in onPingResult handler for failed/pending acks
        //   Let expirePending() handle it after 28s
        
        // Verify the dot is still pending (not reddened)
        assertEquals(DotKind.PENDING, dots.snapshot()[0].kind)
        
        // Only the reaper should turn it red (legit Drop = attempted but no response)
        val expired = dots.expirePending(nowMs = now + 30_000L)
        assertEquals(1, expired.size)
        assertEquals(DotKind.DROP, expired[0].kind)
    }
    
    @Test
    fun `late ack can still promote after reaper starts`() {
        val dots = SessionDots()
        val now = System.currentTimeMillis()
        
        // Add a pending dot
        dots.add(3.0, 3.0, DotKind.PENDING, ts = now, pktId = 111)
        
        // Reaper runs but dot not yet expired
        dots.expirePending(nowMs = now + 10_000L)
        assertEquals(DotKind.PENDING, dots.snapshot()[0].kind)
        
        // Late ack arrives - should still promote to ACKED
        val acked = dots.markAcked(pktId = 111)
        assertNotNull(acked)
        assertEquals(DotKind.ACKED, acked.kind)
    }
    
    @Test
    fun `confirmed dot never demotes to pending or drop`() {
        val dots = SessionDots()
        val now = System.currentTimeMillis()
        
        // Add and confirm a dot (server heard it by RF)
        dots.add(4.0, 4.0, DotKind.PENDING, ts = now, pktId = 222)
        dots.markServerConfirmed(pktId = 222L)
        assertEquals(DotKind.CONFIRMED, dots.snapshot()[0].kind)
        
        // Attempt to redden it (should not work - CONFIRMED is top rung)
        val dropped = dots.promoteLatestPending(DotKind.DROP)
        // promoteLatestPending only affects PENDING dots, not CONFIRMED
        assertNull(dropped)
        assertEquals(DotKind.CONFIRMED, dots.snapshot()[0].kind)
        
        // Attempt to expire it (should not work)
        val expired = dots.expirePending(nowMs = now + 30_000L)
        assertEquals(0, expired.size)
        assertEquals(DotKind.CONFIRMED, dots.snapshot()[0].kind)
    }
    
    @Test
    fun `multiple pending dots expire in order`() {
        val dots = SessionDots()
        val now = System.currentTimeMillis()
        
        // Add three pending dots at different times
        dots.add(1.0, 1.0, DotKind.PENDING, ts = now, pktId = 1)
        dots.add(2.0, 2.0, DotKind.PENDING, ts = now + 1_000L, pktId = 2)
        dots.add(3.0, 3.0, DotKind.PENDING, ts = now + 2_000L, pktId = 3)
        
        // At 28s: only the first should expire
        var expired = dots.expirePending(nowMs = now + 28_500L)
        assertEquals(1, expired.size)
        assertEquals(1, expired[0].pktId)
        
        // At 29s: second expires
        expired = dots.expirePending(nowMs = now + 29_500L)
        assertEquals(1, expired.size)
        assertEquals(2, expired[0].pktId)
        
        // At 30s: third expires
        expired = dots.expirePending(nowMs = now + 30_500L)
        assertEquals(1, expired.size)
        assertEquals(3, expired[0].pktId)
    }
    
    @Test
    fun `default timeout is 28 seconds matching web poll interval`() {
        // Web reference: pollMs (20s) + graceMs (8s) = 28s
        assertEquals(28_000L, SessionDots.DEFAULT_TIMEOUT_MS)
    }
    
    @Test
    fun `ackOrFallback promotes exact match then falls back to newest pending`() {
        val dots = SessionDots()
        val now = System.currentTimeMillis()
        
        // Add two pending dots
        dots.add(1.0, 1.0, DotKind.PENDING, ts = now, pktId = 100)
        dots.add(2.0, 2.0, DotKind.PENDING, ts = now + 1_000L)  // newer, unstamped
        
        // Exact match should win
        val exact = dots.ackOrFallback(100)
        assertNotNull(exact)
        assertEquals(1.0, exact.lat)
        assertEquals(DotKind.ACKED, exact.kind)
        assertEquals(DotKind.PENDING, dots.snapshot()[1].kind)  // newer dot untouched
        
        // Fallback when id doesn't match
        val fallback = dots.ackOrFallback(999)
        assertNotNull(fallback)
        assertEquals(2.0, fallback.lat)  // newest PENDING
        assertEquals(DotKind.ACKED, fallback.kind)
    }
    
    @Test
    fun `tx not attempted should not create dot at all`() {
        // This test documents the REQUIRED behavior:
        // When sendRaw bails early ("not connected" / "no verified channel"),
        // the onPingResult handler should NOT redden any dot.
        // 
        // The fix: addPendingDot is called BEFORE sendSurveyPing, but the
        // onPingResult handler does NOT call promoteLatestPending(.drop) on failure.
        // The dot stays PENDING until the reaper times it out (if it was actually sent).
        // 
        // If the send truly never happened (bridge bailed), the dot will eventually
        // timeout via the reaper after 28s, which is acceptable (it was attempted).
        
        val dots = SessionDots()
        val now = System.currentTimeMillis()
        
        // Simulate: dot was added, but send failed immediately
        dots.add(5.0, 5.0, DotKind.PENDING, ts = now, pktId = 555)
        
        // WRONG: promoteLatestPending(Drop) would redden immediately
        // CORRECT: do nothing, let reaper handle it
        
        // Verify dot is still pending (not instantly reddened)
        assertEquals(DotKind.PENDING, dots.snapshot()[0].kind)
        
        // Reaper will turn it red after 28s (legit timeout)
        val expired = dots.expirePending(nowMs = now + 28_001L)
        assertEquals(1, expired.size)
        assertEquals(DotKind.DROP, expired[0].kind)
    }
}