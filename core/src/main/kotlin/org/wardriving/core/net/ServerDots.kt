// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * SERVER dots — the dots the app did not create itself.
 *
 * Why this exists (field report 2026-10-24, Galaxy A16): "Dots are not arriving
 * properly on the a16 using Android app. They arrive fine on the web app."
 *
 * The app's map only ever drew [SessionDots] — dots this session created at its
 * own transmissions (SurveyForegroundService dots.add at the ping and skip
 * sites). It never read `/api/observations`, so anything the radio HEARD, or any
 * dot recorded by another client or an earlier session, could never appear on
 * the phone even though the server had it. The web client renders the server's
 * observation set, which is why the same drive looked correct there.
 *
 * These are PRESENTATION dots only: they never touch coverage, never green a
 * cell, never influence the survey decision. The server stays the authority.
 *
 * Rules mirrored from the server/web model:
 *  - `src == "telemetry"` rows are NEVER dots. They exist only so a companion
 *    node's position history can be built for co-travel detection
 *    ("radio should update the node pill on map not ever place dots").
 *  - `client_heard` with a `heard_from` is a HEARD dot (purple), not a send.
 *  - an acked send is ACKED (cyan); otherwise it is PENDING (gray).
 */
data class ServerDot(
    val lat: Double,
    val lon: Double,
    val kind: DotKind,
    val ts: Long,
    /** Mesh packet id when the server recorded one (its "dot ackId"). */
    val pktId: Int? = null,
)

object ServerDots {

    /** Same window the web client's dot view uses for a drive. */
    const val DEFAULT_WINDOW_MS: Long = 2 * 60 * 60 * 1000L

    /** Hard cap so a huge DB can never balloon the map's GeoJSON. */
    const val DEFAULT_CAP: Int = 4000

    private fun num(v: Any?): Double? = when (v) {
        null -> null
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull()
        else -> null
    }

    private fun long(v: Any?): Long? = when (v) {
        null -> null
        is Number -> v.toLong()
        is String -> v.toLongOrNull()
        else -> null
    }

    private fun flag(v: Any?): Boolean = when (v) {
        null -> false
        is Boolean -> v
        is Number -> v.toInt() != 0
        is String -> v == "1" || v.equals("true", true)
        else -> false
    }

    /**
     * One `/api/observations` row -> a dot, or null when the row must not be
     * drawn (telemetry, no position, unusable timestamp).
     */
    fun fromObservation(m: Map<String, Any?>, now: Long = 0L, windowMs: Long = DEFAULT_WINDOW_MS): ServerDot? {
        val src = (m["src"] as? String)?.lowercase()
        if (src == "telemetry") return null          // position history only, never a dot
        val lat = num(m["lat"]) ?: return null
        val lon = num(m["lon"]) ?: return null
        if (lat == 0.0 && lon == 0.0) return null    // null-island guard
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        val ts = long(m["ts"]) ?: return null
        if (now > 0 && windowMs > 0 && now - ts > windowMs) return null

        val heard = flag(m["client_heard"]) && long(m["heard_from"]) != null
        val acked = flag(m["client_acked"])
        val kind = when {
            heard -> DotKind.HEARD
            acked -> DotKind.ACKED
            else -> DotKind.PENDING
        }
        val pktId = long(m["pkt_id"])?.takeIf { it != 0L }?.toInt()
        return ServerDot(lat, lon, kind, ts, pktId)
    }

    /**
     * Rows -> dots: newest first, deduped by packet id when present, capped.
     *
     * Dedupe by `pkt_id` matters because the server can hold the same packet as
     * both an app row and an RF hearing; two identical dots stacked on one spot
     * look like a rendering fault to the user.
     */
    fun collect(
        rows: List<Map<String, Any?>>,
        now: Long,
        windowMs: Long = DEFAULT_WINDOW_MS,
        cap: Int = DEFAULT_CAP,
    ): List<ServerDot> {
        val seenPkt = HashSet<Int>()
        val out = ArrayList<ServerDot>(rows.size.coerceAtMost(cap))
        for (r in rows) {
            val d = fromObservation(r, now, windowMs) ?: continue
            val pid = d.pktId
            if (pid != null && !seenPkt.add(pid)) continue
            out.add(d)
            if (out.size >= cap) break
        }
        return out
    }

    /**
     * Drop server dots the session already drew: the session's own dots are the
     * authority for ACK greening, and drawing both would double-print every ping.
     * Matched by packet id when both carry one, else by near-identical position
     * within the same 10 m bucket.
     */
    fun withoutSessionDots(server: List<ServerDot>, session: List<SessionDot>): List<ServerDot> {
        if (session.isEmpty()) return server
        val pids = session.mapNotNull { it.pktId }.toHashSet()
        val buckets = session.map { "${(it.lat * 1e5).toLong()}:${(it.lon * 1e5).toLong()}" }.toHashSet()
        return server.filter { d ->
            val pid = d.pktId
            if (pid != null && pids.contains(pid)) return@filter false
            val b = "${(d.lat * 1e5).toLong()}:${(d.lon * 1e5).toLong()}"
            !buckets.contains(b)
        }
    }
}
