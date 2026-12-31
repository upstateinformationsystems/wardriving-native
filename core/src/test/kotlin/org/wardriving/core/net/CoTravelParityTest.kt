// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * COV_CO_TRAVEL = status 10 (server v158, live 2026-10-24).
 *
 * The backend added a new rung to the coverage ladder: cells whose dots trace to
 * a co-travelling partner. It is SKIP-LIKE — ranked just above DROP, never
 * proven — so a native client that doesn't know it either drops those cells or
 * paints them as unknown gray. These tests pin the three places that matter:
 * colour, rank, and the "keep probing" decision.
 *
 * Reference: app.js `stColor[10] = "#ff69b4"` and
 * `CELL_RANK = {0:0, 10:1, 3:1, 2:1, 6:1, 7:1, 5:2, 9:3, 8:4, 1:5}`.
 */
class CoTravelParityTest {

    private val pink = "#ff69b4"

    @Test
    fun `status 10 is pink in the default palette`() {
        assertEquals(pink, StatusPalette.color(10))
    }

    @Test
    fun `status 10 is pink in every palette, including the colour-blind sets`() {
        // app.js carries 10 in every palette; a CB user must not lose the rung.
        for (name in StatusPalette.PALETTE_NAMES) {
            assertEquals(pink, StatusPalette.color(10, StatusPalette.palette(name)), "palette $name")
        }
    }

    @Test
    fun `status 10 has a legend label`() {
        val label = StatusPalette.label(10)
        assertTrue(label.contains("CO-TRAVEL", ignoreCase = true) || label.contains("CO_TRAVEL"),
            "legend label was '$label'")
    }

    @Test
    fun `unknown statuses still fall back and are not confused with 10`() {
        assertEquals(StatusPalette.FALLBACK, StatusPalette.color(42))
    }

    @Test
    fun `status 10 ranks just above DROP and below every real observation`() {
        val ladder = Ladder.DEFAULT
        assertEquals(0, ladder.rankOf(0), "DROP is the floor")
        assertEquals(1, ladder.rankOf(10), "CO-TRAVEL is the first rung above DROP")
        assertTrue(ladder.rankOf(10) < ladder.rankOf(5), "below RX")
        assertTrue(ladder.rankOf(10) < ladder.rankOf(9), "below YELLOW")
        assertTrue(ladder.rankOf(10) < ladder.rankOf(8), "below TEAL")
        assertTrue(ladder.rankOf(10) < ladder.rankOf(1), "below BIDIR")
    }

    @Test
    fun `co-travel is never green, so the survey keeps probing those cells`() {
        assertFalse(Ladder.DEFAULT.isGreen(10), "CO_TRAVEL must not count as covered")
        // and the live server ladder agrees: green_set is still [1, 8]
        val served = Ladder.fromJson(
            name = "green_top",
            order = listOf(0, 10, 3, 2, 6, 7, 5, 9, 8, 1),
            greenSet = listOf(1, 8),
        )!!
        assertFalse(served.isGreen(10))
        assertEquals(1, served.rankOf(10))
    }

    @Test
    fun `a status 10 cell paints pink through the overlay`() {
        val cell = GridCell(cellX = 1, cellY = 1, status = 10, opacity = 0.4)
        val fill = Overlay.fill(cell, OverlayMode.STATUS)
        assertEquals(pink, fill.color)
    }
}
