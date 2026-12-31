// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.net

/**
 * The server's release manifest (`/client/version.json`) — what the phone should
 * upgrade to, if anything.
 *
 * Comparison is by [versionCode] only: it is a monotonic integer, whereas the
 * human [versionName] is free text ("0.9.0-beta") that must never drive logic.
 *
 * @property versionCode the APK's versionCode on the server
 * @property versionName display name, e.g. "0.8.0"
 * @property url absolute or server-relative path to the APK
 * @property sha256 hex digest of the APK, verified before handing it to the
 *   installer — a truncated download must never be installed
 * @property notes one-line release note for the update row
 * @property minVersionCode build below which the update is effectively
 *   mandatory (0 = always optional)
 */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val url: String,
    val sha256: String? = null,
    val notes: String? = null,
    val minVersionCode: Int = 0,
)

/**
 * Decides whether an update should be offered. Pure so it can be unit-tested
 * without Android, and deliberately conservative: anything suspect means "no
 * update", never a broken prompt.
 */
object VersionCheck {

    /**
     * Returns the update to offer, or null when the caller should stay silent.
     *
     * No update is offered when:
     *  - the manifest is missing (server unreachable / old server),
     *  - it isn't actually newer than [localVersionCode] (never offer a
     *    downgrade, never offer the build you already have),
     *  - it carries no usable version code (0/negative — a corrupt or partial
     *    manifest), or
     *  - it carries no download URL.
     */
    fun decide(info: UpdateInfo?, localVersionCode: Int): UpdateInfo? {
        val i = info ?: return null
        if (i.versionCode <= 0) return null
        if (i.url.isBlank()) return null
        if (i.versionCode <= localVersionCode) return null
        return i
    }

    /** True when the running build is below the manifest's hard floor. */
    fun isMandatory(info: UpdateInfo?, localVersionCode: Int): Boolean {
        val i = info ?: return false
        return i.minVersionCode > 0 && localVersionCode < i.minVersionCode
    }
}
