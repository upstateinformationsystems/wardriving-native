// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.shared

/**
 * Survey TX-mode engine — pure port of the web client's `survey` state
 * (app.js lines 20-118).
 *
 * Governs the shared-PSK broadcast position the client sends. Every mode still
 * decodes RX; the modes only differ in whether/how often we auto-TX.
 *   active  – keep broadcasting a want_ack position on an interval (default 20 s)
 *   passive – no AUTO TX; the radio just listens/decodes unless you press "Ping now"
 *
 * This is a PURE state machine: it owns the mode/interval/nextDue decision but
 * not the wall-clock timer. The platform (web, Android, iOS) is responsible for
 * ticking `nowMs()` and polling [isDue]. Keeping it pure makes the decision
 * JVM-unit-testable with an injected clock, with no SDK involvement.
 *
 * NOTE: the auto-poll timer runs ONLY in active mode and is cleared in passive,
 * so passive never auto-transmits. "Ping now" is a universal one-shot manual
 * probe available in ANY mode (the former standalone "Manual" mode folded into
 * it — kept as the button, not a mode).
 */
data class SurveyEngine(
    val mode: SurveyMode,
    val intervalMs: Long,
    /** epoch-ms of the next auto poll (active mode only); 0 = none armed. */
    val nextDue: Long,
) {
    companion object {
        /** Default interval: 20 s, clamped ≥ 2000 ms (app.js line 27). */
        const val DEFAULT_INTERVAL_MS = 20_000L
        const val MIN_INTERVAL_MS = 2_000L

        /** @param raw persisted mode string ("active"/"passive"); legacy/unknown -> ACTIVE. */
        fun fromSettings(rawMode: String?, intervalRawMs: Long?): SurveyEngine {
            val mode = if (rawMode == "passive") SurveyMode.PASSIVE else SurveyMode.ACTIVE
            val interval = maxOf(MIN_INTERVAL_MS, intervalRawMs ?: DEFAULT_INTERVAL_MS)
            return SurveyEngine(mode, interval, 0L)
        }
    }

    val isArmed: Boolean get() = nextDue > 0L

    fun withMode(mode: SurveyMode): SurveyEngine = SurveyEngine(mode, intervalMs, 0L)

    /** Arm (or re-arm): schedule the next poll intervalMs from nowMs. */
    fun arm(nowMs: Long): SurveyEngine =
        if (mode != SurveyMode.ACTIVE) SurveyEngine(mode, intervalMs, 0L)
        else SurveyEngine(mode, intervalMs, nowMs + intervalMs)

    /** Currently due at nowMs (active mode only). */
    fun isDue(nowMs: Long): Boolean = mode == SurveyMode.ACTIVE && nextDue > 0L && nowMs >= nextDue

    /** Re-arm after a poll fired: the next poll is intervalMs from nowMs (app.js line 53). */
    fun markPolled(nowMs: Long): SurveyEngine = arm(nowMs)

    /**
     * Manual "Ping now" — send one broadcast immediately, then RE-ARM the active
     * poll interval from now. A manual ping must NOT disable the active timer (a
     * web bug: doing so silently stopped new dots). In passive mode it arms nothing.
     */
    fun manualPing(nowMs: Long): SurveyEngine = arm(nowMs)

    /**
     * Seconds until the next poll, for the live countdown; 0 = none scheduled.
     */
    fun secondsUntil(nowMs: Long): Long =
        if (!isArmed) 0L else maxOf(0L, (nextDue - nowMs + 999L) / 1000L)

    override fun toString(): String = "SurveyEngine(mode=$mode interval=${intervalMs}ms nextDue=$nextDue)"

    private fun maxOf(a: Long, b: Long): Long = if (a > b) a else b
}

/** Survey auto-TX mode. */
enum class SurveyMode { ACTIVE, PASSIVE }