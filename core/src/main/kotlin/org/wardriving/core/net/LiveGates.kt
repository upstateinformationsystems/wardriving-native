// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * Pure gates for the live WS feed (web `handleLiveEvent` parity; iOS commit
 * 54536cf `LiveGates`; Android port t_73627c08). Lives in the shared core so
 * every platform and the plain-JVM tests drive the SAME gate — a green dot
 * means "the server proved our packet over RF" on iOS, Android and web alike.
 *
 * The self-echo rule lives HERE: web's `isServerRfConfirm` means an app's own
 * /api/report echo (src=="app") never counts as trigger 1; only an RF hear
 * (trigger 1), a recon/observer relay (trigger 2) or a server_ack with a
 * listener (trigger 3) may green a dot — and only for OUR packets.
 */
object LiveGates {

    /** serverBase -> ws(s) URL: https->wss, http->ws, path /ws. */
    fun liveURL(base: String): String? {
        val b = if (base.endsWith("/")) base.dropLast(1) else base
        return when {
            b.startsWith("https://") -> "wss://" + b.removePrefix("https://") + "/ws"
            b.startsWith("http://") -> "ws://" + b.removePrefix("http://") + "/ws"
            else -> null
        }
    }

    /**
     * Web's confirmation gate — the three triggers, same order and conditions
     * as web and iOS (`SurveyController.handleLive`):
     *   1. heard + src=="rf" + actor==me      (server ear heard us by RF)
     *   2. heard + recon/observer relay        (another node relayed our ping)
     *   3. server_ack + actor==me + listener   (ear affirmed one of our reports)
     * [me] and [listener] are u32 node numbers (post [NodeIds.unsigned]).
     */
    fun shouldConfirm(
        type: String,
        src: String,
        role: String?,
        actorIsMe: Boolean,
        listener: Long?,
        me: Long,
    ): Boolean {
        if (!actorIsMe || (type != "heard" && type != "server_ack")) return false
        if (src == "rf") return true
        if ((src == "obs" || role == "recon" || role == "observer") &&
            listener != null && listener != me
        ) {
            return true
        }
        return type == "server_ack" && listener != null
    }
}
