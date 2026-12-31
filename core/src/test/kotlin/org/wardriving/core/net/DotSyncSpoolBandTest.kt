// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * DotSyncSpool exception band (Gregory 2026-11-27, iOS Parity DotSyncSpool
 * banner parity): pending dots that sync inside ~10 attempted cycles are
 * NORMAL, silent state — the callout (chip/banner) fires only after the
 * threshold of zero-ack cycles, anchored at the last successful ack, closed
 * by the first ack batch, ended by a drained queue, durable across relaunch.
 * Band state lives in the meta map (never inside the foldable rows list).
 */
class DotSyncSpoolBandTest {

    private class Store {
        var rows: List<Map<String, Any?>> = emptyList()
        var latched = false
        var meta: Map<String, Any?> = emptyMap()
        var now = 1_000_000L
        fun spool() = DotSyncSpool(
            { rows }, { rows = it }, { latched }, { latched = it },
            { now }, { meta }, { meta = it },
        )
    }

    private fun seed(s: Store, n: Int) {
        // distinct 1e-4° cells: lat steps 0.0002, lon steps 0.0002 per index
        // (exact k*0.0002 lattice — same truncation-safe rules as DotSyncSpoolTest)
        for (i in 0 until n) {
            s.spool().enqueue(42.900 + i * 0.0002, -78.870 + i * 0.0002,
                StatusPalette.Dots.CYAN, 1_000L + i, "srv")
        }
    }

    @Test fun silentBeforeThreshold() {
        val s = Store(); val spool = s.spool()
        seed(s, 3)
        // 9 failed cycles: band open, but under the gate -> stay silent
        repeat(9) { s.now += 60; spool.noteAttempt(rows = 3, acked = 0) }
        assertNull(spool.stallInfo(pendingCount = 3))
    }

    @Test fun escalatesAtThreshold() {
        val s = Store(); val spool = s.spool()
        seed(s, 3)
        val t0 = s.now
        // 10 failed cycles at the 60 s cadence = exactly threshold*60 s of band
        repeat(10) { s.now = t0 + it * 60; spool.noteAttempt(rows = 3, acked = 0) }
        s.now = t0 + 10 * 60
        val info = spool.stallInfo(pendingCount = 3)
        assertNotNull(info, "fires at the 10-cycle gate")
        assertEquals(3, info.first)
        assertEquals(10, info.second, "minutes = whole band age")
    }

    @Test fun closesOnAck() {
        val s = Store(); val spool = s.spool()
        seed(s, 3)
        repeat(12) { s.now += 60; spool.noteAttempt(rows = 3, acked = 0) }
        assertNotNull(spool.stallInfo(pendingCount = 3), "open before the ack")
        s.now += 60
        spool.noteAttempt(rows = 3, acked = 3)
        assertNull(spool.stallInfo(pendingCount = 3), "first ack batch closes the band")
        // silence after the ack survives another threshold of wall time
        s.now += DotSyncSpool.EXCEPTION_THRESHOLD * 60 + 5
        assertNull(spool.stallInfo(pendingCount = 3), "no band -> no callout")
    }

    @Test fun metaSurvivesSimulatedReload() {
        val s = Store()
        val first = s.spool()
        seed(s, 3)
        val t0 = s.now
        repeat(9) { s.now = t0 + it * 60; first.noteAttempt(rows = 3, acked = 0) }
        s.now = t0 + 10 * 60
        first.noteAttempt(rows = 3, acked = 0)
        // relaunch: a NEW spool instance over the same durable store
        val second = s.spool()
        val info = second.stallInfo(pendingCount = 3)
        assertNotNull(info, "band durable across restart")
        assertEquals(10, info.second)
        // and the ack closes it on the reloaded instance too
        second.markOk()
        assertNull(second.stallInfo(pendingCount = 3))
    }

    @Test fun drainedResetEndsBand() {
        val s = Store(); val spool = s.spool()
        seed(s, 3)
        repeat(12) { s.now += 60; spool.noteAttempt(rows = 3, acked = 0) }
        assertNotNull(spool.stallInfo(pendingCount = 3))
        // queue drained with NO ack since the band opened -> band ends
        s.rows = emptyList()
        spool.resetIfDrained()
        assertNull(spool.stallInfo(pendingCount = 0))
        // a fresh backlog starts its own band, not the stale age
        seed(s, 2)
        assertNull(spool.stallInfo(pendingCount = 2))
    }

    @Test fun noAckEverAnchorsAtFirstFailure() {
        val s = Store(); val spool = s.spool()
        seed(s, 3)
        val t0 = s.now
        // band opens at t0, not t0-9*60: minutes count from the FIRST failure
        spool.noteAttempt(rows = 3, acked = 0)
        s.now = t0 + 9 * 60
        assertNull(spool.stallInfo(pendingCount = 3), "9 min of band is still normal")
        s.now = t0 + 10 * 60
        val info = spool.stallInfo(pendingCount = 3)
        assertNotNull(info)
        assertEquals(10, info.second, "anchored at the first failure")
    }

    @Test fun emptyProbeIsInert() {
        val s = Store(); val spool = s.spool()
        seed(s, 3)
        // a rows==0 probe (route not open / nothing pending) is NOT a cycle
        repeat(20) { s.now += 60; spool.noteAttempt(rows = 0, acked = 0) }
        assertNull(spool.stallInfo(pendingCount = 3), "probes never escalate")
        // and probes cannot wipe an OPEN band either
        s.now += 60
        spool.noteAttempt(rows = 3, acked = 0)
        repeat(20) { s.now += 60; spool.noteAttempt(rows = 0, acked = 0) }
        assertNotNull(spool.stallInfo(pendingCount = 3), "a real band outlives probes")
    }

    @Test fun anchorAtLastAck() {
        val s = Store(); val spool = s.spool()
        seed(s, 3)
        val tAck = s.now
        spool.noteAttempt(rows = 3, acked = 3)            // ack at tAck
        s.now = tAck + 60
        spool.noteAttempt(rows = 3, acked = 0)            // first failure after the ack
        s.now = tAck + 9 * 60
        spool.noteAttempt(rows = 3, acked = 0)            // 8-min band: still normal
        assertNull(spool.stallInfo(pendingCount = 3), "8 min of band is still normal")
        s.now = tAck + 11 * 60
        spool.noteAttempt(rows = 3, acked = 0)            // 10-min band: the gate
        val info = assertNotNull(spool.stallInfo(pendingCount = 3))
        // anchor = max(first failure, last ack) = tAck + 60, so minutes = 10
        assertEquals(10, info.second, "band anchored after the ack, not at the old failure")
    }
}
