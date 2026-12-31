// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NodeIdsTest {

    // The real bug: an actor id above 2^31 went to the server as a negative int, so
    // one radio showed up as two different nodes (4133635932 vs -161331364).
    @Test
    fun `signed protobuf int converts to the unsigned node number`() {
        assertEquals(4133635932L, NodeIds.unsigned(-161331364))
        assertEquals(4133635932L, NodeIds.unsigned(4133635932L))
    }

    @Test
    fun `already-positive values are unchanged`() {
        assertEquals(111L, NodeIds.unsigned(111))
        assertEquals(111L, NodeIds.unsigned(111L))
    }

    @Test
    fun `round trip through signed and back is lossless`() {
        for (raw in intArrayOf(-161331364, -1, 0, 1, 111, Int.MAX_VALUE, Int.MIN_VALUE)) {
            val u32 = NodeIds.unsigned(raw)
            assertEquals(u32, NodeIds.unsigned(NodeIds.signed(u32)), "raw=$raw")
        }
    }

    @Test
    fun `broadcast is the max uint32 and is not a valid node`() {
        assertEquals(4294967295L, NodeIds.BROADCAST)
        assertEquals(NodeIds.BROADCAST, NodeIds.unsigned(-1))
        assertFalse(NodeIds.isValid(NodeIds.BROADCAST))
        assertFalse(NodeIds.isValid(0L))
        assertTrue(NodeIds.isValid(1L))
        assertTrue(NodeIds.isValid(4133635932L))
    }

    @Test
    fun `format and parse are inverse`() {
        assertEquals("!f662475c", NodeIds.format(4133635932L))
        assertEquals(4133635932L, NodeIds.parse("!f662475c"))
        assertEquals(4133635932L, NodeIds.parse("f662475c"))
        assertEquals(4133635932L, NodeIds.parse("  !F662475C "))
    }

    @Test
    fun `parse rejects non node ids`() {
        assertNull(NodeIds.parse(null))
        assertNull(NodeIds.parse(""))
        assertNull(NodeIds.parse("!"))
        assertNull(NodeIds.parse("not-hex"))
        assertNull(NodeIds.parse("!123456789"))   // 9 hex digits: too wide for uint32
    }

    @Test
    fun `negative long input is masked to uint32`() {
        assertEquals(4133635932L, NodeIds.unsigned(-161331364L))
    }
}
