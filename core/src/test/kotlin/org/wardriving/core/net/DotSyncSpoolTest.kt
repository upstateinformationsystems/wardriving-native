// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * DotSyncSpool contract — the Kotlin mirror of the Swift harness
 * (scripts/dotsync_spool_harness.swift, ALL_PASS 2026-11-25) and the iOS
 * on-device proof (dots sync: sent=43 acked=43 pending=0 against PROD).
 *
 * Cell size here is 1e-4 degrees (iOS parity), so test positions must sit
 * FURTHER apart than 0.0001 to land in different cells — a wider helper
 * spacing than the naive "next bucket".
 */
class DotSyncSpoolTest {

    private class Store {
        var rows: List<Map<String, Any?>> = emptyList()
        var latched = false
        fun spool() = DotSyncSpool({ rows }, { rows = it }, { latched }, { latched = it })
    }

    // test position blocks in DISTINCT 1e-4° cell ranges (i,j start >=10 so
    // blocks never straddle each other regardless of float rounding)
    private fun latOf(i: Int, j: Int) = (10 + i) * 0.001 + j * 0.00011
    private fun lonOf(i: Int, j: Int) = (10 + j) * 0.001 + i * 0.00011

    // dense chain, distinct i -> distinct 1e-4° cells, and EXACT in binary FP
    // (i × 0.001 is representable without ×1e4 half-boundary artifacts, which
    // truncation-lattice tests must avoid: 42.9 + 5×0.00011 lands a hair below
    // 4290055 and truncates a bucket lower).
    private fun lat(i: Int) = 42.900 + i * 0.001
    private fun lon(i: Int) = -78.870 + i * 0.001

    /** Wire dot_id as the SPOOL builds it (trunc4-quantized — lat(5) raw is
     *  NOT the spool's stored coordinate, so never build ids from raw). */
    private fun dotId(latV: Double, lonV: Double, kindHex: String): String {
        val e4 = bucketOf
        return "c${e4(latV)}_x${e4(lonV)}_${kindHex.removePrefix("#")}"
    }

    private fun sameCell(m: Map<String, Any?>, latV: Double, lonV: Double): Boolean {
        val e4 = bucketOf
        return e4((m["lat"] as Number).toDouble()) == e4(latV) &&
            e4((m["lon"] as Number).toDouble()) == e4(lonV)
    }

    /** Bucket of an EXACT lattice coordinate (see lat(i) — k×0.001 keeps v*1e4
     *  artifact-free), matching the spool's toLong() truncation semantics. */
    private val bucketOf: (Double) -> Long = { v -> (v * 1e4).toLong() }

    @Test fun underGateKeepsAllRows() {
        val s = Store()
        val spool = s.spool()
        repeat(3) { spool.enqueue(lat(it), lon(it), StatusPalette.Dots.CYAN, 100L + it, "srv") }
        assertEquals(3, spool.size())
        assertEquals(3, spool.pending("srv"))
        assertEquals(0, spool.pending("other"))
    }

    @Test fun foldAt401AndLatch() {
        val s = Store()
        val spool = s.spool()
        repeat(401) { spool.enqueue(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.CYAN, 100L + it, "srv") }
        // same cell+kind every time -> dot_id identical -> coalesce merges to ONE row
        assertEquals(1, spool.size(), "same cell+kind folds to one row")
        val head = spool.all().single()
        assertEquals(401L, (head["count"] as Number).toLong(), "counts merged")
        val ids = (head["acked_ids"] as List<*>).map { it as String }
        assertEquals(listOf(dotId(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.CYAN)), ids,
            "stable dot_id -> one ack id")
        // latch: after crossing the gate every later enqueue re-folds
        spool.enqueue(latOf(1, 1), lonOf(1, 1), StatusPalette.Dots.CYAN, 900L, "srv")
        spool.enqueue(latOf(2, 2), lonOf(2, 2), StatusPalette.Dots.CYAN, 901L, "srv")
        assertEquals(3, spool.size())
        spool.enqueue(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.CYAN, 902L, "srv")
        assertEquals(3, spool.size(), "latched: new same-cell dots re-fold, queue stays folded")
        val head2 = spool.all().first { sameCell(it, latOf(0, 0), lonOf(0, 0)) }
        assertEquals(402L, (head2["count"] as Number).toLong(), "re-fold merges the count")
    }

