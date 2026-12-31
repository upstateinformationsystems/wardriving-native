// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import org.wardriving.core.LadderOrder
import org.wardriving.core.net.GridCell
import org.wardriving.core.net.Journal
import org.wardriving.core.net.Ladder
import org.wardriving.core.net.MeshNode
import org.wardriving.core.net.OverlayMode
import org.wardriving.core.net.SessionDot

/**
 * Process-wide live state shared by the foreground service (producer) and the
 * activity/map (consumer). Deliberately tiny and lock-free: every field is
 * @Volatile and listeners are called on whatever thread mutated it — the UI
 * re-renders defensively.
 *
 * Mirrors the web client's module-level globals (_gridIndex, clientPositions,
 * gridState.overlay, activePalette, clientLog) with a single writer (the FGS).
 */
object LiveState {

    @Volatile var gridCells: List<GridCell> = emptyList()
    @Volatile var ladder: LadderOrder = Ladder.DEFAULT
    @Volatile var dots: List<SessionDot> = emptyList()
    @Volatile var nodes: List<MeshNode> = emptyList()
    @Volatile var livePosition: Pair<Double, Double>? = null
    @Volatile var gpsAccuracyM: Float? = null
    @Volatile var gpsLocked: Boolean = false

    /**
     * Follow-me (web client `followMe`): when true the camera re-centres on the
     * phone's fix, jitter-gated (>10 m move, FollowGate). Non-persisted — the
     * web client resets it to OFF after every reload; on radio connect the app
     * auto-enables it like `setFollowMe(true, 3)`.
     */
    @Volatile var followEnabled: Boolean = false

    /**
     * Fit whole-node-area toggle (non-persisted, like [followEnabled]). When
     * true the map is framed to show every mesh node; the button reads "Fit on".
     * Mutual-exclusive with followEnabled — Fit shows the whole area, Follow
     * tracks the phone.
     */
    @Volatile var fitEnabled: Boolean = false

    /** Map presentation (web client: gridState.overlay + activePalette). */
    @Volatile var overlayMode: OverlayMode = OverlayMode.STATUS
    @Volatile var paletteName: String = "default"

    /**
     * Paired radio's node number (unsigned uint32) once the handshake lands —
     * written by the FGS whenever it reads `myNodeNum()`, nulled on disconnect.
     * The leaderboard's `me=` prefers this over the client_id.
     */
    @Volatile var selfNodeNum: Long? = null

    /** Human-readable connection state. */
    @Volatile var connection: String = "disconnected"
    @Volatile var channelSlot: Int = -1
    @Volatile var queueCount: Int = 0

    /** Dot-archive spool rows waiting on the server's ack (drawer "Pending sync"). */
    @Volatile var pendingDotCount: Int = 0
    /** Exception band age in whole minutes (0 = not stalled): set by the FGS
     *  from the spool's stallInfo — the chip calls out ONLY past the ~10-cycle
     *  gate (Gregory 2026-11-27), a syncing backlog stays silent. */
    @Volatile var dotsStallMin: Int = 0

    /// P36 server health/version pill (web /api/health 15 s poll parity).
    @Volatile var serverOk: Boolean = false
    @Volatile var serverVersion: String? = null
    /** Server rejected our reports with 401 — the API key is missing or wrong. */
    @Volatile var authError: Boolean = false
    /** Why there is no fix yet: 'waiting', 'denied', 'no providers', etc. */
    @Volatile var gpsNote: String = ""
    @Volatile var lastDecision: String = ""
    /**
     * TX-not-attempted error (no radio/no channel/bridge down). This is DISTINCT
     * from a red Drop dot: red = "ping was sent but got no relay", while txError
     * = "ping could NOT be sent at all". The user must see this visible error,
     * not just a log line. Web parity: app.js setRadioStatus shows "⛔ Wardriving
     * channel missing — location blocked". Auto-clears after 10s.
     */
    @Volatile var txError: String? = null

