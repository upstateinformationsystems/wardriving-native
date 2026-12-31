// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Session-dot co-travel promotion — the pink marker is the SESSION dot itself. */
class SessionDotsCoTravelTest {

    @Test
    fun `server co-travel pkt promotes the matching session dot to pink`() {
        val dots = SessionDots()
        dots.add(43.0, -79.0, DotKind.PENDING, 1000L, pktId = 42)
        dots.add(43.1, -79.1, DotKind.ACKED, 2000L, pktId = 43)
        // server serves UNSIGNED pkt_ids; dot pktId is the signed Int
        val n = dots.promoteToCoTravel(setOf(NodeIds.unsigned(42)))
        assertEquals(1, n)
        val snap = dots.snapshot()
        assertEquals(DotKind.COTRAVEL, snap[0].kind, "matching dot becomes pink")
        assertEquals(StatusPalette.Dots.PINK, snap[0].kind.color)
        assertEquals(DotKind.ACKED, snap[1].kind, "non-matching dot untouched")
    }

    @Test
    fun `unsigned signed mismatch does not promote`() {
        val dots = SessionDots()
        dots.add(43.0, -79.0, DotKind.HEARD, 1000L, pktId = -161331364) // 4133635932 unsigned
        // server reports the UNSIGNED value — must match
        val n = dots.promoteToCoTravel(setOf(NodeIds.unsigned(-161331364)))
        assertEquals(1, n)
        assertEquals(DotKind.COTRAVEL, dots.snapshot()[0].kind)
    }

    @Test
    fun `empty server list changes nothing`() {
        val dots = SessionDots()
        dots.add(43.0, -79.0, DotKind.PENDING, 1000L, pktId = 42)
        assertEquals(0, dots.promoteToCoTravel(emptySet()))
        assertEquals(DotKind.PENDING, dots.snapshot()[0].kind)
    }

    @Test
    fun `already-pink dot is not double counted`() {
        val dots = SessionDots()
        dots.add(43.0, -79.0, DotKind.COTRAVEL, 1000L, pktId = 42)
        assertEquals(0, dots.promoteToCoTravel(setOf(42L)))
        assertEquals(1, dots.snapshot().count { it.kind == DotKind.COTRAVEL })
    }

    @Test
    fun `grid cell parses co_travel_pkts unsigned`() {
        val c = GridCell.fromMap(mapOf(
            "cell_x" to 1, "cell_y" to 2, "status" to 10,
            "sample_count" to 0, "co_travel_dots" to 2,
            "co_travel_pkts" to listOf(42L, 4133635932L),
        ))
        assertTrue(c != null)
        assertEquals(listOf(42L, 4133635932L), c!!.coTravelPkts)
        assertTrue(c.isCoTravelOnly)
    }

    @Test
    fun `grid cell without co_travel_pkts is empty list`() {
        val c = GridCell.fromMap(mapOf("cell_x" to 1, "cell_y" to 2, "status" to 1))
        assertTrue(c != null)
        assertTrue(c!!.coTravelPkts.isEmpty())
    }

    @Test
    fun `cell-based promotion pinks every session dot inside a co-travel cell`() {
        val dots = SessionDots()
        val cell = GridCell.fromMap(mapOf(
            "cell_x" to 0, "cell_y" to 0, "status" to 10,
            "sample_count" to 0, "co_travel_dots" to 2, "co_travel_pkts" to emptyList<Long>(),
        ))!!.copy(swLat = 42.7848, swLon = -78.82175, cellSize = 300.0)
        // 300 m spans ~0.0027° lat / ~0.0039° lon from the SW corner
        val inside1 = 42.7848 to -78.82075            // just NE of the SW corner
        val inside2 = 42.7858 to -78.81975
        dots.add(inside1.first, inside1.second, DotKind.PENDING, 1000L)
        dots.add(inside2.first, inside2.second, DotKind.ACKED, 2000L)
        dots.add(43.2848, -77.02175, DotKind.PENDING, 3000L)                  // far away
        val n = dots.promoteToCoTravelInCells(listOf(cell))
        assertEquals(2, n, "both dots inside the flagged cell go pink")
        val snap = dots.snapshot()
        assertEquals(DotKind.COTRAVEL, snap[0].kind)
        assertEquals(DotKind.COTRAVEL, snap[1].kind)
        assertEquals(DotKind.PENDING, snap[2].kind, "far dot untouched")
    }

