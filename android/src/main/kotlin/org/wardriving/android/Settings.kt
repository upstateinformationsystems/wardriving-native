// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import org.wardriving.core.SmartConfig

/**
 * One server's issued credentials (contract v1 §8: map url →
 * {client_id, secret, region_code}). Secrets are server-local — a key
 * minted on BUF is worthless on ROC — so the app keeps a per-server map,
 * never one global key.
 */
data class ServerCreds(val clientId: String, val secret: String, val regionCode: String)

/**
 * Persisted app settings — the native equivalent of the web client's
 * localStorage keys (wardriving-surveymode, wardriving-surveyinterval,
 * wardriving-api-key, wardriving-smartcfg, wardriving-palette).
 */
class Settings(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("wardriving", Context.MODE_PRIVATE)

    /** Encrypted home for the serversJson secret blob ('secure_prefs', AES256_GCM). */
    private val secure: KeyValueStore = SecurePrefs(context)

    init {
        // One-shot, idempotent, crash-safe: move serversJson out of the plain
        // prefs file into [SecurePrefs] before anything reads/writes creds.
        SecretMigrator.migrateServers(PrefKeyValueStore(sp), secure)
        migrateLegacyKey()
    }

    /**
     * One-time migration (contract §8): if the per-server map is still empty
     * but the legacy single apiKey + serverBase are set, move that key under
     * serversJson[serverBase] and clear the legacy field. serverBase stays —
     * the user already picked a server, they must not be sent to the picker.
     */
    private fun migrateLegacyKey() {
        val map = secure.getString(KEY_SERVERS) ?: ""
        if (map.isNotBlank() && map.trim() != "{}") return
        val legacyKey = sp.getString(KEY_API, "") ?: ""
        val legacyBase = sp.getString(KEY_SERVER, "") ?: ""
        if (legacyKey.isNotBlank() && legacyBase.isNotBlank()) {
            putCreds(legacyBase, sp.getString(KEY_CLIENT_ID, "") ?: "", legacyKey, "")
            sp.edit().remove(KEY_API).apply()
        }
    }

    /**
     * Active server base, no trailing slash. "" = no server chosen yet →
     * the first-run picker opens (there is NO hardcoded default: a default
     * silently onboards strangers onto the founding region).
     */
    var serverBase: String
        get() = sp.getString(KEY_SERVER, "")?.trimEnd('/') ?: ""
        set(v) = sp.edit().putString(KEY_SERVER, v.trim().trimEnd('/')).apply()

    /**
     * Server directory URL (GET → {ok, servers:[…]}) — the bootstrap that
     * replaces the old hardcoded server, itself settings-overridable.
     */
    var directoryUrl: String
        get() = (sp.getString(KEY_DIRECTORY, "") ?: "").ifBlank { DEFAULT_DIRECTORY_URL }
        set(v) = sp.edit().putString(KEY_DIRECTORY, v.trim()).apply()

    /** Grid delta-sync cursor state (t_4665d77a), durable per server. */
    fun gridSyncStateFor(base: String): String? = sp.getString("grid_sync_$base", null)
    fun setGridSyncState(base: String, serialized: String) =
        sp.edit().putString("grid_sync_$base", serialized).apply()

    /**
     * X-API-Key for the CURRENT server ("" = unauthenticated). Reads/writes
     * the per-server map — manual entry and auto-register land under
     * serversJson[serverBase], never a global field.
     */
    var apiKey: String
        get() = credsFor(serverBase)?.secret ?: ""
        set(v) {
            val base = serverBase
            if (base.isEmpty()) return
            val c = credsFor(base)
            putCreds(base, c?.clientId ?: "", v.trim(), c?.regionCode ?: "")
        }


    /** "active" | "passive" — legacy/unknown values fall back to active (web client). */
    var surveyMode: String
        get() {
            val v = sp.getString(KEY_MODE, "active")
            return if (v == "active" || v == "passive") v else "active"
        }
        set(v) = sp.edit().putString(KEY_MODE, if (v == "passive") "passive" else "active").apply()

    /** Survey interval (ms), floor 2000 — web client: Math.max(2000, …) default 20000. */
    var intervalMs: Long
        get() = maxOf(2_000L, sp.getLong(KEY_INTERVAL, 20_000L))
        set(v) = sp.edit().putLong(KEY_INTERVAL, maxOf(2_000L, v)).apply()

    /** Smart ping enabled — default ON on every platform (Gregory 2026-10-31; web 2026-10-31, android + this 2026-10-31). Stale comment said web=false. */
    var smartEnabled: Boolean
        get() = sp.getBoolean(KEY_SMART, true)  // smart ping default ON (Gregory 2026-10-31)
        set(v) = sp.edit().putBoolean(KEY_SMART, v).apply()

    /** Palette name (default | deuteranopia | protanopia | tritanopia | mono). */
    var palette: String
        get() = sp.getString(KEY_PALETTE, "default") ?: "default"
        set(v) = sp.edit().putString(KEY_PALETTE, v).apply()

    /** Basemap: dark | light | satellite (Esri keyless, same as the web client). */
    var basemap: String
        get() = sp.getString(KEY_BASEMAP, "dark") ?: "dark"
        set(v) = sp.edit().putString(KEY_BASEMAP, v).apply()

    /**
     * Also POST each ping's position to /api/report over the internet.
     * DEFAULT OFF — the web client removed auto-reporting (the RF survey path is
     * the real one); this exists for the dev/trusted-client path and for keeping
     * a track when RF range to an ear is unlikely.
     */
    // Default ON: the web client always posts its position, it has no such toggle.
    // Gating this off by default silently cut the native app out of the server's
    // picture (0 rows ever carried the android app_id).
    /**
     * The radio the user explicitly picked. Persisted so a service restart
     * reconnects to THAT radio — never to whatever a scan happens to find
     * (auto-picking once made the app bond to a different node unexpectedly).
     */
    /** client_id issued by the server for the CURRENT server (display only). */
    var clientId: String
        get() = credsFor(serverBase)?.clientId ?: ""
        set(v) {
            val base = serverBase
            if (base.isEmpty()) return
            val c = credsFor(base)
            putCreds(base, v.trim(), c?.secret ?: "", c?.regionCode ?: "")
        }

    /** IATA region code the server announced via /api/hello at connect time ("" = unknown). */
    val regionCode: String
        get() = credsFor(serverBase)?.regionCode ?: ""

    // ── per-server credential map (SharedPreferences JSON under KEY_SERVERS) ──

    /** Credentials stored for [url], or null when none. */
    fun credsFor(url: String): ServerCreds? {
        val entry = serversObject()?.optJSONObject(normalizeUrl(url)) ?: return null
        return ServerCreds(
            clientId = entry.optString("clientId", ""),
            secret = entry.optString("secret", ""),
            regionCode = entry.optString("regionCode", ""),
        )
    }

    /** Store/replace the credential bundle issued for [url]. */
    fun putCreds(url: String, clientId: String, secret: String, regionCode: String) {
        val o = serversObject() ?: JSONObject()
        o.put(
            normalizeUrl(url),
            JSONObject()
                .put("clientId", clientId)
                .put("secret", secret)
                .put("regionCode", regionCode),
        )
        secure.putString(KEY_SERVERS, o.toString())
    }

    /** Forget the credentials for [url] (roaming entries survive otherwise). */
    fun removeCreds(url: String) {
        val o = serversObject() ?: return
        o.remove(normalizeUrl(url))
        secure.putString(KEY_SERVERS, o.toString())
    }

    // ── user-managed custom servers (t_9176b618) ──
    // url+label only — credentials stay in the per-server KEY_SERVERS map.
    // Stored in plain SharedPreferences (no secrets): survives app upgrades,
    // wiped on uninstall. Directory entries are never in this list.
    data class CustomServer(val url: String, val label: String)

    fun customServers(): List<CustomServer> = try {
        val arr = org.json.JSONArray(sp.getString(KEY_CUSTOM_SERVERS, "[]") ?: "[]")
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let {
                val u = it.optString("url", "").trim().trimEnd('/')
                if (u.isBlank()) null else CustomServer(u, it.optString("label", u))
            }
        }
    } catch (_: Exception) { emptyList() }

    /** Save (or re-label, if the URL is already listed). False for non-https. */
    fun addCustomServer(url: String, label: String): Boolean {
        val u = url.trim().trimEnd('/')
        if (!u.startsWith("https://")) return false
        val list = customServers().toMutableList()
        val i = list.indexOfFirst { it.url == u }
        if (i >= 0) list[i] = CustomServer(u, label) else list.add(CustomServer(u, label))
        writeCustomServers(list)
        return true
    }

    fun renameCustomServer(url: String, newLabel: String) {
        val list = customServers().map { if (it.url == normalizeUrl(url)) it.copy(label = newLabel) else it }
        writeCustomServers(list)
    }

    /** Delete the entry AND its stored credential (no orphans). Caller must
     *  refuse removal of the ACTIVE server. */
    fun removeCustomServer(url: String) {
        writeCustomServers(customServers().filter { it.url != normalizeUrl(url) })
        removeCreds(url)
    }

    private fun writeCustomServers(list: List<CustomServer>) {
        val arr = org.json.JSONArray()
        list.forEach { arr.put(org.json.JSONObject().put("url", it.url).put("label", it.label)) }
        sp.edit().putString(KEY_CUSTOM_SERVERS, arr.toString()).apply()
    }

    private fun serversObject(): JSONObject? =
        try { JSONObject(secure.getString(KEY_SERVERS) ?: "") } catch (_: Exception) { null }

    /** Map keys are the server URL without any trailing slash. */
    private fun normalizeUrl(url: String): String = url.trim().trimEnd('/')


    var lastRadioMac: String
        get() = sp.getString(KEY_LAST_MAC, "") ?: ""
        set(v) = sp.edit().putString(KEY_LAST_MAC, v.trim()).apply()

    fun reportOverInternet(): Boolean = sp.getBoolean(KEY_REPORT_NET, true)
    fun setReportOverInternet(on: Boolean) = sp.edit().putBoolean(KEY_REPORT_NET, on).apply()

    /**
     * Recon mode (web client parity 2026-10-28): when ON, a FOREIGN wardriving
     * position report (`0|lat|lon`) heard on RF is forwarded to the server as
     * src="obs" so coverage extends past the server's own RF ear. Default ON,
     * like the web client's reconDefault. Always skips our OWN packets.
     */
    fun reconEnabled(): Boolean = sp.getBoolean(KEY_RECON, true)
    fun setReconEnabled(on: Boolean) = sp.edit().putBoolean(KEY_RECON, on).apply()

    /**
     * Follow-my-location preference (Gregory 2026-11-30: retain user
     * preference across launches — iOS 'followMe' parity). Default OFF;
     * the toggle in MainActivity still follows ONLY explicit taps
     * (Gregory rule 2026-10-25) — persistence is the only change.
     */
    fun followEnabled(): Boolean = sp.getBoolean(KEY_FOLLOW, false)
    fun setFollowEnabled(on: Boolean) = sp.edit().putBoolean(KEY_FOLLOW, on).apply()

    /**
     * Consumed-hops ceiling for the grid (t_fe41818e, web parity): only show
     * evidence that consumed at most this many relays to its listener
     * (0 = direct only, null = any). Null values (unknown hops) always pass.
     * P16 (web parity): the DEFAULT is NO filter — the web grid shows all
     * evidence out of the box; 0 = direct-only is an explicit user choice,
     * never the default. Stored sentinel 8 is outside the valid 0..7 range,
     * so it reads back as null (any).
     */
    fun consumedHops(): Int? = sp.getInt(KEY_CONSUMED_HOPS, 8).takeIf { it in 0..7 }
    fun setConsumedHops(v: Int?) = sp.edit().putInt(KEY_CONSUMED_HOPS, v ?: 8).apply()

    /**
     * Per-device report identity (P22, web reportAppId app.js:2056-2059: the
     * report app_id is THIS device's own name, never a shared constant — a
     * constant collapsed every phone into one leaderboard entry). A random
     * hex suffix is minted on first use and persisted, so the id is stable
     * across launches and updates (e.g. wardriving-android-a1b2c3).
     */
    fun deviceId(): String {
        val existing = sp.getString(KEY_DEVICE_ID, "") ?: ""
        if (existing.isNotBlank()) return existing
        val suffix = (1..6).map { (('a'..'f') + ('0'..'9')).random() }.joinToString("")
        val id = "wardriving-android-$suffix"
        sp.edit().putString(KEY_DEVICE_ID, id).apply()
        return id
    }

    /** Rebuild the pure SmartConfig from the persisted toggles. */
    fun smartConfig(): SmartConfig = SmartConfig(
        enabled = smartEnabled,
        intervalFloorMs = intervalMs,
    )

    companion object {
        /** Directory bootstrap (contract §8) — overridable, never a server default. */
        const val DEFAULT_DIRECTORY_URL = "https://agent.tail9b7a54.ts.net/api/servers"
        private const val KEY_SERVER = "serverBase"
        private const val KEY_DIRECTORY = "directoryUrl"
        private const val KEY_SERVERS = "serversJson"   // lives in SecurePrefs (encrypted)
        private const val KEY_CUSTOM_SERVERS = "customServers"   // url+label only, plain prefs
        private const val KEY_API = "apiKey"          // legacy (migration only)
        private const val KEY_MODE = "surveyMode"
        private const val KEY_INTERVAL = "surveyInterval"
        private const val KEY_SMART = "smartEnabled"
        private const val KEY_PALETTE = "palette"
        private const val KEY_BASEMAP = "basemap"
        private const val KEY_REPORT_NET = "reportOverInternet"
        private const val KEY_RECON = "reconEnabled"
        private const val KEY_FOLLOW = "followMe"   // Gregory 2026-11-30 (iOS parity)
        private const val KEY_CONSUMED_HOPS = "consumedHops"
        private const val KEY_DEVICE_ID = "deviceId"
        private const val KEY_LAST_MAC = "lastRadioMac"
        private const val KEY_CLIENT_ID = "clientId"
    }
}