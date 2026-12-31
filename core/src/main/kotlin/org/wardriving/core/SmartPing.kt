// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

/**
 * Pure smart-ping decision — faithful Kotlin port of the web client's
 * `smartPingDecision` + `smartGateNext`/`smartGateBlocks` (app.js lines 239-315).
 *
 * The decision is keyed on the CELL WE ARE IN (not the 3x3), user's rule:
 *   not green        -> ping ("refresh")   (uncovered: fill it)
 *   green but aging  -> ping ("refresh")   (old green: re-prove it)
 *   green and fresh  -> skip  ("covered")  (new green: stop pinging)
 *   cell unknown     -> discovery floor    (never starve the unknown)
 *
 * A ping re-proves the cell we are in, so old green -> new green -> skip: the
 * loop self-terminates. Neighbours never force a ping (spec O3 revised 2026-10-06).
 */

/** A cell's green + freshness, as seen from the loaded grid index. */
data class CellView(
    val green: Boolean,
    val greenTs: Long,   // proven_ts (epoch-ms); 0 = unknown/never
    val rank: Int,
)

/**
 * What a NON-ping decision means for the map (Gregory 2026-11-29 fix): the
 * paint layer must consume this classification instead of re-deriving "which
 * reason gets a dot" from reason strings. The field-report bug: iOS mapped
 * every non-black/non-white reason (incl. "fixed"/"floor") to pink skipOther,
 * so smart-OFF painted pink breadcrumbs every sub-floor tick.
 *
 *  - NONE      -> no dot at all. Smart OFF (fixed cadence has no skip concept:
 *                 the timer IS the schedule), or session-start hold.
 *  - PENDING   -> TX is imminent, the countdown is merely draining (floor /
 *                 fixed-nodata waiting / refresh-wait / discovery-wait /
 *                 unknown-wait). No dot: painting a "declined" breadcrumb for
 *                 a wait that ends in a send is the two-clock inconsistency
 *                 behind the pink-dot confusion.
 *  - COVERED   -> black dot: declined because the cell is fully verified.
 *  - UTILIZATION -> white dot: declined by the channel-congestion gate.
 */
enum class DotSkip { NONE, PENDING, COVERED, UTILIZATION }

/** The outcome of one decision: ping now, and why (for logs / skip-dot colour). */
data class PingDecision(
    val ping: Boolean,
    val reason: String,
) {
    companion object {
        val REASON_FIXED = "fixed"
        val REASON_UTILIZATION = "utilization"
        val REASON_SESSION_START = "session-start"
        val REASON_FIXED_NODATA = "fixed-nodata"
        val REASON_FLOOR = "floor"
        val REASON_REFRESH = "refresh"
        val REASON_COVERED = "covered"
        val REASON_DISCOVERY = "discovery"
        val REASON_UNKNOWN = "unknown"

        /**
         * The ONE source of truth for skip-dot painting (all three clients).
         * Smart-off decisions never paint (NONE) regardless of reason; a ping
         * decision never paints (caller checks `ping` first, but we classify
         * ping-true reasons as NONE anyway so misuse is still safe).
         */
        fun classify(reason: String, smartEnabled: Boolean): DotSkip {
            if (!smartEnabled) return DotSkip.NONE
            return when (reason) {
                REASON_COVERED -> DotSkip.COVERED
                REASON_UTILIZATION -> DotSkip.UTILIZATION
                REASON_FLOOR, REASON_FIXED_NODATA, REASON_REFRESH,
                REASON_DISCOVERY, REASON_UNKNOWN -> DotSkip.PENDING
                else -> DotSkip.NONE   // fixed (smart off), session-start, unknown-token
            }
        }
    }
}

/** Inputs to the pure decision. Every field optional so tests inject only what matters. */
data class PingDecisionInput(
    val smartEnabled: Boolean? = null,
    val nowMs: Long? = null,
    val lastPingAtMs: Long? = null,
    val gateBlocks: Boolean = false,
    val current: CellView? = null,
    val gridHasData: Boolean? = null,
    val backoffMs: Long? = null,           // progressive-ladder wait (from SmartBackoff)
    val sessionStart: Boolean = false,
    val cfg: SmartConfig = SmartConfig(),
)

object SmartPing {
    /** app.js smartPingDecision — pure: same inputs, same decision every time. */
    fun decide(input: PingDecisionInput): PingDecision {
        val cfg = input.cfg
        val now = input.nowMs ?: 0L
        val last = input.lastPingAtMs ?: 0L
        val since = now - last
        val enabled = input.smartEnabled ?: cfg.enabled

        if (!enabled) {
            return PingDecision(since >= cfg.intervalFloorMs, PingDecision.REASON_FIXED)
        }
        if (input.gateBlocks) return PingDecision(false, PingDecision.REASON_UTILIZATION)

        // Session-start: a FRESH page load / fresh device connection re-proves the
        // cell we are in with ONE poll at the ramp base — the single case where a
        // green+fresh cell still polls (user 2026-10-06). One-shot.
        if (input.sessionStart && since >= cfg.intervalFloorMs) {
            return PingDecision(true, PingDecision.REASON_SESSION_START)
        }

        val wait = input.backoffMs ?: (cfg.discoveryFloorMs)
        // No grid data at all -> plain fixed interval, NOT the slower discovery floor.
        if (input.gridHasData == false) {
            return PingDecision(since >= wait, PingDecision.REASON_FIXED_NODATA)
        }
        if (since < cfg.intervalFloorMs) return PingDecision(false, PingDecision.REASON_FLOOR)

        val cur = input.current
        if (cur != null) {
            if (!cur.green) return PingDecision(since >= wait, PingDecision.REASON_REFRESH)
            val agedOut = (now - cur.greenTs) > cfg.agingWindowMs
            if (agedOut) return PingDecision(true, PingDecision.REASON_REFRESH)
            return PingDecision(false, PingDecision.REASON_COVERED)
        }
        return if (since >= wait)
            PingDecision(true, PingDecision.REASON_DISCOVERY)
        else
            PingDecision(false, PingDecision.REASON_UNKNOWN)
    }
}

/** Hysteresis gate state (mirrors the server's metrics.UtilizationGate). */
data class UtilizationGateState(
    val paused: Boolean = false,
    val lastPct: Int? = null,   // last channel utilization (%) reading
    val lastTs: Long? = null,   // epoch-ms of that reading
)

object ChannelUtilizationGate {
    /**
     * app.js smartGateNext — returns the next gate state. A null/NaN reading is
     * ignored (state unchanged).
     */
    fun next(state: UtilizationGateState?, chUtilPct: Int?, cfg: SmartConfig, nowMs: Long): UtilizationGateState {
        val st = state ?: UtilizationGateState()
        if (chUtilPct == null) return st
        val v = chUtilPct
        if (java.lang.Double.isNaN(v.toDouble())) return st
        val pause = cfg.pauseThresholdPct
        val resume = java.lang.Math.min(cfg.resumeThresholdPct, pause)
        var paused = st.paused
        if (!paused && v >= pause) paused = true
        else if (paused && v <= resume) paused = false
        return UtilizationGateState(paused, v, nowMs)
    }

    /**
     * app.js smartGateBlocks — whether the gate should HOLD pings. Paused AND the
     * reading is fresh. FAILS OPEN on unknown/stale (never silence the client when
     * we cannot see the channel).
     */
    fun blocks(state: UtilizationGateState?, cfg: SmartConfig, nowMs: Long): Boolean {
        val st = state ?: return false
        val ts = st.lastTs ?: return false
        if (nowMs - ts > cfg.staleAfterMs) return false
        return st.paused
    }
}