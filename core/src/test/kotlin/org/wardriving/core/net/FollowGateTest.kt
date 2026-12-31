// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Port of the web client's tests/test_follow_jitter.py — camera must not pulse. */
class FollowGateTest {

    @Test
    fun `stationary jitter stays under the move gate`() {
        // Two fixes 3 m apart (typical stationary GPS wobble): no re-centre.
        val cam = 43.0 to -79.0
        val moved = FollowGate.distanceM(cam.first, cam.second, 43.00002, -79.00003)
        assertTrue(moved < FollowGate.MIN_MOVE_M, "3 m wobble should be sub-threshold (got ${"%.1f".format(moved)} m)")
        assertFalse(FollowGate.shouldEaseToMap(cam.first, cam.second, cam.first + 0.00002, cam.second + 0.00003, armed = false))
    }

    @Test
    fun `real movement crosses the gate`() {
        val cam = 43.0 to -79.0
        // ~150 m north: well beyond 10 m.
        val moved = FollowGate.distanceM(cam.first, cam.second, cam.first + 0.0015, cam.second)
        assertTrue(moved > FollowGate.MIN_MOVE_M, "150 m should cross the gate (got ${"%.0f".format(moved)} m)")
        assertTrue(FollowGate.shouldEaseToMap(cam.first, cam.second, cam.first + 0.0015, cam.second, armed = false))
    }

    @Test
    fun `armed always eases even when stationary`() {
        val cam = 43.0 to -79.0
        assertTrue(FollowGate.shouldEaseToMap(cam.first, cam.second, cam.first, cam.second, armed = true))
    }

    @Test
    fun `no camera anchor always eases`() {
        assertTrue(FollowGate.shouldEaseToMap(null, null, 43.0, -79.0, armed = false))
    }

    @Test
    fun `distance is symmetric and zero at the same point`() {
        assertEquals(0.0, FollowGate.distanceM(43.0, -79.0, 43.0, -79.0), 1e-9)
        val a = FollowGate.distanceM(43.0, -79.0, 43.5, -79.5)
        val b = FollowGate.distanceM(43.5, -79.5, 43.0, -79.0)
        assertEquals(a, b, 1e-9)
    }
}
