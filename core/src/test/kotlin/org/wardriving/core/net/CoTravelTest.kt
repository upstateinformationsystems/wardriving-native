// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * v159 co-travel telemetry: the native client must be able to name the foreign
 * node it heard (`heard_from` + `heard_lat`/`heard_lon` + `client_heard=1`).
 * The guards matter more than the happy path — a false companion poisons the
 * server's co-travel scoring, and a self-echo would post telemetry about us.
 *
 * Companion CHOICE (2026-10-25): the reported node is the one NEAREST our own
 * position, so a loud long-range fixed base never shadows the co-located
 * traveling partner (the reason Android dots weren't turning pink).
 */
class CoTravelTest {

    private val lat = (43.0651 * 1e7).toInt()
    private val lon = (-78.8781 * 1e7).toInt()

    @Test
    fun `records a foreign node with a valid position`() {
        val t = CoTravelTracker()
        assertTrue(t.noteHeard(sender = 111, latI = lat, lonI = lon, ts = 1_000))
        val c = assertNotNull(t.latest(nowMs = 1_000, ownPos = 42.7448 to -78.79175))
        assertEquals(111L, c.nodeNum)
        assertEquals(43.0651, c.lat, 0.00001)
        assertEquals(-78.8781, c.lon, 0.00001)
    }

    @Test
    fun `our own node is never a companion`() {
        val t = CoTravelTracker()
        assertFalse(t.noteHeard(sender = 999, latI = lat, lonI = lon, ts = 1_000, selfNodeNum = 999))
        assertNull(t.latest(nowMs = 1_000, ownPos = 42.7448 to -78.79175))
    }

    @Test
    fun `unset positions are rejected`() {
        val t = CoTravelTracker()
        assertFalse(t.noteHeard(sender = 111, latI = 0, lonI = 0, ts = 1_000))
        assertFalse(t.noteHeard(sender = 111, latI = null, lonI = lon, ts = 1_000))
        assertFalse(t.noteHeard(sender = 111, latI = lat, lonI = null, ts = 1_000))
        assertNull(t.latest(nowMs = 1_000, ownPos = 42.7448 to -78.79175))
    }

    @Test
    fun `out of range positions are rejected`() {
        val t = CoTravelTracker()
        assertFalse(t.noteHeard(sender = 111, latI = (91.0 * 1e7).toInt(), lonI = lon, ts = 1_000))
        assertFalse(t.noteHeard(sender = 111, latI = lat, lonI = (181.0 * 1e7).toInt(), ts = 1_000))
    }

    @Test
    fun `sender zero is rejected`() {
        val t = CoTravelTracker()
        assertFalse(t.noteHeard(sender = 0, latI = lat, lonI = lon, ts = 1_000))
    }

    @Test
    fun `the closest fresh companion wins over a distant fixed node`() {
        val t = CoTravelTracker()
        // Nearby partner (the co-located traveling companion).
        assertTrue(t.noteHeard(sender = 6001, latI = (42.7448 * 1e7).toInt(), lonI = (-78.79175 * 1e7).toInt(), ts = 1_000))
        // Distant fixed base heard moments later — must NOT shadow the partner.
        assertTrue(t.noteHeard(sender = 6002, latI = (41.7248 * 1e7).toInt(), lonI = (-78.76175 * 1e7).toInt(), ts = 1_100))
        val own = 42.7448 to -78.79175
        val c = assertNotNull(t.latest(nowMs = 1_100, ownPos = own))
        assertEquals(6001L, c.nodeNum, "nearest-to-own-position companion must be named")
        assertEquals(2, t.size)
    }

    @Test
    fun `nearest-on-own-position regardless of hearing order`() {
        val t = CoTravelTracker()
        // Distant base heard FIRST, near partner heard SECOND.
        assertTrue(t.noteHeard(sender = 6002, latI = (41.7248 * 1e7).toInt(), lonI = (-78.76175 * 1e7).toInt(), ts = 900))
        assertTrue(t.noteHeard(sender = 6001, latI = (42.7448 * 1e7).toInt(), lonI = (-78.79175 * 1e7).toInt(), ts = 1_000))
        val c = assertNotNull(t.latest(nowMs = 1_000, ownPos = 42.7448 to -78.79175))
        assertEquals(6001L, c.nodeNum, "nearest partner wins even if heard later")
    }

    @Test
    fun `a stale hearing is not offered`() {
        val t = CoTravelTracker(freshnessMs = 120_000)
        assertTrue(t.noteHeard(sender = 111, latI = lat, lonI = lon, ts = 1_000))
        assertNotNull(t.latest(nowMs = 121_000, ownPos = 42.7448 to -78.79175), "still within freshness")
        assertNull(t.latest(nowMs = 200_000, ownPos = 42.7448 to -78.79175), "stale hearing must not ride a later report")
    }

    @Test
    fun `self echo is suppressed by proximity when our own node number is unknown`() {
        val t = CoTravelTracker()
        val ownPos = 43.0651 to -78.8781
        // ~5 m away: that is our own position broadcast coming back
        assertFalse(
            t.noteHeard(sender = 111, latI = (43.06514 * 1e7).toInt(), lonI = lon,
                ts = 1_000, ownPos = ownPos),
        )
        // ~1 km away: a genuine neighbour
        assertTrue(
            t.noteHeard(sender = 222, latI = (42.7589 * 1e7).toInt(), lonI = lon, ts = 2_000, ownPos = ownPos),
        )
    }

    @Test
    fun `reset clears the companion`() {
        val t = CoTravelTracker()
        assertTrue(t.noteHeard(sender = 111, latI = lat, lonI = lon, ts = 1_000))
        t.reset()
        assertNull(t.latest(1_000, ownPos = 42.7448 to -78.79175))
    }
}