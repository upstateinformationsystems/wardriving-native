// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import org.wardriving.core.GridMath

/**
 * Session breadcrumb dots — the web client's client-side dot lifecycle
 * (app.js `clientPositions` / `clientDotStatus`, v109 "greens the EXACT dot whose
 * ackId matches").
 *
 * Lifecycle:
 *   PENDING (gray) --ack--------> ACKED (cyan)
 *   PENDING (gray) --timeout---> DROP (red)
 *   PENDING (gray) --heard 3rd party at this spot--> HEARD (purple)
 *
 * Smart skips add their own dots and never send: COVERED (black — the cell is
 * already green+fresh) and CONGESTED (white — channel-utilization gate paused).
 *
 * Dots are the CLIENT's truth (what it did and what came back). Server cells are
 * the authority for coverage colour. Never let a dot repaint a cell locally.
 */
data class SessionDot(
    val lat: Double,
    val lon: Double,
    val kind: DotKind,
    val ts: Long,
    val id: Long,
    /**
     * The mesh packet id this dot was created for, when known. It is the key the
     * server calls the "dot ackId" (`pkt_id`), so an ACK can green the EXACT dot
     * instead of guessing "the newest pending one" — the web client does the same.
     */
    val pktId: Int? = null,
    /**
     * Observer-tier popup detail (user model 2026-10-28): WHO the recon node
     * observed (actor) and WHICH node relayed the ping into the recon radio
     * (relay node as seen by the recon). Served via the grid's obs_promotions;
     * used by the dot popup/label — "the channel message should show what node
     * relayed the message as seen by the recon node".
     */
    val obsActor: Long? = null,
    val obsRelay: Long? = null,
    val obsHops: Int? = null,
    /**
     * How many skip decisions this dot stands for (Gregory's oldest-collapse
     * rule, 2026-11-25): a skip dot is the SOLE survivor of its cell+kind, so
     * every older collapse folds its claim into this count (starts at 1).
     * Popup/label only; dot-sync counts cells, not claims.
     */
    val skipCount: Int = 1,
)

enum class DotKind(val color: String) {
    PENDING(StatusPalette.Dots.GRAY),
    ACKED(StatusPalette.Dots.CYAN),
    HEARD(StatusPalette.Dots.PURPLE),
    DROP(StatusPalette.Dots.RED),
    COVERED(StatusPalette.Dots.BLACK),
    CONGESTED(StatusPalette.Dots.WHITE),
    COTRAVEL(StatusPalette.Dots.PINK),
    /**
     * Web parity DOT_SKIP_OTHER: the PINK catch-all. Web uses one pink bucket
     * for BOTH "skipped for pacing/waiting" skip dots AND co-travel promotion
     * (markDotCoTravel sets DOT_SKIP_OTHER). Kept as its own kind here (colors
     * identical) so the popup label can still say WHY it is pink.
     */
    SKIP_OTHER(StatusPalette.Dots.PINK),
    /**
     * Server-confirmed (web parity, iOS commit 54536cf, Android port
     * t_73627c08): the server's own RF ear heard THIS dot's packet over the
     * mesh — "reported over the internet, proven over RF". Reached only via
     * [SessionDots.markServerConfirmed]; the top of the breadcrumb ladder.
     */
    CONFIRMED(StatusPalette.Dots.GREEN),
    // Observer tiers (user model 2026-10-28): a paired pinging client + recon
    // client confirmed each other server-side. Both moving -> YELLOW; either
    // stationary (or an independent hop observer) -> TEAL.
    OBS_TEAL(StatusPalette.Dots.TEAL),
    OBS_YELLOW(StatusPalette.Dots.YELLOW),
}

/**
 * Observer-tier popup detail from a grid cell's `obs_promotions` entry
 * (user model 2026-10-28): which node was observed ([actor]) and which node
 * relayed the ping into the recon node's radio ([relay], as the recon saw it).
 */
data class ObsPromotion(
    val actor: Long?,
    val relay: Long?,
    val hops: Int?,
)

/**
 * Bounded, ordered dot list for one survey session. Pure + thread-agnostic; the
 * platform wraps it in a synchronized holder.
 */
class SessionDots(private val cap: Int = 5000) {

    private val dots = ArrayDeque<SessionDot>()
    private var nextId = 1L

