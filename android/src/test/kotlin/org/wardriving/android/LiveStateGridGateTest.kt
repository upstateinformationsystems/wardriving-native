// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import org.wardriving.core.net.GridCell
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * t_81acbbea poll-path battery gate: LiveState.updateGrid must NOT fire
 * notifyChanged() on server time-decay churn (last_ts re-stamp + raw opacity
 * drift), but MUST fire on a real visible change (status flip, cell added/
 * removed, meaningful fade). Mirrors the iOS GridRow visibleOpacity == gate.
 */
class LiveStateGridGateTest {

    private fun cell(x: Int, y: Int, status: Int, opacity: Double = 0.5,
                     lastTs: Long = 1000L): GridCell = GridCell(
        cellX = x, cellY = y, status = status, opacity = opacity, lastTs = lastTs)

    /** Count notifyChanged() firings by registering a listener. */
    private fun withNotifyCount(block: () -> Unit): Int {
        var count = 0
        val listener: () -> Unit = { count++ }
        LiveState.addListener(listener)
        try { block() } finally {
            LiveState.removeListener(listener)
        }
        return count
    }

    @Test
    fun decayOnlyChurnDoesNotNotify() {
        // LiveState is a singleton: prime the fingerprint with a known baseline
        // FIRST (outside the counted window), then simulate the server re-stamping
        // last_ts + decaying opacity every poll with NO visible change.
        LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.5, lastTs = 1000L)))

        val fired = withNotifyCount {
            // Pure decay churn: last_ts re-stamps every poll (the server does this
            // on every rebuild), opacity UNCHANGED. This is the exact churn the
            // gate exists to swallow — no notify.
            LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.500, lastTs = 2000L)))
            LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.500, lastTs = 3000L)))
            LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.500, lastTs = 4000L)))
            LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.500, lastTs = 5000L)))
            LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.500, lastTs = 6000L)))
        }
        assertEquals("last_ts-only churn must NOT notify (battery gate)", 0, fired)
    }

    @Test
    fun statusFlipNotifies() {
        LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.5)))
        val fired = withNotifyCount {
            LiveState.updateGrid(listOf(cell(1, 2, status = 5, opacity = 0.5)))  // 1→5 visible
        }
        assertEquals("a status flip is a real paint change", 1, fired)
    }

    @Test
    fun cellAddedNotifies() {
        LiveState.updateGrid(listOf(cell(1, 2, status = 1)))
        val fired = withNotifyCount {
            LiveState.updateGrid(listOf(cell(1, 2, status = 1), cell(3, 4, status = 1)))
        }
        assertEquals("a new cell is a real paint change", 1, fired)
    }

    @Test
    fun meaningfulFadeNotifies() {
        // opacity 0.5 → 0.10 crosses many 1/128 quantization steps = visible fade
        LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.5)))
        val fired = withNotifyCount {
            LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.10)))
        }
        assertTrue("a meaningful fade must notify", fired >= 1)
    }

    @Test
    fun subQuantumOpacityDriftDoesNotNotify() {
        // 0.500 → 0.502 is ~0.26 of a 1/128 step — invisible, must not notify
        LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.500)))
        val fired = withNotifyCount {
            LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.501)))
            LiveState.updateGrid(listOf(cell(1, 2, status = 1, opacity = 0.502)))
        }
        assertEquals("sub-quantum opacity drift must NOT notify", 0, fired)
    }
}