    @Test fun foldByCellKindMergeKeepsSpans() {
        val s = Store()
        val spool = s.spool()
        // 400 distinct cells (spool-wide folding is a no-op for distinct cells);
        // the latch then crosses via a REVISIT of cell 0 (same dot_id -> count
        // merge, never a new row — rows never merge across cells)
        repeat(400) { i -> spool.enqueue(lat(i), lon(i), StatusPalette.Dots.CYAN, 1_000L + i, "srv") }
        assertEquals(400, spool.size())
        spool.enqueue(lat(0), lon(0), StatusPalette.Dots.CYAN, 1_400L, "srv")   // -> 401, latch (cell 0)
        assertEquals(400, spool.size(), "re-visit merges into cell 0 (dot_id stable)")
        // latch is set; now a re-visit of cell #5 with a HIGHER tier merges under
        // the head's identity but rides the higher tier
        spool.enqueue(lat(5), lon(5), StatusPalette.Dots.GREEN, 9_000L, "srv")
        val cellA = spool.all().first { sameCell(it, lat(5), lon(5)) }
        assertEquals(2L, (cellA["count"] as Number).toLong())
        assertEquals(1_005L, (cellA["first_ts"] as Number).toLong(), "span keeps first sighting")
        assertEquals(9_000L, (cellA["last_ts"] as Number).toLong())
        assertEquals(StatusPalette.Dots.GREEN, cellA["kind"], "higher tier rides the head")
        val ids = (cellA["acked_ids"] as List<*>).map { it as String }.toSet()
        assertEquals(setOf(
            dotId(lat(5), lon(5), StatusPalette.Dots.CYAN),
            dotId(lat(5), lon(5), StatusPalette.Dots.GREEN)), ids,
            "acked_ids keeps BOTH rung ids across the fold pass")
    }

    @Test fun ackedIdsSurviveFoldPasses() {
        val s = Store()
        val spool = s.spool()
        // two kinds in the SAME cell: two different dot_ids, one cell
        spool.enqueue(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.CYAN, 1L, "srv")    // dot A
        spool.enqueue(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.PURPLE, 2L, "srv")  // dot B
        // below gate, no latch -> two rows (distinct dot_ids, same cell, no fold yet)
        assertEquals(2, spool.size())
        // cross the gate with a fold that merges a DIFFERENT cell (cell 500);
        // the cell-0 rows pass through the pass untouched, each keeping its own id
        repeat(398) { i -> spool.enqueue(latOf(50 + i / 20, i % 20), lonOf(50 + i / 20, i % 20),
            StatusPalette.Dots.CYAN, 10L + i, "srv") }
        spool.enqueue(latOf(99, 99), lonOf(99, 99), StatusPalette.Dots.CYAN, 5L, "srv")   // -> 400
        spool.enqueue(latOf(99, 99), lonOf(99, 99), StatusPalette.Dots.CYAN, 6L, "srv")   // -> 401, latch + folds
        // cell 500's two rows folded into one; cell 0 rows untouched
        val c500 = spool.all().first { sameCell(it, latOf(99, 99), lonOf(99, 99)) }
        assertEquals(2L, (c500["count"] as Number).toLong())
        // now a fold that touches the cell-0 pair: a higher rung of cell 0
        spool.enqueue(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.GREEN, 7L, "srv")
        val head = spool.all().first { sameCell(it, latOf(0, 0), lonOf(0, 0)) }
        val ids = (head["acked_ids"] as List<*>).map { it as String }.toSet()
        assertEquals(setOf(
            dotId(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.CYAN),
            dotId(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.PURPLE),
            dotId(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.GREEN)), ids,
            "acked_ids carries every dot ever folded across passes")
        assertEquals(StatusPalette.Dots.GREEN, head["kind"], "highest tier rides the head kind")
    }

