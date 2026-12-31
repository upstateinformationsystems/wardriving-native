// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * Coverage-status colours — a direct port of app.js `PALETTES` (default set).
 * The app paints the SERVED status; this is presentation only, never a decision.
 *
 * Status ladder (server): 0 DROP · 10 CO-TRAVEL (pink, skip-like) · 2 TX ·
 * 3 DEAD (grey) · 6 DISC (purple, discovered/answered) · 7 TRACE ·
 * 5 RX (cyan) · 9 OBS_YELLOW · 8 OBS_TEAL · 1 BIDIR (green) ·
 * 11 STD — standard position, no dot-grade fix (pale #9db4c0, every palette).
 * Names locked to server STATUS_NAME (coverage.py:47) + app.js:589-594.
 *
 * Status 10 (CO_TRAVEL, v158 server change 2026-10-24): cells whose dots trace to
 * a co-travelling partner. It is SKIP-LIKE — rank 1, just above DROP, never
 * proven — so it must be painted (pink) rather than dropped or shown as unknown.
 */
object StatusPalette {

    val DEFAULT: Map<Int, String> = mapOf(
        1 to "#1e7e34",   // BIDIR — proven two-way (green)
        5 to "#17a2b8",   // RX — heard by the server ear (cyan)
        2 to "#fd7e14",   // TX
        3 to "#6c757d",   // DISC
        6 to "#6f42c1",
        7 to "#20c997",
        8 to "#0d9488",
        9 to "#fadb14",
        10 to "#ff69b4",  // CO_TRAVEL — dots trace to a co-travelling partner (skip-like)
        0 to "#bd2130",   // DROP
        11 to "#9db4c0",  // STD — standard position (no dot-grade fix)
    )

    const val FALLBACK = "#6c757d"

    /** CO_TRAVEL (status 10) — skip-like, drawn as a DOT, never a cell fill. */
    const val COTRAVEL = "#ff69b4"

    /**
     * Legend DISPLAY order — rainbow spectrum (red→yellow→green→teal→cyan→
     * violet→magenta, achromatic tail last), top row to bottom row.
     *
     * This is the DISPLAY axis only. The promotion RANK axis is the server's
     * confirmation ladder (GET /api/ladder `order`) and is deliberately NOT
     * used for legend layout — the two arrays are different axes and must not
     * be conflated (kanban t_ef511d76). Web pins the identical row order in
     * index.html's `.legend` block; tests on both surfaces fail together on drift.
     */
    val LEGEND_DISPLAY: List<Int> = listOf(0, 9, 1, 8, 5, 6, 10, 3, 11)

    /** app.js PALETTES — colour-blind-safe sets plus mono. */
    val PALETTES: Map<String, Map<Int, String>> = mapOf(
        "default" to DEFAULT,
        "deuteranopia" to mapOf(
            1 to "#0072b2", 5 to "#56b4e9", 2 to "#e69f00", 3 to "#999999",
            6 to "#cc79a7", 7 to "#009e73", 10 to "#ff69b4", 0 to "#d55e00",
            11 to "#9db4c0",
        ),
        "protanopia" to mapOf(
            1 to "#0072b2", 5 to "#56b4e9", 2 to "#e69f00", 3 to "#999999",
            6 to "#aa4499", 7 to "#44aa99", 10 to "#ff69b4", 0 to "#882255",
            11 to "#9db4c0",
        ),
        "tritanopia" to mapOf(
            1 to "#0072b2", 5 to "#66ccee", 2 to "#ee6677", 3 to "#999999",
            6 to "#aa3377", 7 to "#228833", 10 to "#ff69b4", 0 to "#ccbb44",
            11 to "#9db4c0",
        ),
        "mono" to mapOf(
            1 to "#111111", 5 to "#555555", 2 to "#888888", 3 to "#bbbbbb",
            6 to "#333333", 7 to "#666666", 10 to "#ff69b4", 0 to "#dd0000",
            11 to "#9db4c0",
        ),
    )

    val PALETTE_NAMES: List<String> = PALETTES.keys.toList()

    fun palette(name: String): Map<Int, String> = PALETTES[name] ?: DEFAULT

    fun color(status: Int, palette: Map<Int, String> = DEFAULT): String =
        palette[status] ?: FALLBACK

    /** Human labels for the legend (status ladder). Radio-procedure naming
     *  (Gregory 2026-11-07): Roger = received/proven at HQ, Copy = relayed,
     *  Oscar Mike = moving, Intercept = foreign traffic, Drop = failed. */
    fun label(status: Int): String = when (status) {
        1 -> "Roger — Headquarters (server heard, proven)"
        8 -> "Roger — Recon (observer-confirmed)"
        5 -> "Copy — Relay (acked via relay)"
        9 -> "Oscar Mike — Mobile Recon (both moving)"
        6 -> "Intercept — Other Node (foreign traffic)"
        2 -> "TX — routed into mesh (legacy)"
        3 -> "DEAD — heard, not re-broadcast"
        10 -> "Co-travel — skip"
        11 -> "STD — Standard position (no dot-grade fix)"
        0 -> "Drop — unconfirmed"
        else -> "status $status"
    }

    /** Session-dot colours (app.js DOT_*). */
    object Dots {
        const val GRAY = "#9aa0a6"     // sent, no response yet
        const val PURPLE = "#b388ff"   // heard by a third party at this spot
        const val CYAN = "#17a2b8"     // acked
        const val GREEN = "#1e7e34"    // server-confirmed
        const val RED = "#bd2130"      // no relay / timeout
        const val BLACK = "#000000"    // smart skip: already covered (green)
        const val WHITE = "#ffffff"    // smart skip: channel congested
        const val LIVE = "#4169e1"     // live position dot
        const val PINK = "#ff69b4"     // co-travel promotion (skip-like)
        // Observer tiers (user model 2026-10-28): pair confirmed server-side.
        // Both moving -> YELLOW; either stationary / independent hop -> TEAL.
        // Same hues as the server StatusPalette + web client DOT_TEAL/DOT_YELLOW.
        const val TEAL = "#0d9488"
        const val YELLOW = "#fadb14"
    }
}