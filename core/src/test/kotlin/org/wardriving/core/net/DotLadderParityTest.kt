// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Three-way dot-path parity with the web reference (app.js), audit 2026-11-12.
 * Mirrors the iOS scratch-harness rules: the ladder NEVER demotes a
 * server-confirmed dot; acks match exactly then fall back; burst dots MOVE;
 * reaped dots are RETURNED for the poll-timeout report.
 * Test names avoid '/' and '>' (Android-side convention applies here too).
 */
class DotLadderParityTest {

    private fun confirmedDot(): Pair<SessionDots, SessionDot> {
        val d = SessionDots()
        d.add(1.0, 1.0, DotKind.PENDING, ts = 1, pktId = 5)
        d.markServerConfirmed(pktId = 5L)
        return d to d.snapshot().single()
    }

    @Test
    fun `ack never demotes a confirmed dot`() {
        val (d, dot) = confirmedDot()
        assertEquals(DotKind.CONFIRMED, dot.kind)
        assertNull(d.markAcked(5))
        val f = d.ackOrFallback(5)
        assertNull(f) // no other pending exists; confirmed untouched
        assertEquals(DotKind.CONFIRMED, d.snapshot().single().kind)
    }

    @Test
    fun `co-travel never demotes confirmed and never repaints pink`() {
        val (d, _) = confirmedDot()
        assertEquals(0, d.promoteToCoTravel(setOf(5L)))
        assertEquals(DotKind.CONFIRMED, d.snapshot().single().kind)
        d.add(2.0, 2.0, DotKind.SKIP_OTHER, ts = 2, pktId = 9)
        assertEquals(0, d.promoteToCoTravel(setOf(9L)))
        assertEquals(DotKind.SKIP_OTHER, d.snapshot()[1].kind)
    }

    @Test
    fun `observer tiers never demote confirmed`() {
        val (d, _) = confirmedDot()
        assertEquals(0, d.promoteToObserved(tealPkts = setOf(5L), yellowPkts = emptySet()))
        assertEquals(DotKind.CONFIRMED, d.snapshot().single().kind)
    }

    @Test
    fun `ackOrFallback matches exact id first, else newest pending`() {
        val d = SessionDots()
        d.add(1.0, 1.0, DotKind.PENDING, ts = 1, pktId = 111)
        d.add(1.1, 1.1, DotKind.PENDING, ts = 2)          // newer, unstamped
        val exact = d.ackOrFallback(111)
        assertEquals(1.0, exact?.lat)                     // the OLDER exact dot wins
        assertEquals(DotKind.PENDING, d.snapshot()[1].kind) // exact match: no fallback
        val fb = d.ackOrFallback(999)                     // id did not stick
        assertEquals(1.1, fb?.lat)                        // newest PENDING falls back
    }

    @Test
    fun `ackOrFallback with null id promotes newest pending only`() {
        val d = SessionDots()
        d.add(1.0, 1.0, DotKind.ACKED, ts = 1)
        d.add(2.0, 2.0, DotKind.PENDING, ts = 2)
        val f = d.ackOrFallback(null)
        assertEquals(2.0, f?.lat)
    }

    @Test
    fun `moveTo relocates a dot and rekindles unless confirmed`() {
        val d = SessionDots()
        val dot = d.add(1.0, 1.0, DotKind.PENDING, ts = 1)
        val moved = d.moveTo(dot.id, 2.0, 3.0, ts = 9, rekindleIfNotConfirmed = DotKind.ACKED)
        assertEquals(2.0, moved?.lat)
        assertEquals(3.0, moved?.lon)
        assertEquals(9L, moved?.ts)
        assertEquals(DotKind.ACKED, moved?.kind)
        d.markServerConfirmed(pktId = null, lat = 2.0, lon = 3.0)
        val again = d.moveTo(dot.id, 5.0, 5.0, ts = 20, rekindleIfNotConfirmed = DotKind.PENDING)
        assertEquals(DotKind.CONFIRMED, again?.kind)      // green never overwritten
        assertEquals(5.0, again?.lat)                     // but the web still MOVES it
    }

    @Test
    fun `stampPkt tags only dots without a packet id`() {
        val d = SessionDots()
        val a = d.add(1.0, 1.0, DotKind.ACKED, ts = 1)
        val b = d.add(2.0, 2.0, DotKind.ACKED, ts = 1, pktId = 42)
        assertNotNull(d.stampPkt(a.id, 77))
        assertEquals(77, d.snapshot()[0].pktId)
        d.stampPkt(b.id, 99)
        assertEquals(42, d.snapshot()[1].pktId)           // never re-stamped
    }

    @Test
    fun `a skipped-other dot is pink like web catch-all and expirable`() {
        assertEquals(StatusPalette.Dots.PINK, DotKind.SKIP_OTHER.color)
        val d = SessionDots()
        d.add(1.0, 1.0, DotKind.SKIP_OTHER, ts = 0)
        // skip dots were never sent — the reaper must ignore them
        assertEquals(0, d.expirePending(nowMs = 999_999).size)
    }

    @Test
    fun `default timeout is the web 28s window`() {
        assertEquals(28_000L, SessionDots.DEFAULT_TIMEOUT_MS)
    }
}
