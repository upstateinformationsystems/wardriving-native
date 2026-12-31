// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** JVM port of the web client's LoRa-equivalence tests (radio.js). */
class LoraEquivalenceTest {

    private val aligned = LoraSettings(
        usePreset = true,
        modemPreset = LoRaReference.MODEM_PRESET, // LONG_FAST
        region = LoRaReference.REGION,            // US
        channelNum = LoRaReference.CHANNEL_NUM,   // 20
        overrideFrequencyHz = null,
    )

    @Test fun absentConfigFailsClosed() {
        assertEquals(
            EquivalenceResult(false, listOf("no LoRa config read from radio")),
            loraEquivalenceCheck(null),
        )
    }

    @Test fun exactMatchIsEquivalent() {
        assertTrue(loraEquivalenceCheck(aligned).equivalent)
    }

    @Test fun absentModemPresetTreatsAsLongFast() {
        // Protobuf drops default-valued (LONG_FAST=0) enum; null must still match.
        val r = loraEquivalenceCheck(aligned.copy(modemPreset = null))
        assertTrue(r.equivalent, "null modem_preset should mean LONG_FAST: ${r.mismatches}")
    }

    @Test fun frequencySlotZeroMeansPresetDefault() {
        // Slot 0 on LONG_FAST is equivalent to slot 20.
        val r = loraEquivalenceCheck(aligned.copy(channelNum = 0))
        assertTrue(r.equivalent, "slot 0 should equal LongFast default 20: ${r.mismatches}")
    }

    @Test fun unsetRegionIsLenient() {
        // UNSET region (0) is lenient — not a hard mismatch.
        assertTrue(loraEquivalenceCheck(aligned.copy(region = 0)).equivalent)
        assertTrue(loraEquivalenceCheck(aligned.copy(region = null)).equivalent)
    }

    @Test fun wrongModemPresetIsMismatch() {
        val r = loraEquivalenceCheck(aligned.copy(modemPreset = 3)) // MEDIUM_SLOW
        assertFalse(r.equivalent)
        assertTrue(r.mismatches.any { it.startsWith("modem preset 3") })
    }

    @Test fun wrongExplicitRegionIsMismatch() {
        val r = loraEquivalenceCheck(aligned.copy(region = 2)) // EUR not US, not UNSET
        assertFalse(r.equivalent)
        assertTrue(r.mismatches.any { it.startsWith("region 2") })
    }

    @Test fun wrongFrequencySlotIsMismatch() {
        val r = loraEquivalenceCheck(aligned.copy(channelNum = 40))
        assertFalse(r.equivalent)
        assertTrue(r.mismatches.any { it.startsWith("frequency slot 40") })
    }

    @Test fun explicitFrequencyOverrideIsMismatch() {
        val r = loraEquivalenceCheck(aligned.copy(overrideFrequencyHz = 915.0f))
        assertFalse(r.equivalent)
        assertTrue(r.mismatches.any { it.startsWith("frequency override") })
    }

    @Test fun submicroOverrideIsTreatedAsUnset() {
        assertTrue(loraEquivalenceCheck(aligned.copy(overrideFrequencyHz = 1e-7f)).equivalent)
    }

    @Test fun effectiveChannelNumMapsZeroToPresetDefault() {
        assertEquals(20, effectiveChannelNum(aligned.copy(modemPreset = 0, channelNum = 0)))
    }
}