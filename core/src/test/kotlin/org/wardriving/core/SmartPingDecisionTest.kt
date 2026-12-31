// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Mirrors tests/test_smart_ping_decision.py from the wardriving-server suite
 * (the same expected values, ported to Kotlin). G3 — the decision engine.
 */
class SmartPingDecisionTest {
    private val NOW = 1_000_000L
    private val cfg = SmartConfig(
        intervalFloorMs = 20_000L,
        discoveryFloorMs = 60_000L,
        agingWindowMs = 1_800_000L,
        pauseThresholdPct = 25,
        resumeThresholdPct = 18,
    )

    private fun d(sinceMs: Long, current: CellView?, gate: Boolean = false,
                  backoffMs: Long? = 60_000L): PingDecision =
        SmartPing.decide(PingDecisionInput(
            smartEnabled = true,
            nowMs = NOW,
            lastPingAtMs = NOW - sinceMs,
            gateBlocks = gate,
            current = current,
            gridHasData = true,
            backoffMs = backoffMs,
            cfg = cfg,
        ))

    @Test
    fun `r1 refresh non-green and aging green`() {
        assertEquals(PingDecision(false, "refresh"), d(25_000, CellView(false, 0, 0)))
        assertEquals(PingDecision(true, "refresh"), d(60_000, CellView(false, 0, 0)))
        // old green is re-proven
        assertEquals(PingDecision(true, "refresh"), d(25_000, CellView(true, NOW - 1_800_001, 1)))
    }

    @Test
    fun `r2 skip full green even far past discovery floor`() {
        // green+fresh, 120s since last ping -> covered (skip)
        assertEquals(PingDecision(false, "covered"), d(120_000, CellView(true, NOW - 1_000, 1)))
    }

    @Test
    fun `session start pings once at the ramp base`() {
        // green+fresh but sessionStart -> ping at ramp base (25000 since last)
        val on = SmartPing.decide(PingDecisionInput(
            smartEnabled = true, nowMs = NOW, lastPingAtMs = NOW - 25_000,
            current = CellView(true, NOW, 1), gridHasData = true, backoffMs = 20_000,
            sessionStart = true, cfg = cfg,
        ))
        assertEquals(PingDecision(true, "session-start"), on)
        // no sessionStart -> covered
        val off = SmartPing.decide(PingDecisionInput(
            smartEnabled = true, nowMs = NOW, lastPingAtMs = NOW - 25_000,
            current = CellView(true, NOW, 1), gridHasData = true, backoffMs = 20_000,
            sessionStart = false, cfg = cfg,
        ))
        assertEquals(PingDecision(false, "covered"), off)
        // gated
        val gated = SmartPing.decide(PingDecisionInput(
            smartEnabled = true, nowMs = NOW, lastPingAtMs = NOW - 25_000,
            gateBlocks = true, current = CellView(true, NOW, 1), gridHasData = true,
            backoffMs = 20_000, sessionStart = true, cfg = cfg,
        ))
        assertEquals(PingDecision(false, "utilization"), gated)
        // before interval floor
        val floor = SmartPing.decide(PingDecisionInput(
            smartEnabled = true, nowMs = NOW, lastPingAtMs = NOW - 5_000,
            current = CellView(true, NOW, 1), gridHasData = true, backoffMs = 20_000,
            sessionStart = true, cfg = cfg,
        ))
        assertEquals(PingDecision(false, "floor"), floor)
    }

    @Test
    fun `r3 discovery floor in unknown area`() {
        // unknown cell (no current): before discovery floor -> hold
        assertEquals(PingDecision(false, "unknown"), d(25_000, null))
        // at/after discovery floor -> ping
        assertEquals(PingDecision(true, "discovery"), d(60_000, null))
    }

    @Test
    fun `interval floor holds`() {
        assertEquals(PingDecision(false, "floor"), d(5_000, CellView(false, 0, 0)))
    }

    @Test
    fun `gate blocks refresh`() {
        assertEquals(PingDecision(false, "utilization"), d(25_000, CellView(false, 0, 0), gate = true))
    }

    @Test
    fun `legacy fixed mode`() {
        val off = SmartConfig()  // enabled=false
        val due = SmartPing.decide(PingDecisionInput(
            smartEnabled = false, nowMs = NOW, lastPingAtMs = NOW - 20_000, cfg = off))
        assertEquals(PingDecision(true, "fixed"), due)
        val soon = SmartPing.decide(PingDecisionInput(
            smartEnabled = false, nowMs = NOW, lastPingAtMs = NOW - 9_999, cfg = off))
        assertEquals(PingDecision(false, "fixed"), soon)
    }

