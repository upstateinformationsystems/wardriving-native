// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import org.json.JSONObject
import org.wardriving.core.net.LiveGates
import org.wardriving.core.net.SessionDots

/**
 * JSON-event front for the live confirm path (t_73627c08). Maps one WS frame
 * (iOS `SurveyController.handleLive` parity) onto the pure core gate
 * ([LiveGates.shouldConfirm]) + [SessionDots.markServerConfirmed], so the
 * whole behaviour is plain-JVM unit-testable (LiveFeedGateTest) with the real
 * org.json — no Robolectric needed.
 *
 * Returns whether the grid must refresh (web refreshes on EVERY ladder event
 * of a known type, even foreign ones — parity) and how many dots went green.
 */
object LiveFeedGate {

    data class Outcome(val refresh: Boolean, val confirmed: Int)

    /** [me] = our unsigned node number, null until the radio handshake lands.
     *  [onTapback] = observer-side transmitter hook for `tapback_direction`
     *  frames (P15, web app.js:2007-2016): the SERVER chose the glyph, we are
     *  only the transmitter — the callback is where the connected-guarded
     *  `sendReaction` ride happens (SurveyForegroundService wires it). */
    fun handleEvent(
        ev: JSONObject,
        me: Long?,
        dots: SessionDots,
        onTapback: (glyph: String, replyId: Long) -> Unit = { _, _ -> },
    ): Outcome {
        val type = ev.optString("type")
        if (type == "batch") {
            var refresh = false
            var confirmed = 0
            val arr = ev.optJSONArray("events")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val child = arr.optJSONObject(i) ?: continue
                    val o = handleEvent(child, me, dots, onTapback)
                    refresh = refresh || o.refresh
                    confirmed += o.confirmed
                }
            }
            return Outcome(refresh, confirmed)
        }
        if (type == "tapback_direction") {
            // Web app.js:2007-2016: guard on glyph + reply_id present (the
            // connected-guard sits on the transmitter side). No grid refresh
            // — the web tapback branch does not call refreshGrid.
            val glyph = ev.optString("glyph").takeIf { it.isNotEmpty() }
            val replyId = if (ev.has("reply_id") && !ev.isNull("reply_id"))
                runCatching { ev.getLong("reply_id") }.getOrNull() else null
            if (glyph != null && replyId != null) onTapback(glyph, replyId)
            return Outcome(false, 0)
        }
        if (type != "heard" && type != "server_ack") return Outcome(false, 0)
        // iOS order parity: the grid refreshes on every ladder event BEFORE
        // any actor gating (foreign hears still mean fresh coverage server-side).
        val obs = ev.optJSONObject("obs")
        if (me == null || obs == null) return Outcome(true, 0)
        val actorIsMe = optU32(obs, "actor_node") == me
        val listener = optU32(obs, "listener_node")
        val src = obs.optString("src")
        val role = optStr(obs, "observer_role")
        if (!LiveGates.shouldConfirm(type, src, role, actorIsMe, listener, me)) {
            return Outcome(true, 0)
        }
        val n = dots.markServerConfirmed(
            pktId = optU32(obs, "pkt_id"),
            lat = optDouble(obs, "lat"),
            lon = optDouble(obs, "lon"),
        )
        return Outcome(true, n)
    }

    /**
     * P20 (web app.js:511-535): https / proxied (tailnet serve/funnel) bases
     * expose /ws SAME-ORIGIN — [LiveGates.liveURL] already builds that. A
     * DIRECT http base does NOT serve /ws on the REST port: the server
     * announces the real WS port as `ws_port` on GET {base}/api/health
     * (single source of truth, wardriving/app.py:751). Before discovery
     * lands (null) fall back to the same-origin guess, exactly like the web
     * client holding the default port until health responds.
     */
    fun liveURLWithWsPort(base: String, wsPort: Int?): String? {
        if (wsPort != null && wsPort in 1..65535 && base.startsWith("http://")) {
            val host = base.removePrefix("http://").substringBefore('/').substringBefore(':')
            return "ws://$host:$wsPort/ws"
        }
        return LiveGates.liveURL(base)
    }

    /** The `ws_port` key of a GET /api/health body (web `h && h.ws_port`). */
    fun wsPortFromHealth(health: JSONObject): Int? =
        if (health.has("ws_port") && !health.isNull("ws_port"))
            runCatching { health.getInt("ws_port") }.getOrNull()?.takeIf { it in 1..65535 }
        else null

    /** u32 JSON field (may exceed Int) → Long, or null when absent/null. */
    private fun optU32(o: JSONObject, k: String): Long? =
        if (o.has(k) && !o.isNull(k)) runCatching { o.getLong(k) }.getOrNull() else null

    private fun optStr(o: JSONObject, k: String): String? =
        if (o.has(k) && !o.isNull(k)) o.optString(k) else null

    private fun optDouble(o: JSONObject, k: String): Double? =
        if (o.has(k) && !o.isNull(k)) runCatching { o.getDouble(k) }.getOrNull()?.takeIf { !it.isNaN() } else null
}
