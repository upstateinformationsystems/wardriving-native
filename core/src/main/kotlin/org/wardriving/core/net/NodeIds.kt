// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * Meshtastic node numbers are **uint32 on the wire**, but Kotlin's generated
 * protobuf binds the field to a signed `Int` (`MeshPacket.from`, `NodeInfo.num`,
 * `heard_from`). Passing that `Int` straight through to JSON/HTTP leaks negative
 * actor ids to the server — we shipped exactly that bug: node 4133635932 arrived
 * in the database as `-161331364`, so the same radio appeared as two different
 * actors and its co-travel/actor history split in two.
 *
 * These helpers are the single conversion boundary: keep the signed `Int` when
 * comparing against protobuf values (they are consistently signed), and convert
 * to an unsigned [Long] only when the number leaves the app (JSON, logs, UI).
 */
object NodeIds {

    /** Largest valid uint32 node number (also the broadcast address). */
    const val MAX: Long = 0xFFFF_FFFFL

    /** Broadcast "to" address — never a real node. */
    const val BROADCAST: Long = MAX

    /** Signed protobuf int -> unsigned 32-bit value. -161331364 -> 4133635932. */
    fun unsigned(raw: Int): Long = raw.toLong() and MAX

    /** Defensive normalisation for a Long that may carry sign/overflow bits. */
    fun unsigned(raw: Long): Long = raw and MAX

    /** Unsigned value -> the signed Int the protobuf/SDK APIs expect. */
    fun signed(u32: Long): Int = (u32 and MAX).toInt()

    /** True for a real, routable node number (not 0 and not broadcast). */
    fun isValid(u32: Long): Boolean = u32 in 1..(MAX - 1)

    /** Meshtastic's canonical `!a1b2c3d4` display form. */
    fun format(u32: Long): String = "!" + (u32 and MAX).toString(16).padStart(8, '0')

    /** Inverse of [format]; null when the text is not a node id. */
    fun parse(text: String?): Long? {
        val t = text?.trim() ?: return null
        val hex = if (t.startsWith("!")) t.substring(1) else t
        if (hex.isEmpty() || hex.length > 8) return null
        return hex.toLongOrNull(16)?.let { it and MAX }
    }
}
