// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import android.widget.Toast

/**
 * Receives the outcome of a [PackageInstaller] session.
 *
 * Without this the app is blind: the old ACTION_VIEW handoff failed with the
 * useless "App not installed" dialog and no reason code anywhere. The session
 * status message names the real cause (e.g. INSTALL_FAILED_UPDATE_INCOMPATIBLE,
 * signature mismatch, or a blocked installer).
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.i("WardrivingUpdate", "install result status=$status message=$message")
        if (status != PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(context, "Update failed: ${message ?: status}", Toast.LENGTH_LONG).show()
        }
    }
}
