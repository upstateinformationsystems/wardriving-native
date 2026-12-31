// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.shared

import kotlin.math.abs

/**
 * Read-only LoRa-equivalence alignment check — the native JVM port of the web
 * client's `loraEquivalenceCheck`/`LORA_REF` in `radio.js`. GATE parity: the
 * survey only contributes to a coverage map if the radio's air settings are
 * EQUIVALENT enough to the server ear's. The app NEVER auto-fixes them — a
 * config write would reboot the node and could put the client's live signal on
 * the wrong band. This is a pure, transport-agnostic function, so it is
 * JVM-unit-testable with no SDK, exactly mirroring the web side.
 *
 * Key rule (from radio.js): a configured value of 0 often stands in for the
 * preset DEFAULT and must be computed to its meaningful value before comparing —
 * e.g. on LongFast, Frequency Slot 0 is equivalent to Frequency Slot 20.
 */
object LoRaReference {
    /** Region US. */
    const val REGION = 1
    /** Modem preset LONG_FAST. */
    const val MODEM_PRESET = 0
    /** Effective LongFast frequency slot. */
    const val CHANNEL_NUM = 20
    /** Frequency-slot a `channel_num` of 0 means on a given preset. */
    val defaultChannelForPreset: Map<Int, Int> = mapOf(0 to 20) // LONG_FAST(0) -> 20
}

/**
 * Decoded `Config.LoRaConfig` fields (proto-agnostic). `null` on an enum field
 * means the protobuf omitted it (Wire drops default-valued fields on serialize),
 * matching the web client's decoded object.
 */
data class LoraSettings(
    val usePreset: Boolean = true,
    /** `Config.LoRaConfig.ModemPreset.value`; null = absent (= LONG_FAST by protobuf default). */
    val modemPreset: Int? = null,
    /** `Config.LoRaConfig.RegionCode.value`; null or 0 = UNSET (treated leniently). */
    val region: Int? = null,
    /** Frequency slot. 0 means "this preset's default". */
    val channelNum: Int = 0,
    /** Explicit frequency override in Hz; null when unset (>~1e-6 counts as set). */
    val overrideFrequencyHz: Float? = null,
)

data class EquivalenceResult(val equivalent: Boolean, val mismatches: List<String>)

/** Normalise a channel_num: 0 means "use this preset's default slot". */
fun effectiveChannelNum(
    actual: LoraSettings,
    defaults: Map<Int, Int> = LoRaReference.defaultChannelForPreset,
): Int? {
    val preset = actual.modemPreset ?: LoRaReference.MODEM_PRESET
    return if (actual.channelNum == 0 && defaults.containsKey(preset)) {
        defaults[preset]
    } else {
        actual.channelNum
    }
}

/**
 * Compare a radio's LoRa settings against the wardriving reference (region US,
 * LONG_FAST, effective slot 20, no frequency override). Fails closed on an
 * absent read (returns non-equivalent "no LoRa config read from radio"). An
 * UNSET region (0/null) is treated leniently as "probably default", not a hard
 * fail — same as the web client.
 */
fun loraEquivalenceCheck(actual: LoraSettings?): EquivalenceResult {
    val mismatches = mutableListOf<String>()
    if (actual == null) return EquivalenceResult(false, listOf("no LoRa config read from radio"))
    // Absent modem_preset means the enum DEFAULT 0 = LONG_FAST (protobuf drops
    // default-valued fields on serialize), so treat null as LONG_FAST.
    val preset = actual.modemPreset ?: LoRaReference.MODEM_PRESET
    if (preset != LoRaReference.MODEM_PRESET) {
        mismatches.add("modem preset $preset != ${LoRaReference.MODEM_PRESET} (LONG_FAST)")
    }
    // Region: US(1) reference. UNSET(0) is lenient (default); any other explicit
    // region is a different RF band and a real mismatch.
    if (actual.region != null && actual.region != 0 && actual.region != LoRaReference.REGION) {
        mismatches.add("region ${actual.region} != US(${LoRaReference.REGION})")
    }
    val eff = effectiveChannelNum(actual)
    if (eff != null && eff != LoRaReference.CHANNEL_NUM) {
        mismatches.add("frequency slot $eff != ${LoRaReference.CHANNEL_NUM} (LongFast default where 0==${LoRaReference.CHANNEL_NUM})")
    }
    // override_frequency: set on one side but not the other is a real mismatch.
    val actualOverride = actual.overrideFrequencyHz?.takeIf { abs(it) >= 1e-6f }
    // LoRaReference has no explicit override.
    if (actualOverride != null) {
        mismatches.add("frequency override ${actualOverride} != ref unset")
    }
    return EquivalenceResult(mismatches.isEmpty(), mismatches)
}