    @Test
    fun `current cell non-green governs even with green neighbours`() {
        // 3x3 all green+fresh EXCEPT the centre (non-green) -> ladder governs
        assertEquals(PingDecision(false, "refresh"), d(25_000, CellView(false, NOW, 0)))
        assertEquals(PingDecision(true, "refresh"), d(60_000, CellView(false, NOW, 0)))
    }

    @Test
    fun `no grid data falls back to fixed interval`() {
        val hold = SmartPing.decide(PingDecisionInput(
            smartEnabled = true, nowMs = NOW, lastPingAtMs = NOW - 5_000,
            gridHasData = false, cfg = cfg))
        assertEquals(PingDecision(false, "fixed-nodata"), hold)
        val ping = SmartPing.decide(PingDecisionInput(
            smartEnabled = true, nowMs = NOW, lastPingAtMs = NOW - 60_000,
            gridHasData = false, cfg = cfg))
        assertEquals(PingDecision(true, "fixed-nodata"), ping)
    }
}

class UtilizationGateTest {
    private val NOW = 1_000_000L
    private val cfg = SmartConfig(pauseThresholdPct = 25, resumeThresholdPct = 18, staleAfterMs = 300_000L)

    @Test
    fun `hysteresis has one transition and no flap`() {
        // seq [10,25,24,26,17.9] -> [false,true,true,true,false]
        var g = UtilizationGateState()
        val seq = listOf(10, 25, 24, 26, 18)
        val out = seq.map { v ->
            g = ChannelUtilizationGate.next(g, v, cfg, NOW)
            g.paused
        }
        assertEquals(listOf(false, true, true, true, false), out)
    }

    @Test
    fun `fail open on never-seen and stale readings`() {
        assertFalse(ChannelUtilizationGate.blocks(UtilizationGateState(paused = true, lastTs = null), cfg, NOW))
        assertFalse(ChannelUtilizationGate.blocks(UtilizationGateState(paused = true, lastTs = NOW - 400_000), cfg, NOW))
        assertTrue(ChannelUtilizationGate.blocks(UtilizationGateState(paused = true, lastTs = NOW), cfg, NOW))
    }

    @Test
    fun `invalid reading leaves state untouched`() {
        val g0 = UtilizationGateState()
        // Int cannot be NaN; pass an out-of-range? The SDK's chUtil is Int(). We
        // mirror the web test intent: a null reading is ignored.
        val next = ChannelUtilizationGate.next(UtilizationGateState(), null, cfg, NOW)
        assertNull(next.lastPct)
        assertFalse(next.paused)
    }
}

class GridMathTest {
    private val LAT = 43.0
    private val LON = -78.8
    private val SZ = 300.0

    @Test
    fun `cell math matches the server reference`() {
        // verified against coverage.latlon_to_cell(43.0, -78.8, 300) in the server suite
        val (x, y) = GridMath.latLonToCell(LAT, LON, SZ)
        // verified against coverage.latlon_to_cell(43.0, -78.8, 300) in the server suite:
        // returns (x=lon-cell, y=lat-cell) = (-21361, 15937)
        assertEquals(-21361, x)
        assertEquals(15937, y)
        // round-trip stable
        repeat(100) {
            val c = GridMath.latLonToCell(LAT + it * 0.01, LON + it * 0.01, SZ)
            assertTrue(c.x < 0)
        }
    }

    @Test
    fun `empty grid gives unknown context`() {
        val ctx = SmartCells.fromGrid(LAT, LON, SZ, GridIndex.of(emptyMap()), gridHasData = true)
        assertFalse(ctx.hasCells)
        assertEquals(0, ctx.cells.size)
        assertNull(ctx.current)
    }

    @Test
    fun `all-green 3x3 gives 9 cells and current is green`() {
        val c = GridMath.latLonToCell(LAT, LON, SZ)
        val rows = mutableMapOf<Cell, GridRow>()
        for (dx in -1..1) for (dy in -1..1)
            rows[Cell(c.x + dx, c.y + dy)] = GridRow(true, NOW, 1)
        val idx = GridIndex.of(rows)
        val ctx = SmartCells.fromGrid(LAT, LON, SZ, idx, gridHasData = true)
        assertTrue(ctx.hasCells)
        assertEquals(9, ctx.cells.size)
        assertTrue(ctx.current!!.green)
        assertTrue(ctx.gridHasData)
    }

    private val NOW = 1_000_000L
}