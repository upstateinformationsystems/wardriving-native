// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import org.wardriving.core.DotSkip
import org.wardriving.core.PingDecision
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Skip-dot classification (Gregory 2026-11-29 field report: iOS painted PINK
 * skip dots every sub-floor tick even with smart ping OFF, because the paint
 * layer re-derived the colour from the reason string instead of consuming the
 * engine's classification). classify() is the ONE source all three clients use.
 */
class SkipClassifyTest {

    @Test fun `smart off never paints`() {
        // The exact field-report case: fixed-cadence holds under smart OFF.
        for (r in listOf(PingDecision.REASON_FIXED, PingDecision.REASON_FLOOR,
                         PingDecision.REASON_COVERED, PingDecision.REASON_UTILIZATION,
                         PingDecision.REASON_UNKNOWN)) {
            assertEquals(DotSkip.NONE, PingDecision.classify(r, smartEnabled = false), r)
        }
    }

    @Test fun `real declines classify to dots`() {
        assertEquals(DotSkip.COVERED, PingDecision.classify(PingDecision.REASON_COVERED, true))
        assertEquals(DotSkip.UTILIZATION, PingDecision.classify(PingDecision.REASON_UTILIZATION, true))
    }

    @Test fun `imminent-send waits classify to pending - no dot`() {
        for (r in listOf(PingDecision.REASON_FLOOR, PingDecision.REASON_FIXED_NODATA,
                         PingDecision.REASON_REFRESH, PingDecision.REASON_DISCOVERY,
                         PingDecision.REASON_UNKNOWN)) {
            assertEquals(DotSkip.PENDING, PingDecision.classify(r, true), r)
        }
    }

    @Test fun `send-side and unknown tokens classify to none`() {
        for (r in listOf(PingDecision.REASON_FIXED, PingDecision.REASON_SESSION_START, "gibberish")) {
            assertEquals(DotSkip.NONE, PingDecision.classify(r, true), r)
        }
    }

    @Test fun `all nine shipped reasons are classified explicitly`() {
        val reasons = listOf(
            PingDecision.REASON_FIXED, PingDecision.REASON_UTILIZATION,
            PingDecision.REASON_SESSION_START, PingDecision.REASON_FIXED_NODATA,
            PingDecision.REASON_FLOOR, PingDecision.REASON_REFRESH,
            PingDecision.REASON_COVERED, PingDecision.REASON_DISCOVERY,
            PingDecision.REASON_UNKNOWN)
        // No reason may fall through to the default arm while smart is ON
        // (except the two documented send-side tokens fixed/session-start).
        val defaulted = reasons.filter {
            it != PingDecision.REASON_FIXED && it != PingDecision.REASON_SESSION_START
        }.map { it to PingDecision.classify(it, true) }
            .filter { (_, s) -> s == DotSkip.NONE }
        assertEquals(emptyList(), defaulted)
    }
}
