// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VersionCheckTest {

    private fun info(
        code: Int = 10,
        name: String = "0.8.0",
        url: String = "/client/wardriving-native-v0.8.0.apk",
        sha: String? = "abc123",
        min: Int = 0,
    ) = UpdateInfo(code, name, url, sha, "notes", min)

    @Test
    fun `newer build is offered`() {
        assertEquals(info(), VersionCheck.decide(info(), localVersionCode = 9))
    }

    @Test
    fun `same build is not offered`() {
        assertNull(VersionCheck.decide(info(code = 9), localVersionCode = 9))
    }

    @Test
    fun `downgrade is never offered`() {
        // A stale or rolled-back server manifest must not push users backwards.
        assertNull(VersionCheck.decide(info(code = 5), localVersionCode = 9))
    }

    @Test
    fun `missing manifest means stay silent`() {
        assertNull(VersionCheck.decide(null, localVersionCode = 9))
    }

    @Test
    fun `manifest without a usable version code is ignored`() {
        assertNull(VersionCheck.decide(info(code = 0), localVersionCode = 9))
        assertNull(VersionCheck.decide(info(code = -3), localVersionCode = 9))
    }

    @Test
    fun `manifest without a download url is ignored`() {
        // An update row that cannot download anything is worse than no row.
        assertNull(VersionCheck.decide(info(url = "   "), localVersionCode = 9))
    }

    @Test
    fun `mandatory when below the floor`() {
        assertTrue(VersionCheck.isMandatory(info(code = 12, min = 10), localVersionCode = 9))
    }

    @Test
    fun `optional when floor is zero or already met`() {
        assertFalse(VersionCheck.isMandatory(info(min = 0), localVersionCode = 9))
        assertFalse(VersionCheck.isMandatory(info(min = 9), localVersionCode = 9))
        assertFalse(VersionCheck.isMandatory(null, localVersionCode = 9))
    }
}
