// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * Grid fill colouring — a faithful port of app.js `cellColor()`.
 *
 * Four overlay modes (the web client's "Layers" control):
 *  - STATUS    : categorical palette colour per served status (default; the only
 *                mode that carries meaning — coverage ladder).
 *  - EFFECTIVE : quality 0..3 → red…green ramp (how well proven).
 *  - SIGNAL    : max RSSI -118…-45 dBm → red…green ramp (how strong).
 *  - PINGAGE   : age of the last hearing → strong → faded slate (freshness).
 *
 * Colour is presentation only. The app NEVER upgrades a cell's status locally.
 */
enum class OverlayMode { STATUS, EFFECTIVE, SIGNAL, PINGAGE }

object Overlay {

    const val RSSI_WEAK = -118.0
    const val RSSI_STRONG = -45.0
    const val AGE_FRESH = 0L
    const val AGE_STALE = 48L * 3600L * 1000L

    /** Spectrum ramps (app.js SPECTRUM): rg = red→green, rb = red→blue. */
    val SPECTRUM_RG = "#e74c3c" to "#27ae60"
    val SPECTRUM_RB = "#e74c3c" to "#2e86de"

    const val STALE_FILL = "#73a3b8"   // rgba(148,163,184,0.45) flattened

    data class Fill(val color: String, val opacity: Double?)

    fun fill(
        cell: GridCell,
        mode: OverlayMode,
        palette: Map<Int, String> = StatusPalette.DEFAULT,
        spectrum: Pair<String, String> = SPECTRUM_RG,
        nowMs: Long = 0L,
    ): Fill {
        val base = palette[cell.status] ?: StatusPalette.FALLBACK
        return when (mode) {
            OverlayMode.STATUS -> Fill(base, cell.opacity)
            OverlayMode.EFFECTIVE -> {
                val t = (cell.quality.coerceIn(0, 3)) / 3.0
                Fill(hexLerp(spectrum.first, spectrum.second, t), cell.opacity)
            }
            OverlayMode.SIGNAL -> {
                val r = cell.maxRssi ?: return Fill(base, cell.opacity)
                val t = ((r - RSSI_WEAK) / (RSSI_STRONG - RSSI_WEAK)).coerceIn(0.0, 1.0)
                Fill(hexLerp(spectrum.first, spectrum.second, t), cell.opacity)
            }
            OverlayMode.PINGAGE -> {
                val ts = cell.lastTs
                if (ts <= 0L) return Fill(base, cell.opacity)
                val age = nowMs - ts
                when {
                    age <= AGE_FRESH -> Fill(spectrum.second, cell.opacity)
                    age >= AGE_STALE -> Fill(STALE_FILL, 0.45)
                    else -> {
                        val t = 1.0 - ((age - AGE_FRESH).toDouble() / (AGE_STALE - AGE_FRESH).toDouble())
                        Fill(hexLerp(spectrum.first, spectrum.second, t), cell.opacity)
                    }
                }
            }
        }
    }

    /**
     * app.js hexLerp — linear interpolation between two #rrggbb colours.
     *
     * Matches the web client's `Math.round` (not truncation), and returns the
     * VALID side when one input is malformed so a bad colour can never blank a cell.
     */
    fun hexLerp(a: String, b: String, tRaw: Double): String {
        val t = tRaw.coerceIn(0.0, 1.0)
        val ca = parse(a)
        val cb = parse(b)
        if (ca == null && cb == null) return a
        if (ca == null) return b
        if (cb == null) return a
        val r = Math.round(ca[0] + (cb[0] - ca[0]) * t).coerceIn(0, 255)
        val g = Math.round(ca[1] + (cb[1] - ca[1]) * t).coerceIn(0, 255)
        val bl = Math.round(ca[2] + (cb[2] - ca[2]) * t).coerceIn(0, 255)
        return "#%02x%02x%02x".format(r, g, bl)
    }

    private fun parse(hex: String): IntArray? {
        val h = hex.removePrefix("#")
        if (h.length != 6) return null
        return try {
            intArrayOf(
                h.substring(0, 2).toInt(16),
                h.substring(2, 4).toInt(16),
                h.substring(4, 6).toInt(16),
            )
        } catch (e: NumberFormatException) { null }
    }
}

/**
 * The dashed session route: the trail the client actually drove.
 *
 * RULE (user 2026-09-29, web client `refreshSessionPath`): only GENUINE session
 * dots are strung together — heard/third-party dots (`HEARD`, the "radio"
 * source in the web client) are excluded, because they carry another node's
 * position and produced erroneous node-to-node lines. Co-travel dots stay in
 * the route: they ARE the client's own ping dots (own GPS), just promoted pink
 * by the server's later co-travel verdict (web parity: promotion never removes
 * a dot from the path). The route is drawn only once at least two session dots
 * exist.
 */
object RoutePath {

    /** Session dots eligible for the route (everything except HEARD). */
    fun sessionPoints(dots: List<SessionDot>): List<Pair<Double, Double>> =
        dots.filter { it.kind != DotKind.HEARD }.map { it.lat to it.lon }

    /** Coordinates for the LineString, or null when there is nothing to draw. */
    fun coordinates(dots: List<SessionDot>): List<Pair<Double, Double>>? {
        val pts = sessionPoints(dots)
        return if (pts.size >= 2) pts else null
    }
}