// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * One coverage-grid cell as served by GET /api/grid (see wardriving/app.py `grid()`).
 * The server is the SINGLE SOURCE OF TRUTH for status: the app paints exactly what
 * it is served and never upgrades a cell locally (v143 rule — no second source of
 * truth per pixel).
 *
 * Green/proven rule: whatever `/api/ladder` serves as `green_set` — currently
 * BIDIR(1) + TEAL(8). RX(5, cyan) is NOT proven and keeps probing, and neither is
 * CO_TRAVEL(10, pink) which is skip-like (see [GREEN_STATUSES], [Ladder]).
 */
data class GridCell(
    val cellX: Int,
    val cellY: Int,
    val status: Int,
    val sampleCount: Int = 0,
    val quality: Int = 0,
    val lastTs: Long = 0L,
    val maxRssi: Double? = null,
    val maxSnr: Double? = null,
    val cellSize: Double = 300.0,
    val opacity: Double = 0.10,
    /** Server-authoritative SW corner; preferred over the local projection. */
    val swLat: Double? = null,
    val swLon: Double? = null,
    /**
     * How many of this cell's dots traced back to a co-travelling partner.
     *
     * Those dots are SKIP-like: they contributed no coverage (the server drops them
     * from sample_count/listeners/rssi). They are exposed so the client paints a pink
     * DOT where the evidence actually is — NOT a pink cell block. A cell with
     * [sampleCount] == 0 and only co-travel dots has no coverage to show at all.
     */
    val coTravelDots: Int = 0,
    /**
     * The mesh packet ids of this cell's co-travel observations (server
     * `co_travel_pkts`, unsigned). The client promotes ITS OWN session dots
     * whose pktId is in this set to pink IN PLACE — the pink markers are the
     * session's dots, not synthetic cell-centre dots (user rule 2026-10-25:
     * "promote dots on the map that are from a session to pink if co-travel is
     * discovered; these pink dots will then not be included in the cell best
     * dot calculation").
     */
    val coTravelPkts: List<Long> = emptyList(),
    /**
     * Observer-tier promotion (user model 2026-10-28): pkt ids of THIS cell's
     * dots that the server confirmed to TEAL / YELLOW via a paired client +
     * recon client (server `obs_teal_pkts` / `obs_yellow_pkts`, unsigned). The
     * client promotes ITS OWN session dots by pktId — same wiring as co-travel.
     */
    val obsTealPkts: List<Long> = emptyList(),
    val obsYellowPkts: List<Long> = emptyList(),
    /**
     * Per-pkt popup detail (server `obs_promotions`): which node was observed
     * (actor) and which node relayed the ping into the recon radio (relay, as
     * the recon saw it) + hop count. "The channel message should show what node
     * relayed the message as seen by the recon node" (2026-10-28).
     */
    val obsPromotions: Map<Long, ObsPromotion> = emptyMap(),
) {
    /** True when this cell's only evidence is co-travel (nothing was measured here). */
    val isCoTravelOnly: Boolean get() = sampleCount == 0 && coTravelDots > 0

    val isGreen: Boolean get() = status in GREEN_STATUSES

    /** Green under a server-supplied ladder (preferred — see [Ladder]). */
    fun isGreen(ladder: org.wardriving.core.LadderOrder): Boolean = ladder.isGreen(status)

    /** Rank under a server-supplied ladder (0 = lowest). */
    fun rank(ladder: org.wardriving.core.LadderOrder): Int = ladder.rankOf(status)

    companion object {
        /**
         * Coverage statuses treated as "green"/proven — DEFAULT only. The live
         * server serves `green_set:[1,8]` (BIDIR + TEAL) via /api/ladder; the app
         * prefers that. RX(5, cyan) is NOT proven — it keeps probing.
         */
        val GREEN_STATUSES: Set<Int> = setOf(1, 8)   // BIDIR, TEAL
        const val REF_LAT = 43.0                     // server GRID_REF_LAT
        const val EARTH_R = 6_371_000.0

        fun fromMap(m: Map<String, Any?>): GridCell? {
            val cx = (m["cell_x"] as? Number)?.toInt() ?: return null
            val cy = (m["cell_y"] as? Number)?.toInt() ?: return null
            return GridCell(
                cellX = cx,
                cellY = cy,
                status = (m["status"] as? Number)?.toInt() ?: 0,
                sampleCount = (m["sample_count"] as? Number)?.toInt() ?: 0,
                quality = (m["quality"] as? Number)?.toInt() ?: 0,
                lastTs = (m["last_ts"] as? Number)?.toLong() ?: 0L,
                maxRssi = (m["max_rssi"] as? Number)?.toDouble(),
                maxSnr = (m["max_snr"] as? Number)?.toDouble(),
                cellSize = (m["cell_size"] as? Number)?.toDouble() ?: 300.0,
                opacity = (m["opacity"] as? Number)?.toDouble() ?: 0.10,
                swLat = (m["sw_lat"] as? Number)?.toDouble(),
                swLon = (m["sw_lon"] as? Number)?.toDouble(),
                coTravelDots = (m["co_travel_dots"] as? Number)?.toInt() ?: 0,
                coTravelPkts = (m["co_travel_pkts"] as? List<*>)?.mapNotNull {
                    (it as? Number)?.toLong()?.and(0xFFFF_FFFFL)
                } ?: emptyList(),
                obsTealPkts = (m["obs_teal_pkts"] as? List<*>)?.mapNotNull {
                    (it as? Number)?.toLong()?.and(0xFFFF_FFFFL)
                } ?: emptyList(),
                obsYellowPkts = (m["obs_yellow_pkts"] as? List<*>)?.mapNotNull {
                    (it as? Number)?.toLong()?.and(0xFFFF_FFFFL)
                } ?: emptyList(),
                obsPromotions = run {
                    val out = HashMap<Long, ObsPromotion>()
                    for (p in (m["obs_promotions"] as? List<*>) ?: emptyList<Any>()) {
                        if (p !is Map<*, *>) continue
                        val pid = (p["pkt_id"] as? Number)?.toLong()?.and(0xFFFF_FFFFL) ?: continue
                        out[pid] = ObsPromotion(
                            actor = (p["actor_node"] as? Number)?.toLong()?.and(0xFFFF_FFFFL),
                            relay = (p["relay_node"] as? Number)?.toLong()?.and(0xFFFF_FFFFL),
                            hops = (p["hops"] as? Number)?.toInt(),
                        )
                    }
                    out
                },
            )
        }
    }

    /** Metres per degree at REF_LAT (matches server + web cellPolygon). */
    private fun mPerDegLat(): Double = (Math.PI * EARTH_R) / 180.0
    private fun mPerDegLon(): Double = (Math.PI * EARTH_R) / 180.0 * Math.cos(Math.toRadians(REF_LAT))

    /** SW corner [lon, lat] — server value when present, else the local projection. */
    fun southWestCorner(): Pair<Double, Double> {
        val lat = swLat
        val lon = swLon
        if (lat != null && lon != null) return lon to lat
        return (cellX * cellSize) / mPerDegLon() to (cellY * cellSize) / mPerDegLat()
    }

    /** Cell centre as (lat, lon) — where a cell's skip-like dot is drawn. */
    fun center(): Pair<Double, Double> {
        val (lon, lat) = southWestCorner()
        return lat + (cellSize / mPerDegLat()) / 2.0 to lon + (cellSize / mPerDegLon()) / 2.0
    }

    /** Polygon ring [lon, lat] × 5 (closed), exactly like the web cellPolygon(). */
    fun polygonRing(): List<Pair<Double, Double>> {
        val (lon, lat) = southWestCorner()
        val dLat = cellSize / mPerDegLat()
        val dLon = cellSize / mPerDegLon()
        return listOf(
            lon to lat,
            lon + dLon to lat,
            lon + dLon to lat + dLat,
            lon to lat + dLat,
            lon to lat,
        )
    }

    /** True when the given (lat, lon) falls inside this cell's rectangle. */
    fun contains(lat: Double, lon: Double): Boolean {
        val ring = polygonRing()
        val minLon = ring.minOf { it.first }
        val maxLon = ring.maxOf { it.first }
        val minLat = ring.minOf { it.second }
        val maxLat = ring.maxOf { it.second }
        return lon in minLon..maxLon && lat in minLat..maxLat
    }
}