// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Parity tests for the server/net models ported from the web client:
 *  - GridCell: green = BIDIR(1) | RX(5); polygon corners (server SW preferred).
 *  - PendingReports: 500-cap drop-oldest; 401/429/5xx kept, 400 dropped.
 *  - SessionDots: gray → ack/heard promotion, timeout → DROP, bounded.
 */
class NetCoreTest {

    // ── GridCell ────────────────────────────────────────────────────────────

    @Test
    fun `green rule is BIDIR or TEAL - exactly like the shipping web client`() {
        // Live /api/ladder serves green_set:[1,8] (green_top). RX(5, cyan) is NOT
        // proven — the client keeps probing those cells.
        assertTrue(GridCell(0, 0, status = 1).isGreen)    // BIDIR
        assertTrue(GridCell(0, 0, status = 8).isGreen)    // TEAL (observer)
        assertFalse(GridCell(0, 0, status = 5).isGreen)   // RX — not proven any more
        assertFalse(GridCell(0, 0, status = 0).isGreen)   // DROP
        assertFalse(GridCell(0, 0, status = 2).isGreen)   // TX
        assertFalse(GridCell(0, 0, status = 3).isGreen)   // DISC
    }

    @Test
    fun `ladder parses the served payload and ranks statuses`() {
        val l = Ladder.fromJson("green_top", listOf(0, 10, 3, 2, 6, 7, 5, 9, 8, 1), listOf(1, 8))!!
        assertEquals("green_top", l.name)
        assertTrue(l.isGreen(1))
        assertTrue(l.isGreen(8))
        assertFalse(l.isGreen(5))
        // rank == index in the served order list [0,10,3,2,6,7,5,9,8,1]:
        // DROP 0 < CO_TRAVEL 10 < DISC 3 < TX 2 < DEAD 6 < TRACE 7 < RX 5 < YELLOW 9 < TEAL 8 < BIDIR 1
        assertEquals(0, l.rankOf(0))
        assertEquals(1, l.rankOf(10))  // CO_TRAVEL sits just above DROP (skip-like)
        assertEquals(2, l.rankOf(3))
        assertEquals(6, l.rankOf(5))
        assertTrue(l.rankOf(1) > l.rankOf(8))
        assertTrue(l.rankOf(8) > l.rankOf(5))
    }

    @Test
    fun `ladder rejects a bad payload instead of falling back to defaults`() {
        // Rejection (null) is the contract: callers keep the last-good ladder.
        assertNull(Ladder.fromJson(null, null, null))
        assertNull(Ladder.fromJson("x", emptyList(), listOf(1)))
        assertNull(Ladder.fromJson("x", listOf(0, 1), null))
        assertEquals(setOf(1, 8), Ladder.DEFAULT.greenSet)
    }

    @Test
    fun `polygon uses server SW corner when present`() {
        val c = GridCell(cellX = 10, cellY = 20, status = 1, cellSize = 300.0, swLat = 43.0, swLon = -78.0)
        val ring = c.polygonRing()
        assertEquals(5, ring.size)
        assertEquals(-78.0 to 43.0, ring.first())
        assertEquals(ring.first(), ring.last())            // closed ring
        val (lon2, lat2) = ring[2]                          // NE corner
        assertTrue(lon2 > -78.0 && lat2 > 43.0)
    }

    @Test
    fun `polygon falls back to projection at ref lat 43 when server corner absent`() {
        val c = GridCell(cellX = 0, cellY = 0, status = 5, cellSize = 300.0)
        val (lon, lat) = c.polygonRing().first()
        assertEquals(0.0, lon, 1e-9)
        assertEquals(0.0, lat, 1e-9)
        // one cell east ≈ 300 m / (m per deg lon at 43°)
        val dLon = c.polygonRing()[1].first - lon
        val expect = 300.0 / ((Math.PI * GridCell.EARTH_R) / 180.0 * Math.cos(Math.toRadians(43.0)))
        assertEquals(expect, dLon, 1e-9)
    }

    @Test
    fun `fromMap reads the server grid row shape`() {
        val row = mapOf(
            "cell_x" to 12, "cell_y" to -3, "status" to 5, "sample_count" to 4,
            "quality" to 2, "last_ts" to 1_700_000_000_000L, "cell_size" to 300.0,
            "max_rssi" to -88.5, "sw_lat" to 43.1, "sw_lon" to -78.2,
        )
        val c = assertNotNull(GridCell.fromMap(row))
        assertEquals(12, c.cellX)
        assertEquals(-3, c.cellY)
        assertFalse(c.isGreen)   // status 5 (RX/cyan) is NOT proven under green_top
        assertEquals(4, c.sampleCount)
        assertEquals(-88.5, c.maxRssi)
    }

    // ── PendingReports ──────────────────────────────────────────────────────

    @Test
    fun `enqueue drops oldest beyond the 500 cap`() {
        var store = listOf<Map<String, Any?>>()
        val q = PendingReports(load = { store }, save = { store = it })
        repeat(505) { q.enqueue(mapOf("lat" to it.toDouble()), nowMs = it.toLong()) }
        assertEquals(500, store.size)
        assertEquals(5.0, store.first()["lat"])     // first five evicted
    }