    fun add(
        lat: Double,
        lon: Double,
        kind: DotKind,
        ts: Long,
        pktId: Int? = null,
    ): SessionDot {
        val dot = SessionDot(lat, lon, kind, ts, nextId++, pktId)
        dots.addLast(dot)
        while (dots.size > cap) dots.removeFirst()
        return dot
    }

    /**
     * Gregory's oldest-collapse skip rule (2026-11-25, replaces the 30 s
     * move-coalesce that made one skip dot trail the blue pin): every skip
     * paints its OWN dot at the skip spot, then all OLDER dots of the same kind
     * in the same grid cell collapse into it, so exactly ONE dot per cell+kind
     * remains — always at the NEWEST position ("the most recent behavior").
     * The survivor folds the removed dots' claims into [SessionDot.skipCount].
     * A lone existing dot with no new skip is never touched (collapse only
     * runs at paint time). Pure; cell = [cellKey] (GridMath latLonToCell).
     */
    fun addSkip(
        lat: Double,
        lon: Double,
        kind: DotKind,
        ts: Long,
        cellKey: String,
    ): SessionDot {
        val d = add(lat, lon, kind, ts)
        collapseSkips(kind, cellKey, d.id)
        return d
    }

    /** Collapse all older dots of [kind] sharing [cellKey], keeping [survivorId]. */
    private fun collapseSkips(kind: DotKind, cellKey: String, survivorId: Long) {
        val doomed = dots.filter {
            it.id != survivorId && it.kind == kind && cellKeyOf(it.lat, it.lon) == cellKey
        }
        if (doomed.isEmpty()) return
        val claims = doomed.sumOf { it.skipCount }
        dots.removeAll { it.id in doomed.map { x -> x.id } }
        val idx = dots.indexOfFirst { it.id == survivorId }
        if (idx >= 0) dots[idx] = dots[idx].copy(skipCount = dots[idx].skipCount + claims)
    }

    /** Public for callers/tests: the GridMath cell key a position belongs to. */
    fun cellKeyOf(lat: Double, lon: Double): String =
        GridMath.latLonToCell(lat, lon).toString()

    /**
     * Promote the EXACT dot that carried [pktId] to [kind] (usually ACKED).
     *
     * This is the precise form of [promoteLatestPending]: with two pings in flight,
     * "newest pending" can green the wrong dot. Returns null when no dot carries
     * that packet id (e.g. the dot was already aged out). Web parity
     * (markDotAcked, 2026-11-12 audit): the FIRST (oldest) matching dot wins and
     * a CONFIRMED dot is NEVER demoted back to cyan.
     */
    fun markAcked(pktId: Int, kind: DotKind = DotKind.ACKED): SessionDot? {
        val idx = dots.indexOfFirst { it.pktId == pktId && it.kind != DotKind.CONFIRMED }
        if (idx < 0) return null
        val updated = dots[idx].copy(kind = kind)
        dots[idx] = updated
        return updated
    }

    /**
     * Web `reportAckedFact` step 1: exact ackId match first, newest-PENDING
     * fallback only when the id did not stick (fallback kept for years because
     * the SDK ack sometimes carries no usable id; web does the same).
     */
    fun ackOrFallback(pktId: Int?): SessionDot? =
        if (pktId != null) markAcked(pktId) ?: promoteLatestPending(DotKind.ACKED)
        else promoteLatestPending(DotKind.ACKED)

    /** Promote the most recent PENDING dot to [kind] (ack / heard / timeout). */
    fun promoteLatestPending(kind: DotKind): SessionDot? {
        val idx = dots.indexOfLast { it.kind == DotKind.PENDING }
        if (idx < 0) return null
        val updated = dots[idx].copy(kind = kind)
        dots[idx] = updated
        return updated
    }

    /** Promote the OLDEST still-pending dot (timeout sweeps drain in order). */
    fun promoteOldestPending(kind: DotKind): SessionDot? {
        val idx = dots.indexOfFirst { it.kind == DotKind.PENDING }
        if (idx < 0) return null
        val updated = dots[idx].copy(kind = kind)
        dots[idx] = updated
        return updated
    }

