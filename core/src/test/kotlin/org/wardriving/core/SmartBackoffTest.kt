// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SmartBackoffTest {
    private fun cfg() = SmartConfig(intervalFloorMs = 20_000L, backoffCapMs = 3_600_000L)

    @Test
    fun `ladder doubles geometrically to the cap`() {
        val c = cfg()
        assertEquals(20_000L, SmartBackoff(step = 0).delayMs(c))
        assertEquals(60_000L, SmartBackoff(step = 1).delayMs(c))
        assertEquals(180_000L, SmartBackoff(step = 2).delayMs(c))
        assertEquals(540_000L, SmartBackoff(step = 3).delayMs(c))
        assertEquals(1_620_000L, SmartBackoff(step = 4).delayMs(c))
        // step 5 would be 4.86e6 but cap is 3.6e6
        assertEquals(3_600_000L, SmartBackoff(step = 5).delayMs(c))
        assertEquals(3_600_000L, SmartBackoff(step = 9).delayMs(c))
    }

    @Test
    fun `moving outside the 3x3 anchor resets the step`() {
        // anchor first (sets anchor, keeps step per app.js backoffTrack), then move far
        val b = SmartBackoff(step = 3).track(cx = 10, cy = 10, rank = 1).track(13, 10, 1)
        assertEquals(0, b.step)
        assertEquals(13, b.ax)
        assertEquals(10, b.ay)
    }

    @Test
    fun `progress toward green resets the step in place`() {
        val b = SmartBackoff(step = 2).track(cx = 10, cy = 10, rank = 1).track(10, 10, 3)
        assertEquals(0, b.step)
        assertEquals(10, b.ax)   // anchor unchanged
    }

    @Test
    fun `staying in the same cell without progress grows the ladder`() {
        val c = cfg()
        // anchor with rank 1 (no progress yet, step kept from initial)
        val anchored = SmartBackoff(step = 1).track(10, 10, 1)
        assertEquals(1, anchored.step)
        // first poll only records the cycle rank
        val poll1 = anchored.stepOnPoll(1, c)
        assertEquals(1, poll1.step)
        // second no-progress poll steps the ladder up
        val poll2 = poll1.stepOnPoll(1, c)
        assertEquals(2, poll2.step)
    }

    @Test
    fun `stepOnPoll with a rank rise resets`() {
        val c = cfg()
        // establish a ladder + a prior cycle at rank 1
        val b1 = SmartBackoff(step = 3).track(5, 5, 1)
        val b2 = b1.stepOnPoll(1, c)   // records lastPollRank=1
        // this cycle the rank rose to 2 -> reset step
        val b3 = b2.stepOnPoll(2, c)
        assertEquals(0, b3.step)
    }

    @Test
    fun `fullReset clears ladder anchor and cycle and arms sessionStart`() {
        val b = SmartBackoff(step = 4, ax = 1, ay = 2, lastRank = 3, lastPollRank = 3, sessionStart = false)
        val r = b.fullReset()
        assertEquals(0, r.step)
        assertEquals(null, r.ax)
        assertEquals(null, r.ay)
        assertEquals(true, r.sessionStart)
    }

    @Test
    fun `reconnectPreservingRamp keeps the ladder but clears sessionStart`() {
        val b = SmartBackoff(step = 3, ax = 1, ay = 2, lastRank = 2, lastPollRank = 2, sessionStart = true)
        val r = b.reconnectPreservingRamp()
        assertEquals(3, r.step)
        assertEquals(1, r.ax)     // anchor kept
        assertEquals(false, r.sessionStart)   // NOT a fresh connect
    }

    // ── Smart-OFF cadence rule (Gregory 2026-12-12: "if smarting is disabled
    // the time should be at a max of 20s (the configured usual timer)") ──────

    @Test
    fun `nextWaitMs is the 20s floor when smart is off, at ANY ladder step`() {
        val c = cfg()
        // OFF: the configured usual timer — the ladder must never leak in,
        // however high the step had climbed before/during the OFF session.
        assertEquals(20_000L, SmartBackoff(step = 0).nextWaitMs(c, smartEnabled = false))
        assertEquals(20_000L, SmartBackoff(step = 3).nextWaitMs(c, smartEnabled = false))
        assertEquals(20_000L, SmartBackoff(step = 9).nextWaitMs(c, smartEnabled = false))
        // ON: the geometric ladder, unchanged.
        assertEquals(20_000L, SmartBackoff(step = 0).nextWaitMs(c, smartEnabled = true))
        assertEquals(180_000L, SmartBackoff(step = 2).nextWaitMs(c, smartEnabled = true))
        assertEquals(3_600_000L, SmartBackoff(step = 9).nextWaitMs(c, smartEnabled = true))
    }

    @Test
    fun `a smart-off session freezes the ladder (web parity)`() {
        val c = cfg()
        // Simulate an OFF session: 10 fixed-cadence polls in a non-green cell
        // plus movement far from any anchor. None of it may touch the ladder —
        // app.js never runs smartTick (the only ladder writer) while disabled.
        var b = SmartBackoff(step = 2, ax = 5, ay = 5, lastRank = 1, lastPollRank = 1)
        val frozen = b
        repeat(10) {
            b = b.trackIfEnabled(99, 99, 0, smartEnabled = false)    // "moved" away
            b = b.stepOnPollIfEnabled(0, c, smartEnabled = false)    // fixed ping, no progress
        }
        assertEquals(frozen, b)          // step, anchor, cycle rank all untouched
        // Re-enable in the new area: the stale anchor makes the first enabled
        // track reset the ramp (movement), so OFF never hands ON a poisoned
        // multi-minute wait in a place the driver has left.
        val resumed = b.trackIfEnabled(99, 99, 0, smartEnabled = true)
        assertEquals(0, resumed.step)
        assertEquals(99, resumed.ax)
    }

    @Test
    fun `smart-on session still grows the ladder through the gated helpers`() {
        val c = cfg()
        // Guard rails: the IfEnabled helpers must NOT change ON behavior.
        var b = SmartBackoff().trackIfEnabled(10, 10, 1, smartEnabled = true)
        assertEquals(10, b.ax)
        b = b.stepOnPollIfEnabled(1, c, smartEnabled = true)   // records cycle rank, step unchanged
        assertEquals(0, b.step)
        b = b.stepOnPollIfEnabled(1, c, smartEnabled = true)   // no progress -> grow
        assertEquals(1, b.step)
        assertEquals(60_000L, b.nextWaitMs(c, smartEnabled = true))
    }
}