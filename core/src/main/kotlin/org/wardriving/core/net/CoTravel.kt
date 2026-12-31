// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A foreign node we heard, together with the position it reported.
 *
 * [nodeNum] is the UNSIGNED 32-bit mesh node number (see [NodeIds]). Meshtastic
 * binds the wire field to a signed Int; carrying the signed value here sent
 * `heard_from: -161331364` for node 4133635932 and split one radio into two actors.
 */
data class HeardCompanion(
    val nodeNum: Long,
    val lat: Double,
    val lon: Double,
    val ts: Long,
)

/**
 * Tracks foreign nodes heard with a usable position so the survey report can
 * name one — server v159: `client_heard`, `heard_from`, `heard_lat`, `heard_lon`.
 * The server stores that as a `src='telemetry'` observation and uses it to score
 * co-travel against this client's own trajectory.
 *
 * Companion CHOICE (fixed 2026-10-25): the companion to name is the one NEAREST
 * our own current position, not merely the most recently heard. A long-range
 * fixed base (e.g. a hilltop node ~100 km away) is heard constantly and would
 * otherwise latch the single "last heard" slot, so co-travel with the truly
 * co-located partner is never reported and its dots never turn pink. A
 * co-traveler is by definition near us; preferring nearest-on-own-position
 * names the real partner and never a distant station.
 *
 * Why the guards exist (each one prevents a real false positive):
 *  - **Self echo.** A Meshtastic client receives *its own* transmitted packets
 *    back from the radio (that is how ack tracking works), so our own position
 *    broadcasts appear in the packet flow. The SDK DOES expose our node number
 *    (`RadioClient.ownNode`), and callers pass it; when it is still unknown we
 *    fall back to a tight proximity check against our own GPS fix (~30 m = ourselves).
 *  - **Unset positions.** Many nodes report `(0,0)` or a null fix; posting those
 *    would poison the companion's position history.
 *  - **Freshness.** A stale hearing is not evidence of travelling together, so
 *    [latest] drops entries older than [freshnessMs].
 *  - **Bounded memory.** A long drive must never grow a candidate list without
 *    bound; the heard set is capped.
 */
class CoTravelTracker(
    private val freshnessMs: Long = 120_000L,
    private val selfRadiusM: Double = 30.0,
    private val maxCandidates: Int = 8,
) {
    // sender (unsigned) -> its most recent heard position
    private val lastByNode = LinkedHashMap<Long, HeardCompanion>()

    /**
     * Record a heard position packet. Returns true when the companion was stored.
     *
     * @param selfNodeNum our own node number when known (null = unknown), unsigned
     * @param ownPos our own current fix, used for the self-echo guard when
     *   [selfNodeNum] is unknown, and later for nearest-on-own-position choice
     */
    fun noteHeard(
        sender: Long,
        latI: Int?,
        lonI: Int?,
        ts: Long,
        selfNodeNum: Long? = null,
        ownPos: Pair<Double, Double>? = null,
    ): Boolean {
        if (sender <= 0) return false                 // 0/broadcast are not companions
        if (selfNodeNum != null && sender == selfNodeNum) return false
        if (latI == null || lonI == null) return false

        val lat = latI / 1e7
        val lon = lonI / 1e7
        if (!usable(lat, lon)) return false

        // Self-echo guard (only needed when we cannot name ourselves).
        if (selfNodeNum == null && ownPos != null && metres(lat, lon, ownPos.first, ownPos.second) <= selfRadiusM) {
            return false
        }
        // Update this node's own entry (per-sender freshness, no cross-node latch).
        lastByNode[sender] = HeardCompanion(sender, lat, lon, ts)
        return true
    }

    /**
     * The companion to attach to a report, or null when nothing fresh qualifies.
     *
     * Clears stale entries, returns non-self so a surviving stale self-echo never
     * rides. When we know our own position, prefer the candidate CLOSEST to us —
     * the real co-travel partner — over farther fixed nodes. When ownPos is
     * unknown, fall back to the most recently heard fresh node.
     */
    fun latest(nowMs: Long, ownPos: Pair<Double, Double>? = null): HeardCompanion? {
        val it = lastByNode.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.ts > freshnessMs) it.remove()
        }
        if (lastByNode.isEmpty()) return null

        if (ownPos != null) {
            var best: HeardCompanion? = null
            var bestD = Double.MAX_VALUE
            for (c in lastByNode.values) {
                val d = metres(c.lat, c.lon, ownPos.first, ownPos.second)
                if (d < bestD) { bestD = d; best = c }
            }
            return best
        }
        return lastByNode.values.maxByOrNull { it.ts }
    }

    val size: Int get() = lastByNode.size

    fun reset() {
        lastByNode.clear()
    }

    private fun usable(lat: Double, lon: Double): Boolean {
        if (lat == 0.0 && lon == 0.0) return false   // unset position, very common
        if (abs(lat) > 90.0 || abs(lon) > 180.0) return false
        return true
    }

    // kotlin.math only: this file is commonMain, so JVM-only Math.* would break iOS.
    private fun rad(deg: Double): Double = deg * PI / 180.0

    private fun metres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = rad(lat2 - lat1)
        val dLon = rad(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(rad(lat1)) * cos(rad(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }
}