    /**
     * Age out pending dots older than [maxAgeMs] → DROP (no response) and
     * RETURN them, because the web reaper files a `note:"poll-timeout"` report
     * AT THE DOT'S OWN POSITION for every expired dot (reapPendingDots →
     * postTimeoutReport; 2026-11-01 lesson: never the live position).
     */
    fun expirePending(nowMs: Long, maxAgeMs: Long = DEFAULT_TIMEOUT_MS): List<SessionDot> {
        val expired = ArrayList<SessionDot>()
        for (i in dots.indices) {
            val d = dots[i]
            if (d.kind == DotKind.PENDING && nowMs - d.ts > maxAgeMs) {
                val dropped = d.copy(kind = DotKind.DROP)
                dots[i] = dropped
                expired.add(dropped)
            }
        }
        return expired
    }

    /**
     * Web burst coalescence MOVES the existing dot (addAckDot/addRxDot/
     * addSkipDot "same burst: move + bump stamp") instead of stacking.
     * [rekindleIfNotConfirmed] re-applies a kind unless the dot already
     * reached CONFIRMED (web: never overwrites the green).
     */
    fun moveTo(id: Long, lat: Double, lon: Double, ts: Long, rekindleIfNotConfirmed: DotKind? = null): SessionDot? {
        val idx = dots.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val d = dots[idx]
        val kind = if (rekindleIfNotConfirmed != null && d.kind != DotKind.CONFIRMED) rekindleIfNotConfirmed else d.kind
        val moved = d.copy(lat = lat, lon = lon, ts = ts, kind = kind)
        dots[idx] = moved
        return moved
    }

    /** Tag a dot with its packet id when it carries none (web addAckDot
     *  `if (prev.properties.ackId == null) prev.properties.ackId = requestId`)
     *  so a later server_ack can green the ack-received dot too. */
    fun stampPkt(id: Long, pktId: Int): SessionDot? {
        val idx = dots.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val d = dots[idx]
        if (d.pktId != null) return d
        val stamped = d.copy(pktId = pktId)
        dots[idx] = stamped
        return stamped
    }

    /**
     * Server-confirmed GREEN (web `handleLiveEvent` parity; iOS commit
     * 54536cf; Android port t_73627c08). Green the EXACT dot whose packet
     * the server's RF ear heard: when [pktId] (the event's u32 `pkt_id`) is
     * present, only dots carrying that packet id match (width handled via
     * [NodeIds.unsigned] — session dots hold signed Ints). When [pktId] is
     * null (legacy events), fall back to same-cell dots using the served
     * cell geometry ([cellSize] metres). An already-CONFIRMED dot is never
     * retouched or re-counted. Deliberate divergence from web: a
     * pkt-less AND coord-less event greens NOTHING (the web footgun).
     * Returns the number of dots promoted.
     */
    fun markServerConfirmed(
        pktId: Long?,
        lat: Double? = null,
        lon: Double? = null,
        cellSize: Double = org.wardriving.core.GridMath.DEFAULT_CELL_SIZE,
    ): Int {
        val cell = if (pktId == null) {
            if (lat == null || lon == null) return 0
            org.wardriving.core.GridMath.latLonToCell(lat, lon, cellSize)
        } else null
        var n = 0
        for (i in dots.indices) {
            val d = dots[i]
            if (d.kind == DotKind.CONFIRMED) continue
            if (pktId != null) {
                val dp = d.pktId ?: continue
                if (NodeIds.unsigned(dp) != pktId) continue
            } else {
                val c = cell!!
                val mine = org.wardriving.core.GridMath.latLonToCell(d.lat, d.lon, cellSize)
                if (mine.x != c.x || mine.y != c.y) continue
            }
            dots[i] = d.copy(kind = DotKind.CONFIRMED)
            n++
        }
        return n
    }

