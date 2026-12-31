// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-only
package org.wardriving.core.net

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Batch-enqueue differential (perf review 2026-11-25):
 * `enqueueRows(rows)` must leave the spool in the EXACT state that calling
 * `enqueueRow(row)` once per row leaves — same rows list, same order, same
 * latch — across randomized drives (latch transition mid-sequence included).
 * Plus the churn property itself: one batch = ONE save, no matter the size.
 */
class DotSyncSpoolBatchTest {

    private class Store {
        var rows: List<Map<String, Any?>> = emptyList()
        var latched = false
        var loads = 0
        var saves = 0
        fun spool() = DotSyncSpool(
            { loads++; rows },
            { rows = it; saves++ },
            { latched },
            { latched = it },
        )
    }

    private val srv = "http://srv-a"
    private val srvB = "http://srv-b"

    // ~17x13 cell space (i mod 17 / i mod 13 spacing per the existing suite's
    // distinct-bucket lattice rules) so long sequences FOLD hard past 400.
    private fun latOf(i: Int) = 42.900 + (i % 17) * 0.001
    private fun lonOf(i: Int) = -78.870 + (i % 13) * 0.001

    private val kinds = listOf(
        StatusPalette.Dots.GRAY, StatusPalette.Dots.CYAN, StatusPalette.Dots.PURPLE,
        StatusPalette.Dots.GREEN, StatusPalette.Dots.TEAL, StatusPalette.Dots.RED,
    )

    private fun rowAt(i: Int, dense: Boolean): Map<String, Any?> {
        val base = LinkedHashMap<String, Any?>(
            mapOf(
                "dot_id" to "d$i",
                "ts" to 1_000L + i,
                "lat" to latOf(i),
                "lon" to lonOf(i),
                "kind" to kinds[i % kinds.size],
                "count" to 1L,
                "first_ts" to 1_000L + i,
                "last_ts" to 1_000L + i,
            ),
        )
        if (i % 11 == 0) base["acked_ids"] = listOf("x$i", "y$i")
        if (dense) { base["lat"] = latOf(i % 5); base["lon"] = lonOf(i % 5) }
        return base
    }

    @Test
    fun batchEqualsSequentialAcrossRandomizedDrives() {
        val rnd = Random(20261125)
        val a = Store(); val b = Store()
        val sa = a.spool(); val sb = b.spool()
        var total = 0
        for (batchNo in 0 until 160) {
            val k = rnd.nextInt(0, 25)
            val rows = (0 until k).map { idx -> rowAt(batchNo * 25 + idx, dense = (batchNo * 25 + idx) % 7 == 0) }
            val target = if (batchNo % 9 == 5) srvB else srv
            for (r in rows) sa.enqueueRow(r, target)
            sb.enqueueRows(rows, target)
            total += k
            assertEquals(a.rows, b.rows, "spool diverged after batch $batchNo (rows=${a.rows.size} vs ${b.rows.size})")
            assertEquals(a.latched, b.latched, "latch diverged after batch $batchNo")
        }
        assertTrue(total > 1_500, "drive long enough to latch + fold heavily")
        assertTrue(a.latched && b.latched)
        assertTrue(b.rows.isNotEmpty())
        // churn property: batched saves are a small fraction of per-row saves
        assertTrue(b.saves < a.saves / 3,
            "batched path did ${b.saves} saves vs ${a.saves} sequential — churn not reduced")
    }

    @Test
    fun batchDoesExactlyOneSavePerPass() {
        val st = Store(); val s = st.spool()
        s.enqueueRows((0 until 20).map { rowAt(it, dense = false) }, srv)
        assertEquals(1, st.saves, "a 20-dot pass must rewrite the spool ONCE")
        assertEquals(20, st.rows.count { it["srv"] == srv })
    }

    @Test
    fun emptyBatchTouchesNothing() {
        val st = Store(); val s = st.spool()
        s.enqueueRows(emptyList(), srv)
        assertEquals(0, st.saves)
        assertEquals(0, st.loads)
    }

    @Test
    fun latchTransitionMatchesAcrossTheGateMidBatch() {
        // land exactly on the gate inside one batch: 399 rows, then a 5-batch
        val st = Store(); val s = st.spool()
        val st2 = Store(); val s2 = st2.spool()
        val warm = (0 until 399).map { rowAt(it, dense = false) }
        for (r in warm) s.enqueueRow(r, srv)
        s2.enqueueRows(warm, srv)
        val gate = (399 until 404).map { rowAt(it, dense = false) }
        for (r in gate) s.enqueueRow(r, srv)
        s2.enqueueRows(gate, srv)
        assertEquals(st.latched, st2.latched)
        assertEquals(st.rows, st2.rows, "fold at the latch boundary must be identical")
    }
}
