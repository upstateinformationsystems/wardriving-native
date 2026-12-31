// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Legend DISPLAY order contract (kanban t_ef511d76, 2026-11-19).
 *
 * The legend layout follows the RAINBOW spectrum — the DISPLAY axis — not the
 * server confirmation-ladder rank. The web legend pins the identical row order
 * in index.html (`tests/test_legend_rainbow.py` in the server repo); these two
 * tests are the other half of that pin.
 */
class StatusPaletteLegendTest {

    @Test
    fun `legend display order is rainbow spectrum`() {
        // red, yellow, green, teal, cyan, violet, magenta, achromatic tail + STD
        assertEquals(listOf(0, 9, 1, 8, 5, 6, 10, 3, 11), StatusPalette.LEGEND_DISPLAY)
    }

    @Test
    fun `legend display order is not the rank ladder order`() {
        // Display != rank — the two axes must never be conflated. Any of the
        // ladder's plausible orders (server /api/ladder low->high, or reversed
        // strongest-first) differs from the rainbow layout.
        val rankLowToHigh = Ladder.DEFAULT.order
        assertNotEquals(rankLowToHigh, StatusPalette.LEGEND_DISPLAY)
        assertNotEquals(rankLowToHigh.reversed(), StatusPalette.LEGEND_DISPLAY)
    }

    @Test
    fun `every displayed legend status has a default color and label`() {
        for (st in StatusPalette.LEGEND_DISPLAY) {
            // membership, not color!=FALLBACK: DEAD(3) is legitimately gray, the
            // same hex as FALLBACK.
            assertEquals(true, StatusPalette.DEFAULT.containsKey(st), "status $st missing from DEFAULT")
            val hex = StatusPalette.color(st)
            assertEquals(true, hex.startsWith("#") && hex.length == 7)
            assertNotEquals("", StatusPalette.label(st))
        }
    }

    @Test
    fun `status 11 STD is painted #9db4c0 in every palette`() {
        // t_1ea568ab: PWA PALETTES carry 11 in all five sets, same hex everywhere.
        for ((name, pal) in StatusPalette.PALETTES) {
            assertEquals("#9db4c0", pal[11], "palette $name missing STD")
            assertEquals("#9db4c0", StatusPalette.color(11, pal), "palette $name paints STD wrong")
        }
        assertEquals("#9db4c0", StatusPalette.color(11))
    }

    @Test
    fun `status 11 is not a ladder rung — fallback stays harmless`() {
        // STD is orthogonal to the dot ladder: absent from Ladder.DEFAULT.order,
        // rankOf falls back to 0 and isGreen(11) is false — never "proven".
        assertEquals(0, Ladder.DEFAULT.rankOf(11))
        assertEquals(false, Ladder.DEFAULT.isGreen(11))
        assertEquals(false, Ladder.DEFAULT.order.contains(11))
    }
}
