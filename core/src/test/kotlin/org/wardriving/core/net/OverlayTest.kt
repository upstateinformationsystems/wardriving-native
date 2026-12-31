// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OverlayTest {

    private fun cell(
        status: Int = 1,
        quality: Int = 0,
        maxRssi: Double? = null,
        lastTs: Long = 0L,
        opacity: Double = 0.10,
    ) = GridCell(cellX = 0, cellY = 0, status = status, quality = quality, maxRssi = maxRssi, lastTs = lastTs, opacity = opacity)

    // ── STATUS mode: the served status colour, nothing invented ────────────

    @Test
    fun `STATUS mode paints the palette colour for the served status`() {
        assertEquals("#1e7e34", Overlay.fill(cell(status = 1), OverlayMode.STATUS).color)  // BIDIR green
        assertEquals("#17a2b8", Overlay.fill(cell(status = 5), OverlayMode.STATUS).color)  // RX cyan
        assertEquals("#fadb14", Overlay.fill(cell(status = 9), OverlayMode.STATUS).color)  // YELLOW
        assertEquals("#bd2130", Overlay.fill(cell(status = 0), OverlayMode.STATUS).color)  // DROP red
    }

    @Test
    fun `STATUS mode honours the server-supplied cell opacity`() {
        assertEquals(0.4, Overlay.fill(cell(status = 1, opacity = 0.4), OverlayMode.STATUS).opacity)
    }

    @Test
    fun `an unknown status falls back to grey, never to a green`() {
        assertEquals(StatusPalette.FALLBACK, Overlay.fill(cell(status = 42), OverlayMode.STATUS).color)
    }

    @Test
    fun `palette switch changes the colour but not the status meaning`() {
        val mono = StatusPalette.palette("mono")
        assertEquals("#111111", Overlay.fill(cell(status = 1), OverlayMode.STATUS, mono).color)
        // the cell itself is untouched — presentation only
        assertTrue(cell(status = 1).isGreen)
    }

    // ── EFFECTIVE mode: quality 0..3 ramp ──────────────────────────────────

    @Test
    fun `EFFECTIVE ramps quality 0 to 3 across the spectrum`() {
        val lo = Overlay.fill(cell(quality = 0), OverlayMode.EFFECTIVE).color
        val hi = Overlay.fill(cell(quality = 3), OverlayMode.EFFECTIVE).color
        assertEquals(Overlay.SPECTRUM_RG.first, lo)
        assertEquals(Overlay.SPECTRUM_RG.second, hi)
    }

    @Test
    fun `EFFECTIVE clamps out-of-range quality instead of crashing`() {
        assertEquals(Overlay.SPECTRUM_RG.second, Overlay.fill(cell(quality = 9), OverlayMode.EFFECTIVE).color)
        assertEquals(Overlay.SPECTRUM_RG.first, Overlay.fill(cell(quality = -4), OverlayMode.EFFECTIVE).color)
    }

    // ── SIGNAL mode: maxRssi ramp ──────────────────────────────────────────

    @Test
    fun `SIGNAL ramps weak to strong RSSI`() {
        assertEquals(Overlay.SPECTRUM_RG.first, Overlay.fill(cell(maxRssi = Overlay.RSSI_WEAK), OverlayMode.SIGNAL).color)
        assertEquals(Overlay.SPECTRUM_RG.second, Overlay.fill(cell(maxRssi = Overlay.RSSI_STRONG), OverlayMode.SIGNAL).color)
    }

    @Test
    fun `SIGNAL with no RSSI falls back to the status colour`() {
        assertEquals("#1e7e34", Overlay.fill(cell(status = 1, maxRssi = null), OverlayMode.SIGNAL).color)
    }

    // ── PINGAGE mode: freshness ramp ───────────────────────────────────────

    @Test
    fun `PINGAGE paints fresh strong and stale faded`() {
        val now = 1_000_000_000_000L
        val fresh = Overlay.fill(cell(lastTs = now), OverlayMode.PINGAGE, nowMs = now)
        assertEquals(Overlay.SPECTRUM_RG.second, fresh.color)
        val stale = Overlay.fill(cell(lastTs = now - Overlay.AGE_STALE), OverlayMode.PINGAGE, nowMs = now)
        assertEquals(Overlay.STALE_FILL, stale.color)
        assertEquals(0.45, stale.opacity)
    }

    @Test
    fun `PINGAGE with no timestamp falls back to the status colour`() {
        assertEquals("#1e7e34", Overlay.fill(cell(status = 1, lastTs = 0L), OverlayMode.PINGAGE, nowMs = 1L).color)
    }

    // ── hexLerp ────────────────────────────────────────────────────────────

    @Test
    fun `hexLerp interpolates midpoint and clamps t`() {
        assertEquals("#000000", Overlay.hexLerp("#000000", "#ffffff", 0.0))
        assertEquals("#ffffff", Overlay.hexLerp("#000000", "#ffffff", 1.0))
        assertEquals("#7f7f7f", Overlay.hexLerp("#000000", "#ffffff", 0.498))
        assertEquals("#000000", Overlay.hexLerp("#000000", "#ffffff", -5.0))
    }

    @Test
    fun `hexLerp returns the valid side when one colour is malformed`() {
        assertEquals("#123456", Overlay.hexLerp("#123456", "not-a-colour", 0.5))
        assertEquals("#123456", Overlay.hexLerp("zzz", "#123456", 0.5))
    }

    // ── RoutePath: HEARD dots are excluded (the erroneous-lines bug) ────────

    @Test
    fun `route excludes HEARD dots and needs two session dots`() {
        val dots = listOf(
            SessionDot(1.0, 1.0, DotKind.ACKED, 1000L, 1L),
            SessionDot(2.0, 2.0, DotKind.HEARD, 2000L, 2L),
            SessionDot(3.0, 3.0, DotKind.COVERED, 3000L, 3L),
        )
        val coords = assertNotNull(RoutePath.coordinates(dots))
        assertEquals(2, coords.size)
        assertEquals(1.0 to 1.0, coords[0])
        assertEquals(3.0 to 3.0, coords[1])
        assertTrue(coords.none { it.first == 2.0 }, "HEARD dot must not be on the route")
    }

    @Test
    fun `route is null with one session dot even if HEARD dots exist`() {
        val dots = listOf(
            SessionDot(1.0, 1.0, DotKind.ACKED, 1000L, 1L),
            SessionDot(2.0, 2.0, DotKind.HEARD, 2000L, 2L),
        )
        assertNull(RoutePath.coordinates(dots))
    }

    @Test
    fun `route is null when every dot is HEARD`() {
        val dots = listOf(
            SessionDot(1.0, 1.0, DotKind.HEARD, 1000L, 1L),
            SessionDot(2.0, 2.0, DotKind.HEARD, 2000L, 2L),
        )
        assertNull(RoutePath.coordinates(dots))
    }
}