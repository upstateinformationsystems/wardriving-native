// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * t_95510b1d F2 — GridIndex incremental update: a grid poll that only moved
 * one cell must not rebuild the whole index, and an identical payload must
 * be a true no-op. Regression guard for the RadioBridge.updateGrid path.
 */
class GridIndexUpdateTest {

    private fun row(green: Boolean = false, ts: Long = 0L, rank: Int = 0) =
        GridRow(green = green, provenTs = ts, rank = rank)

    @Test
    fun `identical input is a no-op returning zero`() {
        val idx = GridIndex.of(mapOf(Cell(1, 2) to row(green = true, ts = 5L, rank = 3)))
        assertEquals(0, idx.apply(mapOf(Cell(1, 2) to row(green = true, ts = 5L, rank = 3))))
        assertEquals(1, idx.size())
    }

    @Test
    fun `single-cell change reports exactly one change and updates the value`() {
        val idx = GridIndex.of(
            mapOf(Cell(1, 2) to row(ts = 5L), Cell(3, 4) to row(ts = 6L)),
        )
        val changed = idx.apply(
            mapOf(Cell(1, 2) to row(ts = 7L), Cell(3, 4) to row(ts = 6L)),
        )
        assertEquals(1, changed)
        assertEquals(7L, idx.get(Cell(1, 2))?.provenTs)
        assertEquals(6L, idx.get(Cell(3, 4))?.provenTs)
    }

    @Test
    fun `added and removed cells each count as changes`() {
        val idx = GridIndex.of(mapOf(Cell(1, 1) to row(), Cell(2, 2) to row()))
        val changed = idx.apply(mapOf(Cell(1, 1) to row(), Cell(9, 9) to row()))
        assertEquals(2, changed) // (2,2) removed, (9,9) added
        assertNull(idx.get(Cell(2, 2)))
        assertEquals(2, idx.size())
    }

    @Test
    fun `applying to an empty index adopts all rows`() {
        val idx = GridIndex.of(emptyMap())
        assertEquals(3, idx.apply(mapOf(Cell(0, 0) to row(), Cell(1, 0) to row(), Cell(2, 0) to row())))
        assertEquals(3, idx.size())
    }
}