    @Test fun partialAckKeepsRowFullAckTrims() {
        val s = Store()
        val spool = s.spool()
        spool.enqueue(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.CYAN, 1L, "srv")
        spool.enqueue(latOf(0, 0), lonOf(0, 0), StatusPalette.Dots.PURPLE, 2L, "srv")
        // latch via distinct cells (folding never touches the two-cell row)
        repeat(401) { i -> spool.enqueue(latOf(100 + i / 20, i % 20), lonOf(100 + i / 20, i % 20),
            StatusPalette.Dots.CYAN, 10L + i, "srv") }
        val head = spool.all().first { sameCell(it, latOf(0, 0), lonOf(0, 0)) }
        val ids = (head["acked_ids"] as List<*>).map { it as String }
        assertEquals(2, ids.size)
        // ack only one of the two ids -> row survives (trim frontier = ALL ids)
        assertEquals(0, spool.markAcked(setOf(ids.first()), "srv"))
        assertEquals(402, spool.size(), "partial ack keeps the folded row")
        // ack every id -> trimmed
        assertEquals(1, spool.markAcked(ids.toSet(), "srv"))
        assertEquals(401, spool.size())
    }

    @Test fun capEvictsOldest() {
        val s = Store()
        val spool = s.spool()
        // feed with the latch pre-set so each enqueue also folds — distinct
        // cells still keep one row each; cap trims the front
        repeat(DotSyncSpool.CAP + 10) { i ->
            spool.enqueue(latOf(10 + i / 20, i % 20), lonOf(10 + i / 20, i % 20),
                StatusPalette.Dots.CYAN, 1_000L + i, "srv")
        }
        assertEquals(DotSyncSpool.CAP, spool.size())
        // FIFO order kept: the OLDEST (block (10,0) cell) was evicted
        val first = spool.all().first()
        assertTrue(!sameCell(first, latOf(10, 0), lonOf(10, 0)), "oldest row evicted first")
    }

    @Test fun srvPartitionIsUntouchable() {
        val s = Store()
        val spool = s.spool()
        repeat(5) { spool.enqueue(latOf(1, it), lonOf(1, it), StatusPalette.Dots.CYAN, 1L + it, "prod") }
        repeat(4) { spool.enqueue(latOf(2, it), lonOf(2, it), StatusPalette.Dots.CYAN, 2L + it, "dev") }
        assertEquals(9, spool.size())
        // flush batch only sees prod
        val (session, rows) = spool.batch("prod", limit = 200)
        assertEquals(null, session)
        assertEquals(5, rows.size)
        // a prod fold pass never folds dev rows, ack trim never touches them
        val acked = (0 until 5).map { dotId(latOf(1, it), lonOf(1, it), StatusPalette.Dots.CYAN) }.toSet()
        assertEquals(5, spool.markAcked(acked, "prod"))
        assertEquals(4, spool.size(), "dev rows untouched")
        assertEquals(0, spool.pending("prod"))
        assertEquals(4, spool.pending("dev"))
    }

    @Test fun batchEmitsFoldedDotIdsAndDropsRoutingKey() {
        val s = Store()
        val spool = s.spool()
        // 400 distinct cells + a latch-revisit, then the SECOND RUNG of a cell
        // inside the batch's 200-row window (cell 205 — revisits keep the cell
        // identical; lat(i)/lon(i) move together, so the pair must be the same
        // (lat,lon) pair, only the KIND differs). The latched fold merges the
        // pair into a dot_ids row that batch must emit.
        repeat(400) { i -> spool.enqueue(lat(i), lon(i), StatusPalette.Dots.CYAN, 1_000L + i, "srv") }
        spool.enqueue(lat(0), lon(0), StatusPalette.Dots.CYAN, 1_400L, "srv")     // -> 401, latch
        spool.enqueue(lat(205), lon(205), StatusPalette.Dots.PURPLE, 900L, "srv") // rung 2 same cell -> folds
        val (session, rows) = spool.batch("srv", limit = 200)
        val pair = rows.first { sameCell(it, lat(205), lon(205)) }
        @Suppress("UNCHECKED_CAST")
        val dotIds = pair["dot_ids"] as List<String>
        assertEquals(setOf(
            dotId(lat(205), lon(205), StatusPalette.Dots.CYAN),
            dotId(lat(205), lon(205), StatusPalette.Dots.PURPLE)), dotIds.toSet(),
            "folded rows carry dot_ids[] so the server acks every id")
        assertEquals(null, pair["srv"], "no routing key on the wire")
        assertEquals(null, session)
    }