    /**
     * Promote THIS SESSION's dots to COTRAVEL (pink) when the server reports
     * that their packet was co-travel evidence (user rule 2026-10-25). The pink
     * marker is the session dot itself, never a synthetic cell-centre dot; the
     * server already excluded the co-travel row from the cell's coverage.
     *
     * [serverPkts] are the UNSIGNED pkt_ids served in a grid cell's
     * `co_travel_pkts`; a session dot's pktId is a signed Int, so compare via
     * [NodeIds.unsigned]. Returns the number of dots promoted.
     */
    fun promoteToCoTravel(serverPkts: Set<Long>): Int {
        if (serverPkts.isEmpty()) return 0
        var n = 0
        for (i in dots.indices) {
            val d = dots[i]
            val pid = d.pktId
            if (pid == null) continue
            // Web parity (markDotCoTravel 2026-11-12): confirmed stays green;
            // already-pink dots (co-travel OR skip-other — one web bucket) stay.
            if (d.kind == DotKind.CONFIRMED || d.kind == DotKind.COTRAVEL || d.kind == DotKind.SKIP_OTHER) continue
            if (serverPkts.contains(NodeIds.unsigned(pid))) {
                dots[i] = d.copy(kind = DotKind.COTRAVEL)
                n++
            }
        }
        return n
    }

    /**
     * CELL-BASED co-travel promotion (parity with web `promoteCoTravelDots`,
     * user 2026-10-25): any of OUR OWN session dots currently inside a cell the
     * server flagged co_travel also goes pink — not just the pkt-id matched ones.
     * A co-traveling pair shares the whole route, so every dot the node placed
     * there while travelling together is co-travel evidence. Returns the count
     * promoted.
     */
    fun promoteToCoTravelInCells(cells: List<GridCell>): Int {
        if (cells.isEmpty()) return 0
        val coCells = cells.filter { it.coTravelDots > 0 || it.isCoTravelOnly }
        if (coCells.isEmpty()) return 0
        var n = 0
        for (i in dots.indices) {
            val d = dots[i]
            if (d.kind == DotKind.CONFIRMED || d.kind == DotKind.COTRAVEL || d.kind == DotKind.SKIP_OTHER) continue
            if (coCells.any { it.contains(d.lat, d.lon) }) {
                dots[i] = d.copy(kind = DotKind.COTRAVEL)
                n++
            }
        }
        return n
    }

    /**
     * Observer-tier promotion (user model 2026-10-28): promote THIS SESSION's
     * dots to teal/yellow when the server reports their packet was confirmed by
     * a paired client + recon client. The server serves per-cell
     * `obs_teal_pkts` / `obs_yellow_pkts` (mirror of `co_travel_pkts`); a
     * session dot's pktId is a signed Int, so compare via [NodeIds.unsigned].
     *
     * `promotions` carries the optional popup detail (actor/relay/hops) from the
     * grid's `obs_promotions`, matched by pktId — "the channel message should
     * show what node relayed the message as seen by the recon node".
     * Returns the number of dots promoted.
     */
    fun promoteToObserved(
        tealPkts: Set<Long>,
        yellowPkts: Set<Long>,
        promotions: Map<Long, ObsPromotion> = emptyMap(),
    ): Int {
        if (tealPkts.isEmpty() && yellowPkts.isEmpty()) return 0
        var n = 0
        for (i in dots.indices) {
            val d = dots[i]
            val pid = d.pktId ?: continue
            val u32 = NodeIds.unsigned(pid)
            val kind = when {
                tealPkts.contains(u32) -> DotKind.OBS_TEAL
                yellowPkts.contains(u32) -> DotKind.OBS_YELLOW
                else -> null
            } ?: continue
            // Web markDotObserved (2026-11-12 parity): CONFIRMED outranks the
            // observer tiers — never paint a server-heard dot teal/yellow.
            if (d.kind == DotKind.CONFIRMED || d.kind == DotKind.OBS_TEAL || d.kind == DotKind.OBS_YELLOW) continue
            val promo = promotions[u32]
            dots[i] = d.copy(
                kind = kind,
                obsActor = promo?.actor ?: d.obsActor,
                obsRelay = promo?.relay ?: d.obsRelay,
                obsHops = promo?.hops ?: d.obsHops,
            )
            n++
        }
        return n
    }

    fun snapshot(): List<SessionDot> = dots.toList()

    fun size(): Int = dots.size

    fun clear() {
        dots.clear()
    }

    companion object {
        /**
         * Web parity reapPendingDots: `now - t >= pollMs + graceMs` where
         * pollMs = survey.intervalMs (default 20 000, floor 2 000) and the
         * grace is 8 000 — i.e. 28 s on stock settings. Callers that expose an
         * interval setting pass `intervalMs + 8_000` explicitly.
         */
        const val DEFAULT_TIMEOUT_MS = 28_000L
    }
}