    @Test
    fun `cell-based promotion requires a co-travel cell`() {
        val dots = SessionDots()
        dots.add(42.8248, -78.72175, DotKind.PENDING, 1000L)
        val plain = GridCell.fromMap(mapOf("cell_x" to 1, "cell_y" to 2, "status" to 5))!!
        assertEquals(0, dots.promoteToCoTravelInCells(listOf(plain)))
        assertEquals(DotKind.PENDING, dots.snapshot()[0].kind)
    }
}

    // ── observer-tier promotion (user model 2026-10-28) ─────────────────────

    @Test
    fun `server obs teal pkt promotes the matching session dot to teal`() {
        val dots = SessionDots()
        dots.add(43.0, -79.0, DotKind.HEARD, 1000L, pktId = 42)
        val n = dots.promoteToObserved(tealPkts = setOf(42L), yellowPkts = emptySet())
        assertEquals(1, n)
        val snap = dots.snapshot()
        assertEquals(DotKind.OBS_TEAL, snap[0].kind)
        assertEquals(StatusPalette.Dots.TEAL, snap[0].kind.color)
    }

    @Test
    fun `server obs yellow pkt promotes the matching session dot to yellow`() {
        val dots = SessionDots()
        dots.add(43.0, -79.0, DotKind.PENDING, 1000L, pktId = 43)
        val n = dots.promoteToObserved(tealPkts = emptySet(), yellowPkts = setOf(43L))
        assertEquals(1, n)
        assertEquals(DotKind.OBS_YELLOW, dots.snapshot()[0].kind)
        assertEquals(StatusPalette.Dots.YELLOW, dots.snapshot()[0].kind.color)
    }

    @Test
    fun `obs promotion only touches its own pkt and skips already promoted`() {
        val dots = SessionDots()
        dots.add(43.0, -79.0, DotKind.PENDING, 1000L, pktId = 100)
        dots.add(43.1, -79.1, DotKind.ACKED, 2000L, pktId = 101)
        val n = dots.promoteToObserved(tealPkts = setOf(100L), yellowPkts = emptySet())
        assertEquals(1, n)
        val snap = dots.snapshot()
        assertEquals(DotKind.OBS_TEAL, snap[0].kind, "matching dot teal")
        assertEquals(DotKind.ACKED, snap[1].kind, "non-matching dot untouched")
        // second pass: already teal -> not re-promoted, count 0
        assertEquals(0, dots.promoteToObserved(tealPkts = setOf(100L), yellowPkts = emptySet()))
    }

    @Test
    fun `obs promotion carries popup detail actor relay hops`() {
        val dots = SessionDots()
        dots.add(43.0, -79.0, DotKind.PENDING, 1000L, pktId = 42)
        val promo = ObsPromotion(actor = 0xBEEF.toLong(), relay = 0xCAFE.toLong(), hops = 2)
        dots.promoteToObserved(
            tealPkts = setOf(42L), yellowPkts = emptySet(),
            promotions = mapOf(42L to promo),
        )
        val d = dots.snapshot()[0]
        assertEquals(0xBEEF.toLong(), d.obsActor)
        assertEquals(0xCAFE.toLong(), d.obsRelay)
        assertEquals(2, d.obsHops)
    }

    @Test
    fun `GridCell parses obs teal yellow and promotions`() {
        val m = mapOf(
            "cell_x" to 1, "cell_y" to 2, "status" to 8,
            "obs_teal_pkts" to listOf(77), "obs_yellow_pkts" to listOf(78),
            "obs_promotions" to listOf(
                mapOf("pkt_id" to 77, "actor_node" to 48879, "relay_node" to 51966, "hops" to 2),
            ),
        )
        val c = GridCell.fromMap(m)
        assertEquals(listOf(77L), c?.obsTealPkts)
        assertEquals(listOf(78L), c?.obsYellowPkts)
        assertEquals(48879L, c?.obsPromotions?.get(77L)?.actor)
        assertEquals(51966L, c?.obsPromotions?.get(77L)?.relay)
        assertEquals(2, c?.obsPromotions?.get(77L)?.hops)
    }