    @Test fun batchEmitsPktIdJoinKey() {
        // DOT-ONLY (Gregory 2026-12-07): the mesh packet id is THE join key the
        // server grades a dot by (exact pkt_id match against a retained hearing).
        // A spooled row carrying pkt_id must ship it on the wire; a row without
        // one (guid-registration) must NOT carry the key at all.
        val s = Store()
        val spool = s.spool()
        spool.enqueueRow(
            mapOf("dot_id" to "p407725812", "ts" to 1_000L, "lat" to lat(1), "lon" to lon(1),
                  "kind" to StatusPalette.Dots.GREEN, "count" to 1L,
                  "first_ts" to 1_000L, "last_ts" to 1_000L, "pkt_id" to 407725812L),
            "srv")
        spool.enqueueRow(
            mapOf("dot_id" to "guid:abc", "ts" to 1_001L, "lat" to lat(2), "lon" to lon(2),
                  "kind" to "guid", "count" to 1L,
                  "first_ts" to 1_001L, "last_ts" to 1_001L),
            "srv")
        val (_, rows) = spool.batch("srv", limit = 200)
        val withPkt = rows.first { it["dot_id"] == "p407725812" }
        val guid = rows.first { it["dot_id"] == "guid:abc" }
        assertEquals(407725812L, withPkt["pkt_id"],
            "the join key must ride the wire or the dot can never be graded green")
        assertEquals(false, guid.containsKey("pkt_id"),
            "a dot with no packet (guid row) must not carry the pkt_id key")
    }

    @Test fun foldKeepsWinningIdentityPktId() {
        // DOT-ONLY (2026-12-07): when a higher-tier sighting of the same cell
        // wins the fold identity (kind + dot_id), the winning row's pkt_id must
        // ride too — the server grades by pkt_id, so the folded row's join key
        // has to match the sighting whose kind now represents the cell. Driven
        // through coalesce() directly (deterministic, no cap churn).
        val s = Store()
        val spool = s.spool()
        val cell0 = mapOf("lat" to lat(0), "lon" to lon(0), "srv" to "srv")
        val lowTier = cell0 + mapOf(
            "dot_id" to "p111", "ts" to 1_000L, "kind" to StatusPalette.Dots.CYAN,
            "count" to 1L, "first_ts" to 1_000L, "last_ts" to 1_000L, "pkt_id" to 111L)
        val highTier = cell0 + mapOf(
            "dot_id" to "p222", "ts" to 1_500L, "kind" to StatusPalette.Dots.GREEN,
            "count" to 1L, "first_ts" to 1_500L, "last_ts" to 1_500L, "pkt_id" to 222L)
        // low tier registers first (head), higher tier folds in and wins identity
        val folded = spool.coalesce(listOf(lowTier, highTier), "srv")
        assertEquals(1, folded.size, "same cell folds to one row")
        val head = folded[0]
        assertEquals(StatusPalette.Dots.GREEN, head["kind"], "higher tier rides the head")
        assertEquals("p222", head["dot_id"], "winning identity's dot_id rides")
        assertEquals(222L, head["pkt_id"], "winning identity's pkt_id must ride the fold")
        // and the wire batch carries it through
        s.rows = folded
        val (_, rows) = spool.batch("srv", limit = 200)
        assertEquals(222L, rows.first()["pkt_id"], "pkt_id survives onto the wire")
    }
}
