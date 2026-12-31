// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * A mesh node known to the server — GET /api/nodes
 * (`node_num`, `short_name`, `long_name`, `last_lat`, `last_lon`, `online`, …).
 *
 * Rendered as a badge on the map exactly like the web client's node markers:
 * online = vivid, offline = muted. Nodes without a position are never drawn.
 */
data class MeshNode(
    val nodeNum: Long,
    val shortName: String?,
    val longName: String?,
    val lat: Double?,
    val lon: Double?,
    val online: Boolean,
) {
    /** Label shown on the badge: short name → first word of long name → hex tail. */
    fun label(): String {
        val s = shortName?.trim().orEmpty()
        if (s.isNotEmpty()) return s
        val l = longName?.trim().orEmpty()
        if (l.isNotEmpty()) return l.split(" ").first()
        return "!" + java.lang.Long.toHexString(nodeNum).takeLast(4)
    }

    /** Badge colour — golden-angle hash of node id, vivid when online, muted when
     *  offline. EXACT parity with the web client's `nodeBadgeColor()` (Meshtastic
     *  style): hue = (node × 137.508) mod 360; sat 60/light 42 online, sat 25/light
     *  38 offline; HSL→RGB → #rrggbb. */
    fun color(): String {
        val n = (nodeNum and 0xFFFFFFFFL).toDouble()
        val hue = ((n * 137.508) % 360.0 + 360.0) % 360.0
        val sat = if (online) 60 else 25
        val light = if (online) 42 else 38
        val s = sat / 100.0
        val l = light / 100.0
        val c = (1 - Math.abs(2 * l - 1)) * s
        val x = c * (1 - Math.abs(((hue / 60.0) % 2) - 1))
        val m = l - c / 2
        val h = hue / 60.0
        val (r, g, b) = when {
            h < 1 -> Triple(c, x, 0.0)
            h < 2 -> Triple(x, c, 0.0)
            h < 3 -> Triple(0.0, c, x)
            h < 4 -> Triple(0.0, x, c)
            h < 5 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        fun ch(v: Double): String = Math.round((v + m) * 255.0).toString(16).padStart(2, '0')
        return "#${ch(r)}${ch(g)}${ch(b)}"
    }

    /** Opacity — online 1.0, offline 0.6 (web client rule). */
    fun opacity(): Double = if (online) 1.0 else 0.6

    companion object {
        fun fromMap(m: Map<String, Any?>): MeshNode? {
            val num = (m["node_num"] as? Number)?.toLong() ?: return null
            return MeshNode(
                nodeNum = num,
                shortName = m["short_name"] as? String,
                longName = m["long_name"] as? String,
                lat = (m["last_lat"] as? Number)?.toDouble(),
                lon = (m["last_lon"] as? Number)?.toDouble(),
                online = (m["online"] as? Boolean) ?: false,
            )
        }
    }
}

/**
 * Rolling journal — the native analog of the web client's `clientLog()`.
 * Bounded so a long drive can never grow memory without limit.
 */
class Journal(private val cap: Int = 300) {
    private val entries = ArrayDeque<String>()

    fun add(message: String, nowMs: Long) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date(nowMs))
        entries.addLast("$stamp  $message")
        while (entries.size > cap) entries.removeFirst()
    }

    fun lines(): List<String> = entries.toList()

    fun clear() = entries.clear()
}