    @Test
    fun `flush keeps retryable statuses and drops consumed or poisoned ones`() = runBlocking {
        var store: List<Map<String, Any?>> = listOf(
            mapOf<String, Any?>("id" to "ok"),
            mapOf<String, Any?>("id" to "auth"),        // 401 → keep
            mapOf<String, Any?>("id" to "ratelimited"), // 429 → keep
            mapOf<String, Any?>("id" to "server"),      // 500 → keep
            mapOf<String, Any?>("id" to "bad"),         // 400 → drop
            mapOf<String, Any?>("id" to "net"),         // network → keep
        )
        val q = PendingReports(load = { store }, save = { store = it })
        val outcome = q.flush { item ->
            when (item["id"]) {
                "ok" -> PendingReports.SendResult.OK
                "auth", "ratelimited", "server", "net" -> PendingReports.SendResult.RETRY
                else -> PendingReports.SendResult.PERMANENT
            }
        }
        assertEquals(1, outcome.sent)
        assertEquals(1, outcome.dropped)
        assertEquals(4, outcome.kept.size)
        assertEquals(setOf("auth", "ratelimited", "server", "net"), outcome.kept.map { it["id"] }.toSet())
    }

    @Test
    fun `status classification matches the web client`() {
        assertEquals(PendingReports.SendResult.RETRY, PendingReports.classify(0, networkFailed = true))
        assertEquals(PendingReports.SendResult.OK, PendingReports.classify(200, false))
        assertEquals(PendingReports.SendResult.PERMANENT, PendingReports.classify(400, false))
        assertEquals(PendingReports.SendResult.RETRY, PendingReports.classify(401, false))
        assertEquals(PendingReports.SendResult.RETRY, PendingReports.classify(429, false))
        assertEquals(PendingReports.SendResult.RETRY, PendingReports.classify(503, false))
    }

    // ── SessionDots ─────────────────────────────────────────────────────────

    @Test
    fun `pending dot promotes to acked, then heard uses the next pending`() {
        val d = SessionDots()
        d.add(43.0, -78.0, DotKind.PENDING, ts = 1000)
        d.add(43.1, -78.1, DotKind.PENDING, ts = 2000)
        assertEquals(DotKind.ACKED, d.promoteLatestPending(DotKind.ACKED)?.kind)
        // latest promoted; the older pending remains and can go heard
        assertEquals(DotKind.HEARD, d.promoteLatestPending(DotKind.HEARD)?.kind)
        assertEquals(0, d.snapshot().count { it.kind == DotKind.PENDING })
    }

    @Test
    fun `markAcked greens the EXACT dot for a packet id, not the newest pending`() {
        val d = SessionDots()
        d.add(43.0, -78.0, DotKind.PENDING, ts = 1000, pktId = 111)
        d.add(43.1, -78.1, DotKind.PENDING, ts = 2000, pktId = 222)
        // the ACK for the OLDER ping arrives last — "newest pending" would be wrong
        val acked = d.markAcked(111)
        assertEquals(DotKind.ACKED, acked?.kind)
        assertEquals(43.0, acked?.lat)
        assertEquals(DotKind.PENDING, d.snapshot().first { it.pktId == 222 }.kind)
    }

    @Test
    fun `markAcked returns null for an unknown or already promoted packet id`() {
        val d = SessionDots()
        d.add(1.0, 1.0, DotKind.PENDING, 1, pktId = 7)
        assertNull(d.markAcked(8))
        assertEquals(DotKind.ACKED, d.markAcked(7)?.kind)
        // promoting twice is harmless but reports no change target
        assertEquals(DotKind.ACKED, d.markAcked(7)?.kind)
    }

    @Test
    fun `dots without a packet id keep the old promotion behaviour`() {
        val d = SessionDots()
        d.add(1.0, 1.0, DotKind.PENDING, 1)
        assertNull(d.markAcked(5))
        assertEquals(DotKind.ACKED, d.promoteLatestPending(DotKind.ACKED)?.kind)
    }

    @Test
    fun `expirePending turns stale pending dots into DROP and leaves fresh ones`() {
        val d = SessionDots()
        d.add(1.0, 1.0, DotKind.PENDING, ts = 0)
        d.add(2.0, 2.0, DotKind.PENDING, ts = 100_000)
        // Web parity: returns the expired dots so the caller can file the
        // poll-timeout report at the DOT's own position.
        val expired = d.expirePending(nowMs = 100_000, maxAgeMs = 90_000)
        assertEquals(1, expired.size)
        assertEquals(1.0, expired.single().lat)
        assertEquals(1, d.snapshot().count { it.kind == DotKind.DROP })
        assertEquals(1, d.snapshot().count { it.kind == DotKind.PENDING })
    }

    @Test
    fun `dot list is bounded`() {
        val d = SessionDots(cap = 10)
        repeat(25) { d.add(0.0, 0.0, DotKind.PENDING, it.toLong()) }
        assertEquals(10, d.size())
    }

    @Test
    fun `promoteOldestPending drains in FIFO order`() {
        val d = SessionDots()
        d.add(1.0, 1.0, DotKind.PENDING, 1)
        d.add(2.0, 2.0, DotKind.PENDING, 2)
        val first = d.promoteOldestPending(DotKind.DROP)
        assertEquals(1.0, first?.lat)
        val second = d.promoteOldestPending(DotKind.DROP)
        assertEquals(2.0, second?.lat)
    }
}