// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Co-travel rendering contract (server v158/v159 — `coverage.py`):
 *
 * A co-travel dot contributed NO coverage to its cell (the server skips it before
 * `sample_count`, `listeners`, `rssi`, `heard` and `acked`). It only raises
 * `co_travel_dots`, and a cell whose ONLY evidence is such dots is served as
 * status 10 (COV_CO_TRAVEL) with `sample_count == 0`.
 *
 * The client must therefore:
 *  - paint a PINK DOT where the evidence is, and
 *  - NOT paint a pink CELL block (that would claim coverage nobody measured).
 *
 * User report driving these tests (2026-10-24): "Cells turning pink but I'd expect
 * pink dots and clear cells."
 */
class CoTravelCellTest {

    private fun cell(
        status: Int = 1,
        sampleCount: Int = 0,
        coTravelDots: Int = 0,
        opacity: Double = 1.0,
    ) = GridCell(
        cellX = -21361, cellY = 15846, status = status,
        sampleCount = sampleCount, quality = 0, opacity = opacity,
        swLat = 42.75258768758511, swLon = -78.80037456377461,
        coTravelDots = coTravelDots,
    )

    @Test
    fun `a cell whose only evidence is co-travel is dot-only, never a fill`() {
        val pinkOnly = cell(status = 10, sampleCount = 0, coTravelDots = 1)
        assertTrue(pinkOnly.isCoTravelOnly, "sample_count 0 + co_travel_dots > 0 => dot only")
    }

    @Test
    fun `a cell with real samples keeps its owned colour even when it also holds a dot`() {
        // The live server serves exactly this: status 1 / sample_count 102 / dots 1.
        val green = cell(status = 1, sampleCount = 102, coTravelDots = 1)
        assertFalse(green.isCoTravelOnly, "a co-travel dot on a measured cell must not clear the fill")
    }

    @Test
    fun `a plain measured cell is a fill`() {
        assertFalse(cell(status = 5, sampleCount = 4, coTravelDots = 0).isCoTravelOnly)
    }

    @Test
    fun `an empty cell is never a fill`() {
        assertFalse(cell(status = 0, sampleCount = 0, coTravelDots = 0).isCoTravelOnly)
    }

    @Test
    fun `fromMap parses co_travel_dots from the served payload`() {
        val m = mapOf<String, Any?>(
            "cell_x" to -21357, "cell_y" to 15860, "cell_size" to 300.0,
            "status" to 10, "sample_count" to 0, "quality" to 0,
            "opacity" to 1.0,
            "sw_lat" to 42.7903591950337, "sw_lon" to -78.78561855823704,
            "co_travel" to true, "co_travel_dots" to 1,
        )
        val c = GridCell.fromMap(m)!!
        assertEquals(1, c.coTravelDots)
        assertEquals(0, c.sampleCount)
        assertTrue(c.isCoTravelOnly)
    }

    @Test
    fun `fromMap defaults co_travel_dots to 0 when the server omits it`() {
        val m = mapOf<String, Any?>("cell_x" to 1, "cell_y" to 2, "status" to 5)
        val c = GridCell.fromMap(m)!!
        assertEquals(0, c.coTravelDots)
        assertFalse(c.isCoTravelOnly)
    }

    @Test
    fun `centre sits inside the cell ring`() {
        val c = cell(status = 10, sampleCount = 0, coTravelDots = 1)
        val (lat, lon) = c.center()
        val ring = c.polygonRing()
        val lats = ring.map { it.second }
        val lons = ring.map { it.first }
        assertTrue(lat > lats.min() && lat < lats.max(), "centre lat inside the ring")
        assertTrue(lon > lons.min() && lon < lons.max(), "centre lon inside the ring")
    }

    @Test
    fun `the co-travel dot colour is the server pink and is not a coverage colour`() {
        assertEquals("#ff69b4", StatusPalette.COTRAVEL)
        // pink must never be what a coverage fill uses by accident
        assertFalse(StatusPalette.DEFAULT[1] == StatusPalette.COTRAVEL)
        assertFalse(StatusPalette.DEFAULT[5] == StatusPalette.COTRAVEL)
    }
}
