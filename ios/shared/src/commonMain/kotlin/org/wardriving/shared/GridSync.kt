// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.shared

/**
 * Grid delta-sync state machine (t_4665d77a).
 *
 * `?since=` only reports cells with NEW dots, so a delta poll can never see
 * (a) freshness decay — a cell's status/opacity aging with no new data, or
 * (b) disappearance — a cell's dots aging out of the window. The periodic
 * FULL resync backstop is therefore load-bearing, not optional: it replaces
 * the whole index, re-basing decay and dropping aged-out cells.
 *
 * Mode decision:
 *  - FULL when there is no cursor (cold start / missing / corrupt), when
 *    the cursor is stale (> [STALE_MS] old), or when the backstop interval
 *    has elapsed since the last full resync.
 *  - DELTA otherwise: send `?since=<cursor>` + `If-None-Match` (stored
 *    ETag, only valid for the exact cursor it was captured under).
 *
 * On a 200 delta, the cursor advances to the poll-start instant (not the
 * response instant: dots arriving mid-request must still be picked up by
 * the next delta). On a 304, nothing advances — the stored copy is already
 * current for that cursor. On a failed fetch, nothing changes.
 *
 * Persisted per server alongside DotSyncSpool's ack frontier:
 * [serialize] / [restore] round-trip cursor + last-full + ETag.
 */
class GridSyncState(
    var cursorMs: Long = 0L,
    var lastFullMs: Long = 0L,
    var etag: String? = null,
) {
    enum class Mode { FULL, DELTA }

    data class Plan(val mode: Mode, val sinceMs: Long, val ifNoneMatch: String?)

    fun plan(nowMs: Long): Plan {
        if (cursorMs <= 0L || nowMs - cursorMs > STALE_MS || lastFullMs <= 0L ||
            nowMs - lastFullMs >= BACKSTOP_MS) {
            return Plan(Mode.FULL, 0L, null)
        }
        return Plan(Mode.DELTA, cursorMs, etag)
    }

    /** A 200 full response: index replaced wholesale; cursor re-based. */
    fun onFullSuccess(pollStartedMs: Long) {
        cursorMs = pollStartedMs
        lastFullMs = pollStartedMs
        etag = null // ETag is only meaningful under a specific `since=`.
    }

    /** A 200 delta response: upsert merged; cursor advances to poll start. */
    fun onDeltaSuccess(pollStartedMs: Long, newEtag: String?) {
        cursorMs = pollStartedMs
        etag = newEtag
    }

    /** A 304: no change, no cursor advance, keep the stored ETag. */
    fun onNotModified() { /* deliberately no-op */ }

    /** "cursorMs|lastFullMs|etag" — durable per-server store. */
    fun serialize(): String = "$cursorMs|$lastFullMs|${etag ?: ""}"

    companion object {
        /** Full-resync backstop interval (2–5 min window; 3 min). */
        const val BACKSTOP_MS: Long = 180_000L
        /** A cursor older than this is trusted no longer → full fetch. */
        const val STALE_MS: Long = 30L * 60_000L

        fun restore(serialized: String?): GridSyncState {
            if (serialized.isNullOrBlank()) return GridSyncState()
            val parts = serialized.split("|")
            if (parts.size != 3) return GridSyncState()
            val cursor = parts[0].toLongOrNull() ?: return GridSyncState()
            val lastFull = parts[1].toLongOrNull() ?: return GridSyncState()
            return GridSyncState(cursor, lastFull, parts[2].ifEmpty { null })
        }
    }
}
