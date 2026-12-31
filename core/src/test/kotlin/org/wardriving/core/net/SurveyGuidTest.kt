// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
/**
 * GUID v2 mint grammar (dev tree 2026-11-28, board t_db1a19b3).
 * Server contract (wardriving/guids.py): [A-Za-z0-9_-]{8,64}; the native mint
 * is 8 hex + the version token '1' (Gregory ruling 2026-11-28: the guid itself
 * carries a format version). No '.' or '|' is constructible → a coordinate
 * cannot ride the wire inside a guid.
 */
class SurveyGuidTest {
    
    @Test
    fun surveyGuidGrammar() {
        val re = Regex("^[0-9a-f]{8}1$")
        repeat(200) {
            val g = SurveyGuid.mint()
            assertEquals(9, g.length)
            assertTrue(re.matches(g), "guid $g must match $re")
        }
    }
    @Test
    fun surveyGuidNeverCarriesCoordinateChars() {
        repeat(500) {
            val g = SurveyGuid.mint()
            assertFalse(g.contains('.'))
            assertFalse(g.contains('|'))
        }
    }
    @Test
    fun surveyGuidsAreDistinct() {
        
        val set = List(1000) { SurveyGuid.mint() }.toSet()
        assertTrue(set.size > 990, "1000 mints collapsed to ${set.size}")
    }
    /** The server-side shape test mirror: our mint must satisfy the dev-tree
     *  grammar [A-Za-z0-9_-]{8,64} (wardriving/guids.py is_guid). */
    @Test
    fun surveyGuidSatisfiesServerGrammar() {
        val serverRe = Regex("^[A-Za-z0-9_-]{8,64}$")
        
        repeat(200) { assertTrue(serverRe.matches(SurveyGuid.mint())) }
    }
}
