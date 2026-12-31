// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okio.ByteString
import org.meshtastic.proto.DeviceMetrics
import org.meshtastic.proto.Telemetry

/**
 * Locks the iOS channel-utilization gate feed (t_b0f34cee) and the
 * smart-ping regressions around it: gate accumulation/hysteresis through the
 * shared RadioBridge.tick() path, TELEMETRY_APP decode, passive hard gate,
 * and smart-off ladder freeze. Runs in the ios/shared JVM target
 * (`./gradlew -p ios/shared test`); the same commonTest source compiles into
 * the iOS targets where a test runner exists.
 */
class CongestionGateTest {

    private val NOW = 1_000_000L
    private val LAT = 43.0
    private val LON = -78.8

    private fun RadioBridge.tickAt(nowMs: Long, modeActive: Boolean = true,
                                    cellGreen: Boolean = false, utilPct: Int? = null) =
        tick(LAT, LON, nowMs, modeActive, cellGreen, 0L, 0, cellKnown = true,
             gridHasData = true, utilPct = utilPct)

    @Test
    fun `repeated high utilPct blocks then low utilPct unblocks`() {
        val bridge = RadioBridge()
        // At/above the pause threshold (25): every tick is held by the gate.
        for (i in 0 until 3) {
            val r = bridge.tickAt(NOW + i * 1_000L, utilPct = 30)
            assertFalse(r.ping, "tick $i should be gate-held")
            assertEquals("utilization", r.reason, "tick $i reason")
        }
        // Below the resume threshold (18): gate releases, ping flows again.
        val released = bridge.tickAt(NOW + 5_000L, utilPct = 10)
        assertTrue(released.ping, "below-resume tick should ping again: $released")
        assertTrue(released.reason != "utilization", "reason should not be utilization: $released")
    }

    @Test
    fun `hysteresis between thresholds holds state`() {
        val cfg = SmartConfig(pauseThresholdPct = 25, resumeThresholdPct = 18)
        var g = UtilizationGateState()
        // 10: open. 25: pause. 24 & 26: in-band, hold paused. 18: resume.
        val out = listOf(10, 25, 24, 26, 18).map { v ->
            g = ChannelUtilizationGate.next(g, v, cfg, NOW)
            g.paused
        }
        assertEquals(listOf(false, true, true, true, false), out)
        // Starting paused, an in-band reading (19) must not unpause early.
        val paused = ChannelUtilizationGate.next(UtilizationGateState(paused = true, lastPct = 30, lastTs = NOW), 19, cfg, NOW)
        assertTrue(paused.paused, "19 is above resume threshold 18 — must stay paused")
    }

    private fun encodeTelemetry(t: Telemetry): ByteString = ByteString.of(*Telemetry.ADAPTER.encode(t))

    @Test
    fun `telemetry decode records channel utilization`() {
        val payload = encodeTelemetry(
            Telemetry.Builder()
                .device_metrics(DeviceMetrics.Builder().channel_utilization(42f).build())
                .build()
        )
        assertEquals(42, decodeChannelUtilization(payload))
        val bridge = RadioBridge()
        assertNull(bridge.freshChUtilPct(NOW), "no reading yet -> null (fail open)")
        decodeChannelUtilization(payload)?.let { bridge.recordChUtil(it, NOW) }
        assertEquals(42, bridge.freshChUtilPct(NOW))
        assertEquals(42, bridge.freshChUtilPct(NOW + 300_000L), "exactly at staleAfterMs still fresh")
        assertNull(bridge.freshChUtilPct(NOW + 300_001L), "past staleAfterMs fails open")
    }

    @Test
    fun `telemetry without channel utilization is ignored not zeroed`() {
        val bridge = RadioBridge()
        bridge.recordChUtil(42, NOW)
        // Telemetry with no device_metrics at all, and device_metrics with no
        // channel_utilization field: both decode to null and must not clobber
        // the last good reading.
        val noMetrics = encodeTelemetry(Telemetry.Builder().build())
        val bareMetrics = encodeTelemetry(
            Telemetry.Builder().device_metrics(DeviceMetrics.Builder().build()).build()
        )
        assertNull(decodeChannelUtilization(noMetrics))
        assertNull(decodeChannelUtilization(bareMetrics))
        decodeChannelUtilization(noMetrics)?.let { bridge.recordChUtil(it, NOW + 1_000L) }
        decodeChannelUtilization(bareMetrics)?.let { bridge.recordChUtil(it, NOW + 2_000L) }
        assertEquals(42, bridge.freshChUtilPct(NOW + 3_000L), "missing field must not zero the stored reading")
    }

    @Test
    fun `passive mode hard gates before smart ping decision`() {
        val bridge = RadioBridge()
        // Session-start + due (lastPingAtMs=0) would ping in ACTIVE mode; in
        // PASSIVE the tick must short-circuit to "passive" — even with a
        // congested reading, the gate is never consulted.
        val r = bridge.tickAt(NOW, modeActive = false, utilPct = 99)
        assertFalse(r.ping)
        assertEquals("passive", r.reason)
        assertEquals(0L, r.waitMs)
        // Passive ticks did not consume session-start: going active pings.
        val active = bridge.tickAt(NOW + 1_000L, modeActive = true)
        assertTrue(active.ping, "active tick after passive ticks should ping: $active")
    }

    @Test
    fun `smart off keeps fixed cadence wait and does not step ladder`() {
        val bridge = RadioBridge()
        bridge.setSmart(false)
        var now = NOW
        for (i in 0 until 6) {
            val r = bridge.tickAt(now, cellGreen = false)
            assertTrue(r.ping, "smart-off tick $i should ping on fixed cadence: $r")
            assertEquals("fixed", r.reason)
            assertEquals(20_000L, r.waitMs, "smart-off wait must stay at the 20s floor, tick $i")
            bridge.markPolled(now)
            now += 25_000L
        }
        // Re-enable: if the ladder had stepped while Smart was off, the wait
        // would be 60_000+ and a 25s-since-last-ping tick would hold. With the
        // freeze, step is still 0, so the tick pings immediately.
        bridge.setSmart(true)
        val r = bridge.tickAt(now, cellGreen = false)
        assertTrue(r.ping, "ladder must be frozen while smart is off: $r")
        assertEquals(20_000L, r.waitMs)
    }
}
