// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import org.wardriving.core.net.Ladder
import org.wardriving.core.net.LadderRefreshPolicy

/**
 * The one Android ladder-refresh entry point, shared by the survey service
 * (TTL tick inside the 15 s poll loop, session start, network reconnect) and
 * MainActivity's launch fetch — both go through here instead of duplicating
 * fetch logic, and both read the single TTL constant
 * [Ladder.REFRESH_TTL_MS] via the shared [policy].
 *
 * Last-good retention (LADDER_REFRESH_POLICY.md §3): [ServerApi.fetchLadder]
 * returns null on any failure or invalid payload, and this helper only
 * assigns [LiveState.ladder] on a valid payload — a failed fetch leaves the
 * previous order/green_set (or [Ladder.DEFAULT] bootstrap) untouched and does
 * not advance the policy timestamp.
 */
object LadderRefresh {

    /** Process-wide policy state: TTL / force / in-flight / last-success. */
    val policy = LadderRefreshPolicy()

    /** Record a forced refetch (network reconnect); consumed by the next fetch that starts. */
    fun requestForce() = policy.requestForce()

    /**
     * Attempt one ladder fetch through the policy. Returns true when a valid
     * payload was applied. No-op (returns false) when the TTL window has not
     * expired and [force] is false, or when a fetch is already in flight.
     */
    suspend fun refresh(api: ServerApi, force: Boolean = false, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!policy.beginFetch(nowMs, force)) return false
        val fetched = runCatching { api.fetchLadder() }.getOrNull()
        val applied = fetched != null
        if (applied) {
            LiveState.ladder = fetched!!
            LiveState.notifyChanged()
        }
        policy.completeFetch(nowMs, applied)
        return applied
    }
}
