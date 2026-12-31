// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

/**
 * Smart progressive backoff — pure port of the web client's `smartBackoff`
 * ladder + `resetBackoff` / `backoffTrack` / `backoffStepOnPoll` (app.js
 * lines 147-225, spec docs/SMART_PING.md).
 *
 * Non-green polling slows geometrically while an area stays unconfirmed and snaps
 * back the moment it progresses (or we leave the anchored 3x3 block). Ladder:
 * min(intervalFloorMs * 3^step, backoffCapMs) -> 20/60/180/540/1620/3600 s.
 *
 * CRITICAL SEMANTIC (user 2026-10-06): a FULL ladder reset (step 0, anchor +
 * cycle rank cleared, "since last ping" zeroed) is called on a FRESH PAGE LOAD
 * and a FRESH DEVICE CONNECTION — DELIBERATELY NOT on a mere device reconnect or
 * background resume. Reconnecting must not undo ramp progress already earned in a
 * non-green area. The platform decides WHICH reset to call from its own lifecycle
 * event (fresh connect vs background-resume); this class exposes both, and the
 * caller must invoke [fullReset] on fresh-load/connect and
 * [reconnectPreservingRamp] on background-resume.
 */
data class SmartBackoff(
    val step: Int = 0,
    val ax: Int? = null,
    val ay: Int? = null,
    val lastRank: Int? = null,
    val lastPollRank: Int? = null,
    val lastPingAtMs: Long = 0L,
    val sessionStart: Boolean = true,
) {
    /** min(floor * 3^step, cap) — the geometric ladder (app.js backoffDelayMs). */
    fun delayMs(cfg: SmartConfig): Long {
        var scaled = cfg.intervalFloorMs
        var i = 0
        while (i < step) {
            if (scaled >= cfg.backoffCapMs) break
            scaled *= 3L
            if (scaled > cfg.backoffCapMs) { scaled = cfg.backoffCapMs }
            i++
        }
        return scaled
    }

    // ---- reset semantics ----

    /** step -> 0 (ladder base), no anchor/cycle-rank clearing (app.js backoffResetStep). */
    fun resetStep(): SmartBackoff = if (step == 0) this else SmartBackoff(ax = ax, ay = ay, lastRank = lastRank)

    /**
     * FULL ladder reset — step 0, anchor + cycle rank cleared, lastPingAtMs zeroed,
     * one-shot session-start armed. ONLY on fresh page load / fresh device connect
     * (app.js resetBackoff). NOT on background resume.
     */
    fun fullReset(reason: String = ""): SmartBackoff = SmartBackoff()

    /**
     * Background-resume / device-reconnect — must NOT reset the ladder (user
     * 2026-10-06). Keeps step, anchor, cycle rank, lastPingAtMs; does NOT arm
     * session-start (that is for a genuinely fresh connect).
     */
    fun reconnectPreservingRamp(): SmartBackoff =
        SmartBackoff(step, ax, ay, lastRank, lastPollRank, lastPingAtMs, false)

    // ---- movement + progress tracking (app.js backoffTrack) ----

    /**
     * cx,cy = current grid cell; rank = its status rank. Mirror of app.js
     * backoffTrack:
     *  - no anchor yet -> set anchor + lastRank, KEEP step (return unchanged)
     *  - left the 3x3  -> resetStep("moved"), re-anchor, lastPollRank=null
     *  - rank rose     -> resetStep("progress")  (progress toward green resets in place)
     *  - else          -> lastRank := rank (unconditionally, per source)
     */
    fun track(cx: Int, cy: Int, rank: Int): SmartBackoff {
        val anchorX = ax
        val anchorY = ay
        if (anchorX == null || anchorY == null) {
            return SmartBackoff(step, cx, cy, rank, lastPollRank, lastPingAtMs, sessionStart)
        }
        val movedFar = abs(cx - anchorX) > 1 || abs(cy - anchorY) > 1
        if (movedFar) {
            return SmartBackoff(0, cx, cy, rank, null, lastPingAtMs, sessionStart)
        }
        val stepped = if (rank > (lastRank ?: 0)) 0 else step
        return SmartBackoff(stepped, anchorX, anchorY, rank, lastPollRank, lastPingAtMs, sessionStart)
    }

    /**
     * Judge the PREVIOUS poll cycle: if the rank did not rise since the last
     * poll, that cycle changed nothing -> step the ladder up (app.js
     * backoffStepOnPoll).
     */
    fun stepOnPoll(rank: Int, cfg: SmartConfig): SmartBackoff {
        if (lastPollRank == null) return SmartBackoff(step, ax, ay, lastRank, rank, lastPingAtMs, sessionStart)
        if (rank > lastPollRank) {
            // progress -> reset (rank rose since last poll)
            return SmartBackoff(0, ax, ay, lastRank, rank, lastPingAtMs, sessionStart)
        }
        val nextStep = if (delayMs(cfg) < cfg.backoffCapMs) step + 1 else step
        return SmartBackoff(nextStep, ax, ay, lastRank, rank, lastPingAtMs, sessionStart)
    }

    // ---- Smart-OFF freeze + wait floor (Gregory 2026-12-12: "if smarting is
    // disabled the time should be at a max of 20s (the configured usual timer)")
    //
    // Web parity reference: app.js runs the ladder (backoffTrack +
    // backoffStepOnPoll inside smartTick) ONLY while smartCfg.enabled is true,
    // and the Smart-OFF countdown shows survey.nextDue = now + intervalMs.
    // Native used to violate both: tick() stepped the ladder on every
    // fixed-cadence ping (inflating the displayed wait to the 60-min cap and
    // poisoning the ramp on re-enable), and the countdown reported the ladder
    // wait even with Smart off. These helpers are the single expression of
    // the rule for both native clients.

    /**
     * Wait until the next ping, honouring the Smart switch: the geometric
     * ladder while Smart is ON, the configured usual timer
     * ([SmartConfig.intervalFloorMs], 20 s) while OFF — the ladder must never
     * leak into a displayed wait while Smarting is disabled.
     */
    fun nextWaitMs(cfg: SmartConfig, smartEnabled: Boolean): Long =
        if (smartEnabled) delayMs(cfg) else cfg.intervalFloorMs

    /**
     * [track] gated on the Smart switch: while Smart is OFF the ladder is
     * FROZEN (web parity — smartTick never runs). Moving around with Smart
     * off must not re-anchor; the frozen anchor going stale is what resets
     * the ramp when Smart is switched back on in a new area.
     */
    fun trackIfEnabled(cx: Int, cy: Int, rank: Int, smartEnabled: Boolean): SmartBackoff =
        if (smartEnabled) track(cx, cy, rank) else this

    /**
     * [stepOnPoll] gated on the Smart switch: fixed-cadence pings while
     * Smart is OFF must not grow the ladder (they used to inflate it
     * 20→60→…→3600 s across an OFF session).
     */
    fun stepOnPollIfEnabled(rank: Int, cfg: SmartConfig, smartEnabled: Boolean): SmartBackoff =
        if (smartEnabled) stepOnPoll(rank, cfg) else this

    private fun abs(v: Int): Int = if (v < 0) -v else v
}

/** A status rank order supplied by /api/ladder (never hard-coded in prod). */
data class LadderOrder(
    val name: String,
    val order: List<Int>,     // status -> index (ascending rank)
    val greenSet: Set<Int>,   // statuses considered "green"/proven
) {
    fun rankOf(status: Int): Int {
        val i = order.indexOf(status)
        return if (i >= 0) i else 0
    }
    fun isGreen(status: Int): Boolean = status in greenSet
}

/**
 * Pure, injectable config for smart ping — mirrors app.js smartCfg defaults
 * (interval 20 s, discovery 60 s, cap 60 min, aging 30 min, hysteresis 25/18,
 * stale 5 min).
 */
data class SmartConfig(
    // smart ping default ON (Gregory 2026-10-31: avoid unnecessary
    // mesh pings — ladder backoff is the ethical default everywhere)
    val enabled: Boolean = true,
    val intervalFloorMs: Long = 20_000L,
    val discoveryFloorMs: Long = 60_000L,
    val backoffCapMs: Long = 3_600_000L,
    val agingWindowMs: Long = 1_800_000L,
    val pauseThresholdPct: Int = 25,
    val resumeThresholdPct: Int = 18,
    val staleAfterMs: Long = 300_000L,
)