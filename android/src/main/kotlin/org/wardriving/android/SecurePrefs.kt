// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Wraps a [SharedPreferences] as a [KeyValueStore] (absent key reads null). */
class PrefKeyValueStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    override fun remove(key: String) { prefs.edit().remove(key).apply() }
}

/**
 * The app's encrypted store for secrets — currently just the per-server
 * credentials blob (serversJson). Backed by EncryptedSharedPreferences
 * (file 'secure_prefs') with an AES256_GCM MasterKey: the blob is encrypted
 * at rest under a hardware/keystore-wrapped key, so it is no longer readable
 * off an adb-pulled or backed-up plain prefs XML.
 *
 * Created eagerly by [Settings] on every construction; the underlying
 * EncryptedSharedPreferences instance is cached by the framework per file
 * name, so repeated Settings instances share one handle.
 */
class SecurePrefs(context: Context) : KeyValueStore {

    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context.applicationContext,
        PREFS_NAME,
        MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    override fun remove(key: String) { prefs.edit().remove(key).apply() }

    companion object {
        const val PREFS_NAME = "secure_prefs"
    }
}
