// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SurveyEngineTest {
    private val T = 1_000_000L

    @Test
    fun `defaults to 20s interval and unarmed`() {
        val e = SurveyEngine.fromSettings("active", null)
        assertEquals(20_000L, e.intervalMs)
        assertFalse(e.isArmed)
        assertFalse(e.isDue(T))
    }

    @Test
    fun `interval is clamped to a 2s floor`() {
        val e = SurveyEngine.fromSettings("active", 500L)
        assertEquals(SurveyEngine.MIN_INTERVAL_MS, e.intervalMs)
    }

    @Test
    fun `legacy or unknown mode falls back to active`() {
        assertEquals(SurveyMode.ACTIVE, SurveyEngine.fromSettings("manual", null).mode)
        assertEquals(SurveyMode.ACTIVE, SurveyEngine.fromSettings(null, null).mode)
    }

    @Test
    fun `active mode arms a poll intervalMs out and is due at that time`() {
        val e = SurveyEngine.fromSettings("active", 20_000L).arm(T)
        assertTrue(e.isArmed)
        assertEquals(T + 20_000L, e.nextDue)
        assertFalse(e.isDue(T + 19_999L))
        assertTrue(e.isDue(T + 20_000L))
    }

    @Test
    fun `passive mode never arms`() {
        val e = SurveyEngine.fromSettings("passive", null).arm(T)
        assertFalse(e.isArmed)
        assertFalse(e.isDue(T + 999_999L))
        assertEquals(0L, e.secondsUntil(T))
    }

    @Test
    fun `markPolled re-arms a fresh interval from now`() {
        val e = SurveyEngine.fromSettings("active", 20_000L).arm(T).markPolled(T + 20_000L)
        assertEquals(T + 40_000L, e.nextDue)
    }

    @Test
    fun `manualPing re-arms the active interval instead of clearing it`() {
        // Registry of the web bug: a manual "Ping now" must NOT clear the active timer.
        val e = SurveyEngine.fromSettings("active", 20_000L).arm(T).manualPing(T + 30_000L)
        assertTrue(e.isArmed)
        assertEquals(T + 50_000L, e.nextDue)
    }

    @Test
    fun `secondsUntil rounds up and is zero when unarmed`() {
        val e = SurveyEngine.fromSettings("active", 20_000L).arm(T)
        assertEquals(20L, e.secondsUntil(T))       // 20s out -> 20
        assertEquals(1L, e.secondsUntil(T + 19_999L))   // 1ms to due -> rounds up to 1
        assertEquals(0L, e.secondsUntil(T + 20_000L))   // exactly due -> 0
    }
}