// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import org.wardriving.core.LadderOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * TTL-ladder refresh policy (LADDER_REFRESH_POLICY.md §6 rows 1-8, Android):
 * TTL expiry, reconnect-forced refetch, failure keeps last-good, empty/missing
 * payload parity with iOS `Ladder.parse`, coalescing, bootstrap, atomicity.
 */
class LadderRefreshPolicyTest {

    private val t0 = 1_000_000L

    @Test
    fun `no refetch inside TTL, refetch at exactly TTL`() {
        val p = LadderRefreshPolicy()
        assertTrue(p.beginFetch(t0, force = true))
        p.completeFetch(t0, applied = true)
        assertFalse(p.beginFetch(t0 + 299_000L))
        assertFalse(p.shouldFetch(t0 + 299_999L))
        assertTrue(p.beginFetch(t0 + Ladder.REFRESH_TTL_MS))
        p.completeFetch(t0 + Ladder.REFRESH_TTL_MS, applied = true)
        assertEquals(t0 + Ladder.REFRESH_TTL_MS, p.lastSuccessfulFetchAtMs)
    }

    @Test
    fun `bootstrap with no prior success always fetches`() {
        val p = LadderRefreshPolicy()
        assertTrue(p.beginFetch(t0))
        p.completeFetch(t0, applied = false) // failure: still no success recorded
        assertNull(p.lastSuccessfulFetchAtMs)
        assertTrue(p.beginFetch(t0 + 1_000L)) // retry is not starved by the failure
    }

    @Test
    fun `force refetches inside TTL and is consumed by the fetch that starts`() {
        val p = LadderRefreshPolicy()
        assertTrue(p.beginFetch(t0, force = true))
        p.completeFetch(t0, applied = true)
        // Reconnect inside the TTL window:
        p.requestForce()
        assertTrue(p.beginFetch(t0 + 10_000L))
        p.completeFetch(t0 + 10_000L, applied = true)
        // Flag consumed: a non-forced check at the same instant does not fetch.
        assertFalse(p.beginFetch(t0 + 10_000L))
    }

    @Test
    fun `force set while a fetch is in flight survives and refetches on completion`() {
        val p = LadderRefreshPolicy()
        assertTrue(p.beginFetch(t0, force = true))
        p.requestForce() // reconnect during the in-flight fetch
        assertFalse(p.beginFetch(t0 + 1_000L, force = true)) // coalesced: refused
        p.completeFetch(t0 + 1_000L, applied = true)
        // Pending force survived: the next non-forced check fetches despite TTL.
        assertTrue(p.beginFetch(t0 + 1_000L))
        p.completeFetch(t0 + 1_000L, applied = true)
    }

    @Test
    fun `second fetch while in flight is refused, completion re-arms`() {
        val p = LadderRefreshPolicy()
        assertTrue(p.beginFetch(t0))
        assertFalse(p.beginFetch(t0))
        assertFalse(p.beginFetch(t0, force = true))
        assertTrue(p.isInFlight())
        p.completeFetch(t0, applied = true)
        assertFalse(p.isInFlight())
        assertFalse(p.beginFetch(t0 + 1_000L)) // inside TTL now
        assertTrue(p.beginFetch(t0 + Ladder.REFRESH_TTL_MS))
    }

    @Test
    fun `failed fetch does not advance the success timestamp`() {
        val p = LadderRefreshPolicy()
        assertTrue(p.beginFetch(t0, force = true))
        p.completeFetch(t0, applied = true)
        assertTrue(p.beginFetch(t0 + Ladder.REFRESH_TTL_MS)) // TTL expiry
        p.completeFetch(t0 + Ladder.REFRESH_TTL_MS, applied = false) // failure
        assertEquals(t0, p.lastSuccessfulFetchAtMs) // unchanged
        // Still TTL-expired relative to the only success, so a retry fires at once.
        assertTrue(p.beginFetch(t0 + Ladder.REFRESH_TTL_MS))
        p.completeFetch(t0 + Ladder.REFRESH_TTL_MS, applied = true)
        assertEquals(t0 + Ladder.REFRESH_TTL_MS, p.lastSuccessfulFetchAtMs)
    }

    // ── Ladder.parse validation parity (policy §4) ───────────────────────

    private fun ints(xs: List<Int>): List<Any?> = xs.map { it as Any? }

    @Test
    fun `parse rejects missing or empty order and missing green_set`() {
        assertNull(Ladder.parse("green_top", null, ints(listOf(1, 8))))
        assertNull(Ladder.parse("green_top", emptyList(), ints(listOf(1, 8))))
        assertNull(Ladder.parse("green_top", ints(listOf(0, 1)), null))
        assertNull(Ladder.fromJson("x", null, listOf(1)))
    }

    @Test
    fun `parse accepts empty green_set (iOS parity)`() {
        val l = Ladder.parse("green_top", ints(listOf(0, 1)), emptyList())
        assertNotNull(l)
        assertTrue(l!!.greenSet.isEmpty())
    }

    @Test
    fun `parse accepts unknown or missing name, advisory only`() {
        assertNotNull(Ladder.parse("mystery_top", ints(listOf(0, 1)), ints(listOf(1))))
        val unnamed = Ladder.parse(null, ints(listOf(0, 1)), ints(listOf(1)))
        assertNotNull(unnamed)
        assertEquals(Ladder.DEFAULT.name, unnamed!!.name)
    }

    @Test
    fun `parse rejects non-integer and out-of-range entries`() {
        assertNull(Ladder.parse("x", listOf(0, 1.5), ints(listOf(1)))) // fractional
        assertNull(Ladder.parse("x", listOf(0, "1"), ints(listOf(1)))) // string
        assertNull(Ladder.parse("x", listOf(0, true), ints(listOf(1)))) // boolean
        assertNull(Ladder.parse("x", ints(listOf(0, 11)), ints(listOf(1)))) // > 10
        assertNull(Ladder.parse("x", ints(listOf(0, -1)), ints(listOf(1)))) // < 0
        assertNull(Ladder.parse("x", ints(listOf(0, 1)), ints(listOf(99)))) // green out of range
        assertNull(Ladder.parse("x", ints(listOf(0, 1)), listOf(1.5))) // green non-integer
    }

    @Test
    fun `parse rejects duplicate order but accepts duplicate green_set`() {
        assertNull(Ladder.parse("x", ints(listOf(0, 1, 1)), ints(listOf(1))))
        val l = Ladder.parse("x", ints(listOf(0, 1)), ints(listOf(1, 1, 1)))
        assertNotNull(l)
        assertEquals(setOf(1), l!!.greenSet)
    }

    @Test
    fun `parse rejects a payload whose green_set is invalid even when order is valid`() {
        // Atomicity: null (neither field) rather than order-only apply.
        assertNull(Ladder.parse("x", ints(listOf(0, 10, 3)), null))
        assertNull(Ladder.parse("x", ints(listOf(0, 10, 3)), ints(listOf(12))))
    }

    @Test
    fun `parse accepts green_set statuses not present in order`() {
        val l = Ladder.parse("x", ints(listOf(0, 1)), ints(listOf(5)))
        assertNotNull(l)
        assertTrue(l!!.isGreen(5))
    }
}
