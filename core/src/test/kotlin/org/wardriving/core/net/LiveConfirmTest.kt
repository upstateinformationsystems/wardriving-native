// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import org.wardriving.core.GridMath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Server-confirmed GREEN dots — 1:1 port of the iOS macOS harness
 * (scratch/livegate_harness.swift, 19 checks, ALL_PASS) per t_73627c08.
 * Plain JVM, no Robolectric: the whole confirm path (LiveGates +
 * SessionDots.markServerConfirmed + served-cell keys) is pure core code.
 * Every case name mirrors its Swift harness line so parity audits diff by
 * name.
 */
class LiveConfirmTest {

    // the harness node numbers — !1c09a29a is the test node, !91075b18 the server ear.
    private val me: Long = 0x1C09_A29AL
    private val other: Long = 0x9107_5B18L

    // ── gates (web handleLiveEvent parity) ─────────────────────────────────
    @Test fun `t1 rf-confirmed greens`() {
        assertTrue(LiveGates.shouldConfirm("heard", "rf", null, true, other, me))
    }

    @Test fun `self-echo src=app does NOT green`() {
        assertTrue(!LiveGates.shouldConfirm("heard", "app", null, true, null, me))
    }

    @Test fun `wrong actor does NOT green`() {
        assertTrue(!LiveGates.shouldConfirm("heard", "rf", null, false, other, me))
    }

    @Test fun `t2 recon relay greens`() {
        assertTrue(LiveGates.shouldConfirm("heard", "obs", "recon", true, other, me))
    }

    @Test fun `t2 recon self-listener does NOT green`() {
        assertTrue(!LiveGates.shouldConfirm("heard", "obs", "recon", true, me, me))
    }

    @Test fun `t3 server_ack greens`() {
        assertTrue(LiveGates.shouldConfirm("server_ack", "app", null, true, other, me))
    }

    @Test fun `t3 server_ack without listener does NOT green`() {
        assertTrue(!LiveGates.shouldConfirm("server_ack", "app", null, true, null, me))
    }

    @Test fun `non-confirm event types ignored`() {
        assertTrue(!LiveGates.shouldConfirm("tapback_direction", "rf", null, true, other, me))
    }

    // ── URL derivation ──────────────────────────────────────────────────────
    @Test fun `http derives ws url`() {
        assertEquals("ws://100.126.198.65:8000/ws", LiveGates.liveURL("http://100.126.198.65:8000"))
    }

    @Test fun `https derives wss url trailing slash`() {
        assertEquals("wss://agent.tail9b7a54.ts.net/ws", LiveGates.liveURL("https://agent.tail9b7a54.ts.net/"))
    }

    @Test fun `empty base derives null`() {
        assertNull(LiveGates.liveURL(""))
    }

    // ── dot promotion mechanics ─────────────────────────────────────────────
    private val la = 43.0652
    private val lo = -78.87825

    @Test fun `exact pkt greens exactly one`() {
        val dots = SessionDots()
        dots.add(la, lo, DotKind.PENDING, 0L, 123)
        dots.add(42.6708, -78.89975, DotKind.PENDING, 0L, 456)   // far cell, distinct pkt
        assertEquals(1, dots.markServerConfirmed(pktId = 123L))
    }

    @Test fun `only pkt 123 green`() {
        val dots = SessionDots()
        dots.add(la, lo, DotKind.PENDING, 0L, 123)
        dots.add(42.6708, -78.89975, DotKind.PENDING, 0L, 456)
        dots.markServerConfirmed(pktId = 123L)
        val s = dots.snapshot()
        assertEquals(DotKind.CONFIRMED, s[0].kind)
        assertEquals(DotKind.PENDING, s[1].kind)
    }

    @Test fun `already-confirmed not re-counted`() {
        val dots = SessionDots()
        dots.add(la, lo, DotKind.PENDING, 0L, 123)
        dots.markServerConfirmed(pktId = 123L)
        assertEquals(0, dots.markServerConfirmed(pktId = 123L))
    }

    @Test fun `unknown pkt greens nothing`() {
        val dots = SessionDots()
        dots.add(la, lo, DotKind.PENDING, 0L, 123)
        assertEquals(0, dots.markServerConfirmed(pktId = 999L))
    }

    @Test fun `cell fallback greens same-cell pkt-less dot`() {
        // Mirror the harness's shared-list order: build the same four dots and
        // confirm pkt 123 first, so the cell event finds exactly one
        // not-yet-confirmed dot in the cell (the pkt-less d3) — the harness's
        // "got 1".
        val dots = SessionDots()
        dots.add(la, lo, DotKind.PENDING, 0L, 123)
        dots.add(42.6708, -78.89975, DotKind.PENDING, 0L, 456)
        dots.add(la + 0.0002, lo + 0.0002, DotKind.PENDING, 0L, null)  // same cell as (la,lo)
        dots.markServerConfirmed(pktId = 123L)
        assertEquals(1, dots.markServerConfirmed(pktId = null, lat = la + 0.0001, lon = lo + 0.0001))
    }

    @Test fun `pkt-less coord-less event greens nothing`() {
        val dots = SessionDots()
        dots.add(la, lo, DotKind.PENDING, 0L, 123)
        dots.add(42.6708, -78.89975, DotKind.PENDING, 0L, 456)
        dots.add(la + 0.0002, lo + 0.0002, DotKind.PENDING, 0L, null)
        dots.add(42.7748, -78.92175, DotKind.PENDING, 0L, null)
        dots.markServerConfirmed(pktId = 123L)
        assertEquals(0, dots.markServerConfirmed(pktId = null))
    }

    @Test fun `signed pktId matches u32 event id`() {
        val dots = SessionDots()
        val big: Long = 0xFFFF_FFFFL                    // 4294967280 — > Int.MAX_VALUE
        dots.add(la, lo, DotKind.PENDING, 0L, big.toInt())   // signed Int32 bit pattern
        assertEquals(1, dots.markServerConfirmed(pktId = big))
    }

    // ── parity cell keys: match the server's served cell (containment-verified) ──
    @Test fun `parity key == served key`() {
        val c = GridMath.latLonToCell(la, lo)
        assertEquals(-21383, c.x)
        assertEquals(15962, c.y)
    }
}
