// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import org.wardriving.core.LadderOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * "No breaking-change experiences": the server ships first and the native app must
 * never break when it does. Status 10 (CO_TRAVEL) proved the risk — a status the
 * client didn't know. These tests pin the forward-compatibility contract:
 *
 *  - an unknown/future status still renders (fallback gray) and is never dropped,
 *  - unknown JSON fields are ignored rather than fatal,
 *  - a cell missing its coordinates is skipped, not crashed on,
 *  - a ladder that ranks a status we don't know still ranks the ones we do.
 */
class ServerResilienceTest {

    @Test
    fun `a future status still renders instead of vanishing`() {
        // 11 is no longer "future" — STD (#9db4c0) since t_1ea568ab — so use
        // an unassigned status (12) for the unknown-status fallback case.
        val cell = GridCell.fromMap(mapOf("cell_x" to 1, "cell_y" to 2, "status" to 12))
        assertNotNull(cell)
        assertEquals(12, cell.status)
        assertEquals(StatusPalette.FALLBACK, Overlay.fill(cell, OverlayMode.STATUS).color)
    }

    @Test
    fun `unknown payload fields are ignored`() {
        val cell = GridCell.fromMap(
            mapOf("cell_x" to 1, "cell_y" to 2, "status" to 5, "brand_new_server_field" to "whatever"),
        )
        assertNotNull(cell)
        assertEquals(5, cell.status)
    }

    @Test
    fun `a cell without coordinates is skipped, not fatal`() {
        assertNull(GridCell.fromMap(mapOf("status" to 5)))
    }

    @Test
    fun `a cell with no status defaults to DROP rather than throwing`() {
        val cell = GridCell.fromMap(mapOf("cell_x" to 3, "cell_y" to 4))
        assertNotNull(cell)
        assertEquals(0, cell.status)
    }

    @Test
    fun `a ladder ranking an unknown status still ranks the known ones`() {
        // LadderOrder.rankOf falls back to 0 for a status not in the order.
        val l = LadderOrder("future_top", listOf(0, 11, 10, 5, 8, 1), setOf(1, 8))
        assertEquals(1, l.rankOf(11))
        assertEquals(2, l.rankOf(10))
        assertFalse(l.isGreen(11), "an unknown rung must never be treated as proven")
        assertFalse(l.isGreen(10))
    }

    @Test
    fun `ladder parse rejects an out-of-range status instead of ranking it`() {
        // Ladder.parse strengthening (policy §4): statuses are 0..10.
        assertNull(Ladder.fromJson("future_top", listOf(0, 11, 10, 5, 8, 1), listOf(1, 8)))
    }
}
