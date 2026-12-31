// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals

/** Node badge colours are golden-angle hashes — EXACT parity with the web
 *  client `nodeBadgeColor()`. Pinned against live node ids so a divergence that
 *  would make the native map disagree with the web map fails loudly. Expected
 *  values are the literal output of the web app.js function for these ids. */
class MeshNodeColorTest {

    private fun node(num: Long, online: Boolean) = MeshNode(
        nodeNum = num, shortName = null, longName = null,
        lat = 0.0, lon = 0.0, online = online,
    )

    @Test
    fun `online nodes get the vivid golden-angle hue, matching web`() {
        assertEquals("#a52bab", node(470330250L, true).color())   // 🧪 WNYme tracker
        assertEquals("#ab432b", node(3795427684L, true).color())  // d63a SnyderMesh mobile
        assertEquals("#2bab76", node(3407364087L, true).color())  // (SnyderMesh base)
        assertEquals("#2b43ab", node(2433211096L, true).color())  // V3 RF ear
        assertEquals("#2bab46", node(1856179377L, true).color())  // Hummingbird
    }

    @Test
    fun `offline nodes are muted, matching web`() {
        assertEquals("#774979", node(470330250L, false).color())
        assertEquals("#497679", node(192793602L, false).color())  // a29a
        assertEquals("#797749", node(4133635932L, false).color()) // DavRBase
    }

    @Test
    fun `distinct nodes get distinct hues`() {
        assertEquals(true, node(470330250L, true).color() != node(2433211096L, true).color(),
            "two different nodes must not share a badge colour")
    }

    @Test
    fun `uint32 node ids hash as unsigned, matching web shift`() {
        // A node id with the high bit set must hash as uint32 (web `>>> 0`).
        assertEquals(7, node(0xFFFFFFFFL, true).color().length, "hex string")
        // The most negative node num must not produce a negative/obscured hue.
        assertEquals(7, node(0x80000000L, false).color().length)
    }
}