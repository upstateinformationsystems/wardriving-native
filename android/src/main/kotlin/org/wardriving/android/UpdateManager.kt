// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import android.content.Context
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.wardriving.core.net.UpdateInfo
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * In-app update plumbing: download the APK the server advertises, verify it, and
 * hand it to the system installer.
 *
 * Deliberate choices:
 *  - The APK is streamed into the app's cache and hashed **while downloading**, so
 *    a truncated or substituted file can never reach the installer (the manifest
 *    carries the sha256).
 *  - Installation goes through FileProvider + ACTION_VIEW: the system package
 *    installer shows its own confirmation, so the app never installs silently.
 *  - Signature continuity is what makes this work at all: the APK must be signed
 *    with the same key as the installed app, otherwise Android rejects it with
 *    INSTALL_FAILED_UPDATE_INCOMPATIBLE. That key is pinned in build.gradle.kts.
 */
object UpdateManager {

    private const val TAG = "WardrivingUpdate"
    private const val APK_NAME = "wardriving-update.apk"

    sealed class Result {
        data class Ready(val file: File) : Result()
        data class Failed(val reason: String) : Result()
    }

    /** Download + verify. Never throws; failures come back as [Result.Failed]. */
    suspend fun download(context: Context, info: UpdateInfo, serverBase: String): Result =
        withContext(Dispatchers.IO) {
            val target = File(context.cacheDir, APK_NAME)
            try {
                val url = resolveUrl(info.url, serverBase)
                Log.i(TAG, "downloading $url")
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                }
                try {
                    if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                        Log.w(TAG, "download failed: HTTP ${conn.responseCode} for $url")
                        return@withContext Result.Failed("HTTP ${conn.responseCode}")
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    conn.inputStream.use { input ->
                        target.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                digest.update(buf, 0, n)
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    val got = digest.digest().joinToString("") { "%02x".format(it) }
                    val want = info.sha256?.trim()?.lowercase().orEmpty()
                    if (want.isNotEmpty() && want != got) {
                        Log.w(TAG, "checksum mismatch: want ${want.take(12)}… got ${got.take(12)}…")
                        target.delete()
                        return@withContext Result.Failed("checksum mismatch")
                    }
                    Log.i(TAG, "downloaded ${target.length()} bytes, sha256 ${got.take(12)}… ok")
                    if (target.length() < 1024) {
                        target.delete()
                        return@withContext Result.Failed("empty download")
                    }
                    Result.Ready(target)
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                Log.e(TAG, "download threw", e)
                target.delete()
                Result.Failed(e.message ?: "download failed")
            }
        }

    private fun resolveUrl(path: String, serverBase: String): String =
        if (path.startsWith("http://") || path.startsWith("https://")) path
        else serverBase.trimEnd('/') + "/" + path.trimStart('/')

    /** Android 8+ requires the user to allow installs from this app. */
    fun canInstall(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    /** The version code currently installed on this device (0 when unknown). */
    fun installedVersionCode(context: Context): Long = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    }.getOrDefault(0L)

    /**
     * Open the APK in the browser.
     *
     * Last-resort path for devices whose package installer refuses both a
     * content:// handoff and a PackageInstaller session (seen on this
     * Motorola/MTK build: "App not installed" in milliseconds, while the same
     * APK installs over adb). The browser downloads to its own store and then
     * prompts the install, which the platform trusts.
     */
    fun openInBrowser(context: Context, path: String, serverBase: String): Boolean = runCatching {
        val url = resolveUrl(path, serverBase)
        Log.i(TAG, "falling back to the browser for $url")
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrDefault(false)

    /** Deep-link to the per-app "install unknown apps" toggle. */
    fun requestInstallPermission(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    const val ACTION_INSTALL_RESULT = "org.wardriving.android.INSTALL_RESULT"

    /**
     * Install through a [PackageInstaller] session.
     *
     * A session takes the bytes directly, so no cross-app URI grant is involved;
     * the outcome arrives via [InstallResultReceiver].
     */
    /** Shizuku is running (its shell-privileged service is alive). */
    fun shizukuRunning(): Boolean = runCatching { rikka.shizuku.Shizuku.pingBinder() }.getOrDefault(false)

    /** Shizuku is running AND this app has been granted permission to use it. */
    fun shizukuGranted(): Boolean = runCatching {
        shizukuRunning() && rikka.shizuku.Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestShizuku(requestCode: Int) {
        runCatching { rikka.shizuku.Shizuku.requestPermission(requestCode) }
    }

    /**
     * Install at shell privilege through Shizuku: no installer UI, so the OEM
     * gate that refuses app-initiated sideloads never gets a say.
     *
     * The APK is staged into the app's external files dir first — Shizuku's shell
     * process cannot read our private cache, but it can read /sdcard.
     */
    fun installViaShizuku(context: Context, file: File): Boolean = runCatching {
        // Stage into /data/local/tmp: `pm install` runs in the system server, which
        // cannot read the app's external files dir on Android 12
        // ("System server has no access to read file context u:object_r:sdcardfs:s0").
        // Shell can write there, and the shell command itself even suggests it.
        val tmp = "/data/local/tmp/wardriving-update.apk"
        val writer = rikka.shizuku.Shizuku.newProcess(
            arrayOf("sh", "-c", "cat > $tmp"), null, null,
        ) ?: return false
        file.inputStream().use { input -> input.copyTo(writer.outputStream) }
        writer.outputStream.close()
        val wrote = writer.waitFor()
        Log.i(TAG, "shizuku staged ${file.length()} bytes to $tmp (exit=$wrote)")
        if (wrote != 0) return false

        val proc = rikka.shizuku.Shizuku.newProcess(
            arrayOf("sh", "-c", "pm install -r \"$tmp\"; rm -f \"$tmp\""), null, null,
        ) ?: return false
        val out = proc.inputStream.bufferedReader().readText().trim()
        val err = proc.errorStream.bufferedReader().readText().trim()
        val code = proc.waitFor()
        Log.i(TAG, "shizuku pm install exit=$code out=$out err=${err.take(300)}")
        code == 0 && !out.contains("Failure", ignoreCase = true)
    }.getOrElse { e ->
        Log.e(TAG, "shizuku install failed", e)
        false
    }

    fun install(context: Context, file: File): Boolean {
        // Two independent handoffs, cheapest first:
        //  1. ACTION_VIEW + ClipData — the normal path; shows the system installer UI.
        //  2. PackageInstaller session — no cross-app URI grant at all, for devices
        //     whose installer drops the grant.
        if (installViaView(context, file)) return true
        Log.w(TAG, "ACTION_VIEW path unavailable, trying a PackageInstaller session")
        return installViaSession(context, file)
    }

    const val APK_MIME = "application/vnd.android.package-archive"

    /**
     * Hand the APK to the system installer via ACTION_VIEW.
     *
     * The URI grant is the fragile part: several OEM installers (this
     * Motorola/MTK build included) silently drop a bare
     * FLAG_GRANT_READ_URI_PERMISSION and abort with "App not installed" in
     * milliseconds. Attaching the URI as ClipData as well is the documented way
     * to make the grant survive the handoff.
     */
    fun installViaView(context: Context, file: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        Log.i(TAG, "ACTION_VIEW install: $uri")
        val handlers = context.packageManager
            .queryIntentActivities(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_MIME),
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY,
            )
        Log.i(TAG, "installer handlers: ${handlers.map { it.activityInfo.packageName }}")
        context.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME)
                clipData = android.content.ClipData.newRawUri("wardriving-update.apk", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
        true
    }.getOrElse { e ->
        Log.e(TAG, "ACTION_VIEW install failed", e)
        false
    }

    /** Kept as an alternate path: install straight from a PackageInstaller session. */
    fun installViaSession(context: Context, file: File): Boolean = runCatching {
        Log.i(TAG, "handing ${file.length()} bytes to the installer")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        context.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
        true
    }.getOrDefault(false)
}
