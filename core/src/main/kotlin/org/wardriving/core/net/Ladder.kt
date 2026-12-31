// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import org.wardriving.core.LadderOrder

/**
 * Server-authoritative ladder config — GET /api/ladder returns
 * `{"green_set":[1,8],"name":"green_top","order":[0,10,3,2,6,7,5,9,8,1]}`.
 *
 * The client must NEVER hard-code the order or the green set (CLOUD rule in the
 * web client): the server may ship `teal_top` on the bench, which changes both.
 * These defaults mirror the shipping `green_top`.
 *
 * Refresh policy (LADDER_REFRESH_POLICY.md, iOS `Ladder` parity): a TTL of
 * [REFRESH_TTL_MS] measured from the last *successful* fetch, plus forced
 * refetches on reconnect / session start. A failed, empty, or malformed fetch
 * changes nothing — the last-good ladder stays live.
 */
object Ladder {

    /** The one Android TTL constant (300 s, matching iOS `Ladder.REFRESH_TTL`). */
    const val REFRESH_TTL_MS = 300_000L

    /**
     * Shipping default = green_top:
     * DROP < CO_TRAVEL(skip) < DEAD/TX/DISC/TRACE < RX < YELLOW < TEAL < GREEN.
     *
     * Status 10 (CO_TRAVEL) sits at rank 1 — just above DROP and below every real
     * observation — because it is skip-like: it must never outrank a cell that was
     * actually heard. Mirrors the live `/api/ladder` order served since v158.
     */
    val DEFAULT: LadderOrder = LadderOrder(
        name = "green_top",
        order = listOf(0, 10, 3, 2, 6, 7, 5, 9, 8, 1),
        greenSet = setOf(1, 8),   // BIDIR(1) + TEAL(8) — RX(cyan) and CO_TRAVEL(10) are NOT proven
    )

    /**
     * Parse a /api/ladder payload from raw decoded values (numbers as [Number],
     * strings/booleans/null as-is; `null` list = field missing, not an array).
     *
     * Returns null on any rejection — callers must keep the last-good ladder.
     * Validation (policy §4, iOS `Ladder.parse` + strengthening):
     *  - `order` missing or empty → reject; `green_set` missing → reject.
     *  - Empty `green_set` is valid; `name` is advisory only (unknown/missing OK).
     *  - Every entry must be an integral number in `0..10` (non-integer, string,
     *    boolean, or out-of-range → reject). Duplicate `order` entries → reject;
     *    duplicate `green_set` entries are set semantics (deduped).
     */
    fun parse(
        name: String?,
        order: List<Any?>?,
        greenSet: List<Any?>?,
    ): LadderOrder? {
        if (order.isNullOrEmpty() || greenSet == null) return null
        val parsedOrder = ArrayList<Int>(order.size)
        for (v in order) {
            val n = asStatus(v) ?: return null
            parsedOrder.add(n)
        }
        if (parsedOrder.toSet().size != parsedOrder.size) return null
        val parsedGreen = HashSet<Int>()
        for (v in greenSet) {
            parsedGreen.add(asStatus(v) ?: return null)
        }
        return LadderOrder(
            name = name?.takeIf { it.isNotEmpty() } ?: DEFAULT.name,
            order = parsedOrder,
            greenSet = parsedGreen,
        )
    }

    /** Typed-Int convenience over [parse]; null = rejected payload. */
    fun fromJson(
        name: String?,
        order: List<Int>?,
        greenSet: List<Int>?,
    ): LadderOrder? = parse(name, order?.map { it as Any? }, greenSet?.map { it as Any? })

    private fun asStatus(v: Any?): Int? {
        if (v !is Number) return null
        val d = v.toDouble()
        if (d != kotlin.math.floor(d)) return null
        val i = d.toInt()
        if (d != i.toDouble()) return null
        return i.takeIf { it in 0..10 }
    }

    /**
     * Green rule fallback when no ladder has been fetched yet: exactly the
     * shipping green_set. (Confirmed against the live server 2026-10-22:
     * green_set=[1,8].)
     */
    const val GREEN_FALLBACK_BIDIR = 1
    const val GREEN_FALLBACK_TEAL = 8
}

/**
 * Pure, injectable TTL / force / in-flight refresh policy (iOS `LadderState`
 * parity). Thread-safety is the caller's job (single poll loop + callback
 * launches funnel through one helper); state is intentionally plain fields.
 *
 * Invariants:
 *  - `lastSuccessfulFetchAtMs` advances ONLY on a valid apply
 *    ([completeFetch] with `applied = true`); failures never starve a retry.
 *  - At/after TTL expiry (`now - lastSuccessfulFetchAtMs >= REFRESH_TTL_MS`)
 *    the next check fetches; inside the TTL it does not (unless forced).
 *  - Before any success, a fetch is always attempted (bootstrap defaults
 *    keep the map alive meanwhile).
 *  - At most one fetch in flight; a second attempt (even forced) is refused
 *    and a pending force set while in flight survives until a fetch starts.
 */
class LadderRefreshPolicy {

    /** Time of the last valid apply, or null if no fetch has ever succeeded. */
    var lastSuccessfulFetchAtMs: Long? = null
        private set

    private var inFlight = false
    private var refreshForced = false

    /** Mark a forced refetch (reconnect / session start); consumed by the next fetch that starts. */
    fun requestForce() {
        refreshForced = true
    }

    fun isInFlight(): Boolean = inFlight

    /** Should a fetch start at [nowMs]? Pure check, no state change. */
    fun shouldFetch(nowMs: Long, force: Boolean = false): Boolean {
        if (inFlight) return false
        if (force || refreshForced) return true
        val last = lastSuccessfulFetchAtMs ?: return true
        return nowMs - last >= Ladder.REFRESH_TTL_MS
    }

    /**
     * Gate a fetch attempt. Returns true and marks a fetch in flight when one
     * should start; false (no state change, pending force preserved) when a
     * fetch is already in flight or the TTL window has not expired.
     */
    fun beginFetch(nowMs: Long, force: Boolean = false): Boolean {
        if (inFlight) return false
        if (!shouldFetch(nowMs, force)) return false
        inFlight = true
        refreshForced = false
        return true
    }

    /** Close a fetch started by [beginFetch]; only a valid apply advances the timestamp. */
    fun completeFetch(nowMs: Long, applied: Boolean) {
        inFlight = false
        if (applied) lastSuccessfulFetchAtMs = nowMs
    }
}
