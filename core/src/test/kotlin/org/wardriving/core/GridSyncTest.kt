// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GridSyncTest {

    private val t0 = 1_000_000_000_000L

    @Test fun `missing cursor plans a full fetch`() {
        val s = GridSyncState()
        assertEquals(GridSyncState.Mode.FULL, s.plan(t0).mode)
    }

    @Test fun `corrupt restore falls back to full`() {
        assertEquals(GridSyncState.Mode.FULL, GridSyncState.restore("garbage").plan(t0).mode)
        assertEquals(GridSyncState.Mode.FULL, GridSyncState.restore(null).plan(t0).mode)
    }

    @Test fun `fresh cursor plans a delta with since and etag`() {
        val s = GridSyncState(cursorMs = t0, lastFullMs = t0, etag = "\"grid-1-abc\"")
        val p = s.plan(t0 + 10_000)
        assertEquals(GridSyncState.Mode.DELTA, p.mode)
        assertEquals(t0, p.sinceMs)
        assertEquals("\"grid-1-abc\"", p.ifNoneMatch)
    }

    @Test fun `backstop interval forces a full resync`() {
        val s = GridSyncState(cursorMs = t0, lastFullMs = t0)
        assertEquals(GridSyncState.Mode.DELTA, s.plan(t0 + GridSyncState.BACKSTOP_MS - 1).mode)
        assertEquals(GridSyncState.Mode.FULL, s.plan(t0 + GridSyncState.BACKSTOP_MS).mode)
    }

    @Test fun `stale cursor forces a full resync`() {
        val s = GridSyncState(cursorMs = t0, lastFullMs = t0)
        assertEquals(GridSyncState.Mode.FULL, s.plan(t0 + GridSyncState.STALE_MS + 1).mode)
    }

    @Test fun `delta success advances cursor to poll start, 304 does not`() {
        val s = GridSyncState(cursorMs = t0, lastFullMs = t0)
        s.onDeltaSuccess(t0 + 10_000, "\"grid-2-def\"")
        assertEquals(t0 + 10_000, s.cursorMs)
        assertEquals("\"grid-2-def\"", s.etag)
        s.onNotModified()
        assertEquals(t0 + 10_000, s.cursorMs) // unchanged
    }

    @Test fun `serialize round-trips through a restart`() {
        val s = GridSyncState(cursorMs = t0, lastFullMs = t0 - 5_000, etag = "\"grid-3-x\"")
        val back = GridSyncState.restore(s.serialize())
        assertEquals(t0, back.cursorMs)
        assertEquals(t0 - 5_000, back.lastFullMs)
        assertEquals("\"grid-3-x\"", back.etag)
        assertEquals(GridSyncState.Mode.DELTA, back.plan(t0 + 1_000).mode)
    }

    @Test fun `delta upsert merges without dropping untouched cells`() {
        val idx = GridIndex.of(mapOf(
            Cell(1, 1) to GridRow(green = false, provenTs = 0, rank = 1),
            Cell(2, 2) to GridRow(green = true, provenTs = 100, rank = 3),
        ))
        // Delta only mentions cell (1,1) — (2,2) must survive untouched.
        val changed = idx.upsert(mapOf(Cell(1, 1) to GridRow(green = true, provenTs = 200, rank = 2)))
        assertEquals(1, changed)
        assertEquals(GridRow(green = true, provenTs = 100, rank = 3), idx.get(Cell(2, 2)))
        assertEquals(2, idx.size())
    }

    @Test fun `delta upsert of identical rows is a no-op`() {
        val row = GridRow(green = true, provenTs = 100, rank = 3)
        val idx = GridIndex.of(mapOf(Cell(2, 2) to row))
        assertEquals(0, idx.upsert(mapOf(Cell(2, 2) to row)))
    }

    @Test fun `backstop full replaces and drops aged-out cells`() {
        // Cell (1,1) aged out of the server window; a full resync must drop it.
        val idx = GridIndex.of(mapOf(
            Cell(1, 1) to GridRow(green = false, provenTs = 0, rank = 1),
            Cell(2, 2) to GridRow(green = true, provenTs = 100, rank = 3),
        ))
        val changed = idx.apply(mapOf(Cell(2, 2) to GridRow(green = true, provenTs = 100, rank = 3)))
        assertTrue(changed >= 1)
        assertEquals(null, idx.get(Cell(1, 1)))
        assertEquals(1, idx.size())
    }

    @Test fun `decay without new dots is only corrected by the full backstop`() {
        // A cell goes stale (rank decays server-side) with NO new dots: a
        // delta poll returns nothing for it, so upsert leaves the stale row;
        // the full resync re-bases it. This is the design crux of t_4665d77a.
        val stale = GridRow(green = true, provenTs = 100, rank = 3)
        val idx = GridIndex.of(mapOf(Cell(1, 1) to stale))
        assertEquals(0, idx.upsert(emptyMap()))
        assertEquals(stale, idx.get(Cell(1, 1)))
        val decayed = GridRow(green = false, provenTs = 100, rank = 1)
        idx.apply(mapOf(Cell(1, 1) to decayed))
        assertEquals(decayed, idx.get(Cell(1, 1)))
    }
}