    /**
     * Read-only LoRa-equivalence alignment (web client `radioSettingsCheck`
     * parity). true = the radio's air settings match the wardriving mesh, or we
     * simply don't know yet (silent until a LoRa config is read). false = a
     * VERIFIED mismatch — surfaced as a warning; the app never auto-fixes it.
     */
    @Volatile var radioAligned: Boolean = true
    /** Short human reason for the last non-aligned verdict ("" when aligned). */
    @Volatile var radioAlignmentNote: String = ""

    /** Rolling event log (clientLog analog), shown in the Journal sheet. */
    val journal = Journal()

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    fun notifyChanged() {
        for (l in listeners) {
            try { l() } catch (t: Throwable) {
                android.util.Log.e("Wardriving", "listener failed", t)
            }
        }
    }

    fun log(message: String) {
        journal.add(message, System.currentTimeMillis())
    }

    fun updateGrid(cells: List<GridCell>) {
        // t_81acbbea battery/CPU hygiene (poll-path gate): the server re-stamps
        // last_ts + time-decays opacity every poll even on passive/smart modes,
        // so a raw list comparison flips on EVERY tick. The render side already
        // gates via MapController.setIfChanged, but updateGrid still fired
        // notifyChanged() each poll → listener fan-out + downstream re-encode
        // of unchanged cells. Gate on a VISIBLE-diff fingerprint (mirrors iOS
        // GridRow visibleOpacity ==: cell_x/cell_y/status/clamped-opacity/
        // coTravelOnly/geometry; last_ts + raw opacity excluded) so decay-only
        // churn is a no-op and only a real paint change notifies.
        val fp = gridVisibleFingerprint(cells)
        if (fp == lastGridFingerprint) {
            gridCells = cells   // keep fresh data (popups/dots read last_ts/opacity)
            return              // but no notify: nothing visible changed
        }
        lastGridFingerprint = fp
        gridCells = cells
        notifyChanged()
    }

    @Volatile private var lastGridFingerprint: String? = null

    /**
     * Render-visible identity of a cell list (iOS GridRow == parity). Excludes
     * last_ts and raw decayed opacity (server churns both every poll); opacity
     * is clamped through the web-parity painter formula and quantized to 1/128,
     * so meaningful fades still flip while ±0.001/min decay does not.
     */
    private fun gridVisibleFingerprint(cells: List<GridCell>): String {
        val sb = StringBuilder(cells.size * 24)
        for (c in cells) {
            // iOS parity: (min(0.8, max(0.10, opacity)) * 128).rounded() / 128
            val vis = kotlin.math.round(minOf(0.8, maxOf(0.10, c.opacity)) * 128) / 128.0
            sb.append(c.cellX).append(',')
              .append(c.cellY).append(',')
              .append(c.status).append(',')
              .append(vis).append(',')
              .append(if (c.isCoTravelOnly) 1 else 0).append(',')
              .append(c.swLat ?: 0.0).append(',')
              .append(c.swLon ?: 0.0).append(',')
              .append(c.cellSize).append(';')
        }
        return sb.toString()
    }

    fun updateDots(d: List<SessionDot>) {
        dots = d
        notifyChanged()
    }

    fun updateNodes(n: List<MeshNode>) {
        nodes = n
        notifyChanged()
    }

    fun setConnection(state: String, slot: Int = channelSlot) {
        connection = state
        channelSlot = slot
        if (!state.startsWith("connected")) {
            // A lost link must not leave a stale alignment warning on screen.
            radioAligned = true
            radioAlignmentNote = ""
            // …nor a stale node number (the next radio may be a different node).
            selfNodeNum = null
        }
        notifyChanged()
    }

    fun setOverlay(mode: OverlayMode) {
        overlayMode = mode
        log("overlay → ${mode.name.lowercase()}")
        notifyChanged()
    }

    fun setPalette(name: String) {
        paletteName = name
        log("palette → $name")
        notifyChanged()
    }
}