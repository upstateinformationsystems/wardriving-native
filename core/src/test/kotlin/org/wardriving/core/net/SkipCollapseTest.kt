// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import org.wardriving.core.GridMath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Gregory's oldest-collapse skip rule (2026-11-25): skips paint at their own
 * spots; when a paint lands in a cell that already holds dots of the same kind,
 * the OLDER ones collapse into the newest — exactly ONE survivor per cell+kind,
 * at the newest position, skipCount = folded claims. A lone dot is never touched.
 */
class SkipCollapseTest {

    private val lat0 = 42.96
    private val lon0 = -78.77

    private fun cellOf(lat: Double, lon: Double) = GridMath.latLonToCell(lat, lon).toString()

    @Test
    fun loneSkipDotIsNeverTouched() {
        val d = SessionDots()
        val first = d.addSkip(lat0, lon0, DotKind.SKIP_OTHER, 1000L, cellOf(lat0, lon0))
        assertEquals(1, d.snapshot().size)
        assertEquals(1, first.skipCount)
        // A different-kind paint must not collapse the lone pink, and time alone
        // must not either (collapse only runs at paint time).
        d.addSkip(lat0, lon0, DotKind.COVERED, 2000L, cellOf(lat0, lon0))
        assertEquals(2, d.snapshot().size)
        assertEquals(1, d.snapshot().count { it.kind == DotKind.SKIP_OTHER })
        assertEquals(1, d.snapshot().first { it.kind == DotKind.SKIP_OTHER }.skipCount)
    }

    @Test
    fun thirtySameCellSkipsCollapseToOne() {
        val d = SessionDots()
        var last: SessionDot? = null
        repeat(30) { i ->
            // Same cell (tiny jitter well inside a 300 m cell), same kind.
            last = d.addSkip(lat0 + i * 1e-6, lon0, DotKind.SKIP_OTHER, 1000L + i, cellOf(lat0, lon0))
        }
        val all = d.snapshot()
        assertEquals(1, all.size, "30 paints in one cell leave exactly ONE dot")
        assertEquals(30, all[0].skipCount, "survivor folds every claim")
        assertEquals(last!!.lat, all[0].lat, "survivor sits at the NEWEST position")
        assertEquals(last!!.id, all[0].id)
    }

    @Test
    fun distinctKindsInSameCellStayApart() {
        val d = SessionDots()
        val cell = cellOf(lat0, lon0)
        repeat(5) { d.addSkip(lat0, lon0, DotKind.SKIP_OTHER, it.toLong(), cell) }
        repeat(3) { d.addSkip(lat0, lon0, DotKind.COVERED, 100L + it, cell) }
        repeat(2) { d.addSkip(lat0, lon0, DotKind.CONGESTED, 200L + it, cell) }
        val all = d.snapshot()
        assertEquals(3, all.size, "one survivor per cell+KIND")
        assertEquals(5, all.first { it.kind == DotKind.SKIP_OTHER }.skipCount)
        assertEquals(3, all.first { it.kind == DotKind.COVERED }.skipCount)
        assertEquals(2, all.first { it.kind == DotKind.CONGESTED }.skipCount)
    }

    @Test
    fun otherCellSkipsAreNeverCollapsed() {
        val d = SessionDots()
        // ~0.01 deg lat ~= 3,600 ft — a different 300 m (985 ft) cell.
        val a = d.addSkip(lat0, lon0, DotKind.SKIP_OTHER, 1L, cellOf(lat0, lon0))
        val b = d.addSkip(lat0 + 0.01, lon0, DotKind.SKIP_OTHER, 2L, cellOf(lat0 + 0.01, lon0))
        assertEquals(2, d.snapshot().size)
        assertEquals(1, a.skipCount)
        assertEquals(1, b.skipCount)
    }

    @Test
    fun nonSkipDotsAreNeverCollapsed() {
        val d = SessionDots()
        val cell = cellOf(lat0, lon0)
        d.add(lat0, lon0, DotKind.PENDING, 1L)
        d.add(lat0, lon0, DotKind.ACKED, 2L)
        d.addSkip(lat0, lon0, DotKind.SKIP_OTHER, 3L, cell)
        assertEquals(3, d.snapshot().size, "collapse only ever touches the same skip kind")
        assertTrue(d.snapshot().any { it.kind == DotKind.PENDING })
        assertTrue(d.snapshot().any { it.kind == DotKind.ACKED })
    }
}
