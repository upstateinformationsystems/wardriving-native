// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Server dots = dots the app did not create. Field bug (A16, 2026-10-24): the
 * map drew only session dots, so everything the radio heard was invisible on the
 * phone while the web client showed it.
 *
 * Fixtures are copied from a real `GET /api/observations` response so the parser
 * is tested against what the server actually sends (ints, nulls, mixed casing in
 * src), not an idealised shape.
 */
class ServerDotsTest {

    private val now = 1_792_888_342_241L

    private fun row(
        lat: Any? = 43.0652327, lon: Any? = -78.8781636, ts: Any? = now,
        src: String = "app", heard: Any? = null, heardFrom: Any? = null,
        acked: Any? = 0, pktId: Any? = null,
    ) = mapOf<String, Any?>(
        "lat" to lat, "lon" to lon, "ts" to ts, "src" to src,
        "client_heard" to heard, "heard_from" to heardFrom,
        "client_acked" to acked, "pkt_id" to pktId,
        "actor_node" to 3795427684L, "app_id" to "wardriver",
    )

    @Test
    fun `a plain app send becomes a pending dot`() {
        val d = ServerDots.fromObservation(row(), now)!!
        assertEquals(DotKind.PENDING, d.kind)
        assertEquals(43.0652327, d.lat)
    }

    @Test
    fun `an acked send becomes a cyan ACKED dot`() {
        assertEquals(DotKind.ACKED, ServerDots.fromObservation(row(acked = 1), now)!!.kind)
    }

    @Test
    fun `client_heard with a heard_from is a HEARD dot, not a send`() {
        val d = ServerDots.fromObservation(
            row(heard = 1, heardFrom = 4054302652L, acked = 1), now,
        )!!
        assertEquals(DotKind.HEARD, d.kind, "a hearing outranks the ack state")
    }

    @Test
    fun `client_heard without heard_from is not treated as heard`() {
        // heard_from null = the server had nobody to name; it cannot be a heard dot.
        assertEquals(DotKind.PENDING, ServerDots.fromObservation(row(heard = 1, heardFrom = null), now)!!.kind)
    }

    @Test
    fun `telemetry rows NEVER become dots`() {
        // They exist only to build a companion node's position history for
        // co-travel detection; the map must show a node pill, never a dot.
        assertNull(ServerDots.fromObservation(row(src = "telemetry"), now))
        assertNull(ServerDots.fromObservation(row(src = "TELEMETRY"), now))
    }

    @Test
    fun `rows without a position are skipped`() {
        assertNull(ServerDots.fromObservation(row(lat = null), now))
        assertNull(ServerDots.fromObservation(row(lon = null), now))
        assertNull(ServerDots.fromObservation(row(lat = 0.0, lon = 0.0), now))
        assertNull(ServerDots.fromObservation(row(lat = 123.0), now))   // out of range
    }

    @Test
    fun `rows outside the window are dropped`() {
        val old = row(ts = now - ServerDots.DEFAULT_WINDOW_MS - 1)
        assertNull(ServerDots.fromObservation(old, now))
        val edge = row(ts = now - ServerDots.DEFAULT_WINDOW_MS + 1000)
        assertTrue(ServerDots.fromObservation(edge, now) != null)
    }

    @Test
    fun `collect dedupes by packet id and sorts nothing away silently`() {
        val rows = listOf(
            row(pktId = 900L, lat = 42.9, lon = -78.9),
            row(pktId = 900L, lat = 42.9, lon = -78.9),   // same packet, second row
            row(pktId = 901L, lat = 42.95, lon = -78.95),
            row(src = "telemetry"),
        )
        val dots = ServerDots.collect(rows, now)
        assertEquals(2, dots.size)
        assertEquals(setOf(900, 901), dots.mapNotNull { it.pktId }.toSet())
    }

    @Test
    fun `collect honours the cap`() {
        val rows = (1..50).map { row(pktId = it.toLong(), lat = 42.0 + it / 1000.0) }
        assertEquals(10, ServerDots.collect(rows, now, cap = 10).size)
    }

    @Test
    fun `session dots win — the server copy of the same ping is not drawn twice`() {
        val session = listOf(
            SessionDot(42.9, -78.9, DotKind.ACKED, now, id = 1, pktId = 900),
        )
        val server = listOf(
            ServerDot(42.9, -78.9, DotKind.PENDING, now, pktId = 900),  // same packet
            ServerDot(42.8, -78.8, DotKind.HEARD, now, pktId = 901),    // genuinely new
        )
        val drawn = ServerDots.withoutSessionDots(server, session)
        assertEquals(1, drawn.size)
        assertEquals(901, drawn.single().pktId)
    }

    @Test
    fun `dedupe falls back to position when no packet id is known`() {
        val session = listOf(SessionDot(42.900001, -78.900001, DotKind.PENDING, now, id = 1, pktId = null))
        val server = listOf(ServerDot(42.900002, -78.900002, DotKind.PENDING, now, pktId = null))
        assertTrue(ServerDots.withoutSessionDots(server, session).isEmpty())
    }
}
