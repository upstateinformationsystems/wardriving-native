// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import org.json.JSONObject
import org.wardriving.core.net.DotKind
import org.wardriving.core.net.SessionDots
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * JSONObject -> gate matrix for the LIVE feed (t_73627c08), plain JVM with
 * the real org.json (build.gradle ships it on the unit-test classpath for
 * exactly this). Complements the 19-check core parity port (LiveConfirmTest)
 * with the Android frame-level wiring: batch unwrap, refresh-before-gate
 * ordering, me=null behaviour, and the three triggers end-to-end (JSON in,
 * green dot out).
 */
class LiveFeedGateTest {

    private val me = 0x1C09_A29AL
    private val other = 0x9107_5B18L
    private val la = 42.85
    private val lo = -78.90

    private fun dots(vararg pkts: Int?): SessionDots {
        val d = SessionDots()
        pkts.forEach { d.add(la, lo, DotKind.PENDING, 0L, it) }
        return d
    }

    @Test fun `rf heard of my pkt greens dot and refreshes`() {
        val ev = JSONObject("""{"type":"heard","obs":{"src":"rf","actor_node":$me,
            "listener_node":$other,"pkt_id":123,"lat":$la,"lon":$lo}}""")
        val out = LiveFeedGate.handleEvent(ev, me, dots(123))
        assertTrue(out.refresh)
        assertEquals(1, out.confirmed)
    }

    @Test fun `app self-echo refreshes but NEVER greens`() {
        // the server echoes our own /api/report over WS — self-echo gate.
        val ev = JSONObject("""{"type":"heard","obs":{"src":"app","actor_node":$me,
            "pkt_id":123,"lat":$la,"lon":$lo}}""")
        val out = LiveFeedGate.handleEvent(ev, me, dots(123))
        assertTrue(out.refresh)
        assertEquals(0, out.confirmed)
    }

    @Test fun `foreign actor refreshes but does not green`() {
        val ev = JSONObject("""{"type":"heard","obs":{"src":"rf","actor_node":$other,
            "pkt_id":123,"lat":$la,"lon":$lo}}""")
        val out = LiveFeedGate.handleEvent(ev, me, dots(123))
        assertTrue(out.refresh)
        assertEquals(0, out.confirmed)
    }

    @Test fun `batch frame unwraps and sums`() {
        val ev = JSONObject("""{"type":"batch","events":[
            {"type":"heard","obs":{"src":"rf","actor_node":$me,"pkt_id":123}},
            {"type":"heard","obs":{"src":"app","actor_node":$me,"pkt_id":456}},
            {"type":"server_ack","obs":{"actor_node":$me,"listener_node":$other,"pkt_id":789}}
        ]}""")
        val out = LiveFeedGate.handleEvent(ev, me, dots(123, 456, 789))
        assertTrue(out.refresh)
        assertEquals(2, out.confirmed)   // rf-confirmed + server_ack; self-echo never
    }

    @Test fun `recon relay greens our pkt`() {
        val ev = JSONObject("""{"type":"heard","obs":{"src":"obs","observer_role":"recon",
            "actor_node":$me,"listener_node":$other,"pkt_id":123}}""")
        val out = LiveFeedGate.handleEvent(ev, me, dots(123))
        assertEquals(1, out.confirmed)
    }

    @Test fun `non-confirm type neither refreshes nor greens`() {
        val ev = JSONObject("""{"type":"tapback_direction","obs":{"src":"rf","actor_node":$me}}""")
        val out = LiveFeedGate.handleEvent(ev, me, dots(123))
        assertFalse(out.refresh)
        assertEquals(0, out.confirmed)
    }

    @Test fun `no radio (me=null) refreshes but greens nothing`() {
        val ev = JSONObject("""{"type":"heard","obs":{"src":"rf","actor_node":$me,"pkt_id":123}}""")
        val d = dots(123)
        val out = LiveFeedGate.handleEvent(ev, null, d)
        assertTrue(out.refresh)
        assertEquals(0, out.confirmed)
        assertEquals(DotKind.PENDING, d.snapshot()[0].kind)
    }

    @Test fun `unknown type ignored`() {
        val ev = JSONObject("""{"type":"heartbeat","ts":1}""")
        val out = LiveFeedGate.handleEvent(ev, me, dots(123))
        assertFalse(out.refresh)
        assertEquals(0, out.confirmed)
    }
}
