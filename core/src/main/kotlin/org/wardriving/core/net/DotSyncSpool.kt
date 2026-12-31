// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * Durable offline spool for the dot archive (design D1/D6; iOS reference
 * DotSyncSpool, wardriving-native aab3870, PROD-proven 2026-11-25).
 *
 * Every painted session dot (ALL kinds — purple hears included, D1) is
 * enqueued here whenever the paint funnel runs, so a long drive's whole dot
 * history survives airplane mode, reboots, crashes and app kills until the
 * server ACKs it. Pure: no I/O — the platform supplies load/save
 * (SharedPreferences on Android), same injection pattern as [PendingReports].
 *
 * Wire shape (a row is a Map for the platform's JSON encoder):
 *   dot_id   stable per (cell, kind): c<latE6>_x<lonE6>_<hex> — re-visits and
 *            rung transitions of the SAME cell+kind dedupe server-side
 *            (INSERT OR IGNORE on UNIQUE(client_id, dot_id)).
 *   kind     wire color hex (server derives tier from it).
 *   count    times seen; first_ts/last_ts the sighting span.
 *   dot_ids  folded rows only: EVERY raw dot_id this row aggregates. The server
 *            stores one row but ACKs every id, so the trim frontier survives a
 *            fold pass.
 *   srv      server base the row belongs to (multi-region partition).
 *
 * Rules (mirror the Swift harness, scripts/dotsync_spool_harness.swift):
 *  - fold gate 400 with LATCH: once the total queue ever crosses [COALESCE_AT],
 *    every later enqueue re-folds (a 30-min drive keeps folding as dots add);
 *  - fold by CELL only (kind-independent buckets); same place re-visited
 *    (pending->acked->confirmed) IS the redundancy;
 *  - head row keeps the FIRST identity (kind/dot_id), rank rides the MAX tier
 *    seen (higher rank wins count merge), spans merge;
 *  - cap 2,000 rows, evict-oldest (drop-oldest like PendingReports);
 *  - markAcked trims a row only when EVERY id it carries is acked (partial
 *    acks keep the row); rows of OTHER servers are never touched.
 *
 * Exception band (Gregory 2026-11-27, iOS Parity DotSyncSpool parity): a
 * pending backlog that syncs inside ~10 cycles is NORMAL, silent state — the
 * drawer row carries it. The CALLING-OUT surface (banner/chip) opens only
 * when ATTEMPTED cycles keep returning zero acks: a band anchored at the last
 * successful ack (or the first failure when no ack ever landed), minutes read
 * from band age, durable across relaunches via the [meta]/[setMeta] pair (NOT
 * inside the rows list — fold coalescing would destroy it).
 */
class DotSyncSpool(
    private val load: () -> List<Map<String, Any?>>,
    private val save: (List<Map<String, Any?>>) -> Unit,
    private val latched: () -> Boolean,
    private val setLatched: (Boolean) -> Unit,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val meta: () -> Map<String, Any?> = { emptyMap() },
    private val setMeta: (Map<String, Any?>) -> Unit = {},
) {
    companion object {
        const val COALESCE_AT = 400
        const val CAP = 2000
        /// Exception gate: fire only after this many ATTEMPTED sync cycles with
        /// zero acks (60 s cadence ⇒ ~10 min). Any smaller backlog is silent.
        const val EXCEPTION_THRESHOLD = 10L
    }

    fun all(): List<Map<String, Any?>> = load()

    fun size(): Int = load().size

    /** Durable fold latch: once the spool ever crossed the fold gate it stays folded. */
    fun foldLatched(): Boolean = latched()

    /**
     * Enqueue one wire row's CURRENT state (idempotent server-side, so
     * re-sending on every paint pass is free). Folds (latched) when the total
     * queue is over the gate. The platform supplies the STABLE wire dot_id
     * (iOS SessionDot.dotId: "p<pktId>" when a packet id exists — it survives
     * rung transitions — else the round4 cell + kind hex). lat/lon arrive raw
     * and are canonicalized to the cell lattice; `cell` rides along for fold
     * bookkeeping only (the server computes its own grid cell from the wire
     * lat/lon).
     */
    fun enqueueRow(row: Map<String, Any?>, srv: String) = enqueueRows(listOf(row), srv)

    /**
     * Batch form of [enqueueRow] (iOS `DotSyncSpool.enqueue([DotSyncRow])`
     * parity, aab3870): the paint funnel hands ALL changed dots of one pass
     * over at once. The per-row form reloaded + rewrote the WHOLE durable
     * spool (JSON) for every changed dot — a latched drive keeps ~thousands
     * of folded rows in the store, so a paint pass cost O(dots × rows) JSON
     * churn. One load, append all (identical per-row normalization), ONE
     * latch check + coalesce + save. Byte-identical to sequential enqueueRow
     * calls: intermediate SharedPreferences states are unobservable, the
     * latch is sticky, and coalesce is idempotent + associative per cell
     * (proved by differential test, DotSyncSpoolBatchTest).
     */
    fun enqueueRows(rows: List<Map<String, Any?>>, srv: String) {
        if (rows.isEmpty()) return
        val q = load().toMutableList()
        for (row in rows) {
            val clat = truncate4(dbl(row, "lat"))
            val clon = truncate4(dbl(row, "lon"))
            val merged = LinkedHashMap<String, Any?>(row)
            merged["lat"] = clat
            merged["lon"] = clon
            merged["srv"] = srv
            merged["cell"] = cellOf(clat, clon)
            q.add(merged)
        }
        if (q.size > COALESCE_AT) setLatched(true)
        val out = if (latched()) coalesce(q, srv) else q
        save(if (out.size > CAP) out.subList(out.size - CAP, out.size).toList() else out)
    }

    /**
     * Convenience: enqueue one painted dot whose wire dot_id is the round4
     * cell + kind hex (the pktId-stable form is the caller's `enqueueRow`).
     */
    fun enqueue(
        lat: Double,
        lon: Double,
        kindHex: String,
        ts: Long,
        srv: String,
        count: Long = 1,
        firstTs: Long = ts,
        lastTs: Long = ts,
    ) = enqueueRow(
        mapOf(
            "dot_id" to dotIdFor(lat, lon, kindHex),
            "ts" to ts, "lat" to lat, "lon" to lon, "kind" to kindHex,
            "count" to count, "first_ts" to firstTs, "last_ts" to lastTs,
        ),
        srv,
    )

    /**
     * Fold same-cell rows for [srv] in ONE pass (pure). Head keeps the first
     * identity; counts + spans merge; tier is implicit in the head kind hex.
     * `ackedIds` carry every raw dot_id ever folded (never discarded), so
     * markAcked's trim frontier survives fold passes. Rows for other servers
     * pass through untouched.
     */
    fun coalesce(qIn: List<Map<String, Any?>>, srv: String): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>(qIn.size)
        val slotOf = HashMap<String, Int>() // cell -> index in out
        for (row in qIn) {
            if (str(row, "srv") != srv) {
                out.add(row)
                continue
            }
            val cell = str(row, "cell").ifEmpty { cellOf(dbl(row, "lat"), dbl(row, "lon")) }
            val idx = slotOf[cell]
            if (idx == null) {
                slotOf[cell] = out.size
                // seed the ack-id ledger with this row's own id (+ prior fold's)
                val prior = strList(row, "acked_ids")
                val id = str(row, "dot_id")
                val ids = LinkedHashSet<String>()
                if (id.isNotEmpty()) ids.add(id)
                ids.addAll(prior)
                out.add(merge(row, ids.toList(), null))
            } else {
                out[idx] = merge(out[idx], strList(row, "acked_ids") + str(row, "dot_id"), row)
            }
        }
        return out
    }

    /**
     * Next flush batch for [srv] (wire payload, no routing key). limit caps the
     * batch; TAIL-preferred — the freshest rows flush first, so a fold that
     * lands at the end of a long spool is never starved behind the front.
     */
    fun batch(srv: String, limit: Int = 200): Pair<String?, List<Map<String, Any?>>> {
        val session = load().firstOrNull { str(it, "srv") == srv }
            ?.get("session_id")?.toString()
        val rows = load().asReversed().filter { str(it, "srv") == srv }
            .take(limit).reversed().map { item ->
                // NOTE: lat/lon must ship as RAW stored doubles — the server
                // computes the grid cell itself (grid_cell(lat, lon)); a
                // pre-rounded value could shift a borderline dot into the
                // wrong cell. dot_id/cell stay round4-canonical.
                val out = linkedMapOf<String, Any?>(
                    "dot_id" to str(item, "dot_id"),
                    "ts" to num(item, "ts"),
                    "lat" to dbl(item, "lat"),
                    "lon" to dbl(item, "lon"),
                    "kind" to str(item, "kind"),
                    "count" to num(item, "count"),
                    "first_ts" to num(item, "first_ts"),
                    "last_ts" to num(item, "last_ts"),
                )
                // THE JOIN KEY (dot-only model, Gregory 2026-12-07): the mesh
                // packet id this dot's survey ping carried. The server grades the
                // dot via an exact pkt_id match against a retained hearing — ship
                // it or the dot can never climb to green server-side. Absent for
                // dots that never had a packet (guid-registration rows).
                item["pkt_id"]?.let { out["pkt_id"] = it }
                val ids = strList(item, "acked_ids")
                if (ids.isNotEmpty()) out["dot_ids"] = ids
                out
            }
        return session to rows
    }

    /**
     * Trim frontier: drop rows whose dots the server acked. A row goes only
     * when EVERY id it carries (its own dot_id + every folded id) is acked.
     * Other-server rows never move.
     */
    fun markAcked(ids: Set<String>, srv: String): Int {
        var trimmed = 0
        val keep = ArrayList<Map<String, Any?>>()
        for (row in load()) {
            val mine = rowBelongs(row, srv)
            val list = if (strList(row, "acked_ids").isEmpty()) listOf(str(row, "dot_id"))
            else strList(row, "acked_ids")
            if (mine && list.isNotEmpty() && list.all { ids.contains(it) }) trimmed++
            else keep.add(row)
        }
        save(keep)
        return trimmed
    }

    /** Rows the flush has never been told the server has (display of pending). */
    fun pending(srv: String): Int = load().count { rowBelongs(it, srv) }

    // ---- exception band (iOS Parity.swift DotSyncSpool parity) -------------
    //
    // meta keys (durable, out-of-band from the rows): "syncOk" = epoch s of the
    // last acked batch (absent/0 = never acked), "stall" = epoch s band start
    // (absent = not stalled). lastSyncOkAt() anchors a band at the last ack,
    // or at its own first failure when no ack has ever landed.

    private fun syncOkAt(): Long = num(meta(), "syncOk")

    private fun stallAt(): Long = num(meta(), "stall")

    /** Band anchor: last ack, or the first failure when never acked. */
    private fun lastSyncOkAt(): Long = maxOf(syncOkAt(), stallAt())

    private fun storeMeta(syncOk: Long, stall: Long?) {
        val m = LinkedHashMap<String, Any?>()
        if (syncOk > 0) m["syncOk"] = syncOk
        if (stall != null) m["stall"] = stall
        setMeta(m)
    }

    /** Successful ack batch: closes the exception, band and all. */
    fun markOk() = storeMeta(now(), null)

    /**
     * One flush cycle's outcome. rows>0 with zero acks = failed cycle
     * (escalate; band anchored at max(existing stall, last ack)); acks = close;
     * a rows==0 probe (empty backlog / route not open) is NOT a cycle and
     * never escalates.
     */
    fun noteAttempt(rows: Int, acked: Int) {
        if (acked > 0) {
            markOk()
            return
        }
        if (rows <= 0) return
        storeMeta(syncOkAt(), maxOf(stallAt().takeIf { it > 0 } ?: now(), lastSyncOkAt()))
    }

    /**
     * Backlog fully drained with no ack since the band opened (or ever): end
     * the band, so a fresh backlog after a clean slate starts its own ~10-min
     * band instead of inheriting stale age.
     */
    fun resetIfDrained() {
        val stall = stallAt()
        if (stall == 0L || syncOkAt() >= stall) return
        storeMeta(syncOkAt(), null)
    }

    /**
     * Callout truth: (pending count, whole minutes since the anchor) only while
     * STALLED, dots are actually pending, and the band ran its full threshold
     * of cycles. null = stay silent.
     */
    fun stallInfo(pendingCount: Int): Pair<Int, Int>? {
        if (stallAt() == 0L) return null
        if (pendingCount <= 0) return null
        val age = now() - lastSyncOkAt()
        if (age < EXCEPTION_THRESHOLD * 60) return null
        return pendingCount to maxOf(1, (age / 60).toInt())
    }

    // ---- internal ----------------------------------------------------------

    private fun rowBelongs(row: Map<String, Any?>, srv: String) = str(row, "srv") == srv

    /** head = existing slot row; other = row being folded into it. */
    private fun merge(
        head: Map<String, Any?>,
        foldIds: List<String>,
        other: Map<String, Any?>?,
    ): Map<String, Any?> {
        val ids = LinkedHashSet<String>()
        ids.addAll(strList(head, "acked_ids"))
        if (str(head, "dot_id").isNotEmpty()) ids.add(str(head, "dot_id"))
        ids.addAll(foldIds.filter { it.isNotEmpty() })
        val hCnt = num(head, "count")
        val hFirst = num(head, "first_ts")
        val hLast = num(head, "last_ts")
        val hTs = num(head, "ts")
        val oCnt = if (other == null) 0L else num(other, "count")
        val oFirst = if (other == null) Long.MAX_VALUE else num(other, "first_ts")
        val oLast = if (other == null) Long.MIN_VALUE else num(other, "last_ts")
        val oTs = if (other == null) Long.MIN_VALUE else num(other, "ts")
        val oIsBiggerTier = other != null && kindRank(str(other, "kind")) > kindRank(str(head, "kind"))
        val out = LinkedHashMap<String, Any?>(head)
        out["count"] = hCnt + oCnt
        out["first_ts"] = minOf(hFirst, oFirst)
        out["last_ts"] = maxOf(hLast, oLast)
        out["ts"] = maxOf(hTs, oTs)
        if (oIsBiggerTier) {
            // rank rides the head: a higher-tier sighting of the same cell wins
            // the identity (kind + dot_id) the server's tier table sees.
            out["kind"] = str(other!!, "kind")
            out["dot_id"] = str(other, "dot_id")
            out["lat"] = other["lat"]
            out["lon"] = other["lon"]
            // THE JOIN KEY rides the winning identity too (dot-only, 2026-12-07):
            // the server grades by pkt_id, so the folded row must carry the
            // packet id of the sighting whose kind/dot_id now represent the cell.
            other["pkt_id"]?.let { out["pkt_id"] = it }
        }
        out["acked_ids"] = ids.toList()
        return out
    }

    // stable per (cell, kind); the server's UNIQUE(client_id, dot_id) dedupes
    // re-visit/rung re-sends, so enqueueing the same dot every paint pass is free.
    fun dotIdFor(lat: Double, lon: Double, kindHex: String): String {
        // iOS SessionDot.dotId parity: Swift Int() TRUNCATES toward zero, so the
        // bucket must truncate too — a round() would shift dots sitting in the
        // upper half of a 1e-4° cell to a different dot_id on one platform.
        val e6 = { v: Double -> v.times(1e4).toLong().toString() }
        return "c${e6(lat)}_x${e6(lon)}_${kindHex.trimStart('#')}"
    }

    /**
     * GUID v2 (dev tree 2026-11-28, board t_db1a19b3): mint the per-ping guid —
     * 8 random hex chars + the version-suffix token "1" (9 chars, legal server
     * grammar [A-Za-z0-9_-]{8,64}). No '.' or '|' is constructible, so a
     * coordinate CANNOT ride the wire inside a guid. The "1" suffix is
     * Gregory's ruling (2026-11-28): the guid carries its own format version so
     * future mints can evolve without a server fork. Coordinates travel
     * INTERNET-side only (/api/dots registration) BEFORE the radio send; the
     * sender must fail closed if that registration is not acked.
     */
    fun surveyGuid(): String {
        val rnd = java.security.SecureRandom()
        return buildString(9) {
            repeat(8) { append(HEX[rnd.nextInt(16)]) }
            append('1')
        }
    }

    private val HEX = "0123456789abcdef".toCharArray()

    private fun cellOf(lat: Double, lon: Double): String {
        val e4 = { v: Double -> v.times(1e4).toLong().toString() }
        return "x${e4(lat)}_y${e4(lon)}"
    }

    private fun kindRank(hex: String): Int {
        // Tier ladder by wire color (parity with the server tier table):
        // higher = stronger evidence. Unknown colors rank below known ones.
        return when (hex.lowercase().trimStart('#')) {
            StatusPalette.Dots.GRAY.removePrefix("#") -> 0      // pending
            StatusPalette.Dots.PINK.removePrefix("#") -> 1     // cotravel/skip
            StatusPalette.Dots.RED.removePrefix("#") -> 2       // drop
            StatusPalette.Dots.CYAN.removePrefix("#") -> 3      // acked
            StatusPalette.Dots.TEAL.removePrefix("#") -> 4      // obs teal
            StatusPalette.Dots.YELLOW.removePrefix("#") -> 5    // obs yellow
            StatusPalette.Dots.PURPLE.removePrefix("#") -> 6    // heard
            StatusPalette.Dots.BLACK.removePrefix("#") -> 7     // covered
            StatusPalette.Dots.WHITE.removePrefix("#") -> 8     // congested
            StatusPalette.Dots.GREEN.removePrefix("#") -> 9     // server-confirmed
            else -> -1
        }
    }

    /** 1e-4° lattice, TRUNCATION (Swift Int() parity; see dotIdFor). */
    private fun truncate4(v: Double): Double = v.times(1e4).toLong() / 1e4

    private fun str(m: Map<String, Any?>, k: String): String = m[k] as? String ?: ""

    private fun num(m: Map<String, Any?>, k: String): Long = (m[k] as? Number)?.toLong() ?: 0L

    private fun dbl(m: Map<String, Any?>, k: String): Double = (m[k] as? Number)?.toDouble() ?: 0.0

    private fun strList(m: Map<String, Any?>, k: String): List<String> {
        val v = m[k] ?: return emptyList()
        if (v is List<*>) return v.mapNotNull { it as? String }
        return emptyList()
    }
}

/** Standalone mint (stateless — same grammar rules documented on
 *  DotSyncSpool.Companion.surveyGuid: 8 hex + '1' version token). */
object SurveyGuid {
    private val HEX = "0123456789abcdef".toCharArray()
    private val rnd = java.security.SecureRandom()
    fun mint(): String {
        val g = StringBuilder(9)
        repeat(8) { g.append(HEX[rnd.nextInt(16)]) }
        g.append('1')
        return g.toString()
    }
}
