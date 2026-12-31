// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * Follow-me camera gate (native port of the web client's tests/test_follow_jitter.py).
 *
 * The web client (v149) learned that the fix stream jitters several metres every
 * few seconds while stationary, and easing the camera to EVERY fix made the map
 * pulse endlessly. The camera moves only when the adopted position has actually
 * moved — more than [MIN_MOVE_M] from the current camera centre — or when framing
 * is armed (the first fix after the user enables follow, or on radio connect).
 */
object FollowGate {
    /** Metres of real movement required to re-centre the camera (web FOLLOW_MIN_MOVE_M). */
    const val MIN_MOVE_M: Double = 10.0

    private const val EARTH_R_M = 6371000.0

    /** Great-circle distance in metres (haversine, web distanceM). */
    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val rad = Math.PI / 180.0
        val dLat = (lat2 - lat1) * rad
        val dLon = (lon2 - lon1) * rad
        val a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0) +
            Math.cos(lat1 * rad) * Math.cos(lat2 * rad) * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0)
        return 2.0 * EARTH_R_M * Math.asin(Math.sqrt(a))
    }

    /**
     * Whether the camera should ease to (lat, lon).
     * - armed (first fix after enabling follow / radio connect): always, it frames the view;
     * - no camera anchor yet: always;
     * - otherwise only when the fix moved more than [minM] metres from the camera centre.
     */
    fun shouldEaseToMap(
        camLat: Double?, camLon: Double?,
        lat: Double, lon: Double,
        armed: Boolean,
        minM: Double = MIN_MOVE_M,
    ): Boolean {
        if (armed) return true
        if (camLat == null || camLon == null) return true
        return distanceM(camLat, camLon, lat, lon) > minM
    }
}
