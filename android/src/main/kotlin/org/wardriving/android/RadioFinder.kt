// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * Discovers Meshtastic radios using the ANDROID PLATFORM BluetoothLeScanner (no
 * Kable dependency). Two entry points:
 *
 *  - [scanAll]: stream every distinct Meshtastic radio seen in one scan window
 *    (the native analog of the web client's `navigator.bluetooth.requestDevice()`
 *    chooser — a tap-to-pick list instead of an auto-pick).
 *  - [find]: first-match convenience used by the demo flow (prefers a29a by
 *    name, falls back to any `Meshtastic_*`, else first service match).
 */
object RadioFinder {

    /** The Meshtastic primary GATT service UUID — the scan filter every radio advertises. */
    val MESH_SERVICE_UUID: UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")

    const val PREFERRED_NAME = "Meshtastic_a29a"

    data class Found(val name: String?, val mac: String, val rssi: Int = 0)

    /** Android 12+ "Nearby devices": without it startScan returns NOTHING, silently. */
    fun hasScanPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED

    /** Location services ON — several OEMs (Samsung included) return no BLE results without it. */
    fun locationEnabled(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        return runCatching {
            android.provider.Settings.Secure.getInt(
                context.contentResolver, android.provider.Settings.Secure.LOCATION_MODE,
            ) != android.provider.Settings.Secure.LOCATION_MODE_OFF
        }.getOrElse { lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) }
    }

    /** Quick single-shot: prefer a29a, else a Meshtastic_*, else first match. null if none. */
    fun find(context: Context, timeoutMs: Long = 8_000): Found? {
        val found = scanAll(context, timeoutMs)
        return found.firstOrNull { it.name == PREFERRED_NAME }
            ?: found.firstOrNull { it.name?.startsWith("Meshtastic") == true }
            ?: found.firstOrNull()
    }

    /**
     * Blocking scan (call off the main thread): collect every DISTINCT Meshtastic
     * radio advertising within [timeoutMs], deduped by MAC keeping the strongest
     * RSSI. Returns them sorted — a29a first, then stronger-signal first — so a
     * chooser can present a stable, useful list.
     */
    fun scanAll(context: Context, timeoutMs: Long = 12_000): List<Found> {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return emptyList()
        val scanner = adapter.bluetoothLeScanner ?: return emptyList()
        val hasScan = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasScan) return emptyList()

        val results = mutableListOf<ScanResult>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                synchronized(results) { results.add(result) }
            }
            override fun onBatchScanResults(batch: MutableList<ScanResult>) {
                synchronized(results) { results.addAll(batch) }
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(
            android.os.ParcelUuid(MESH_SERVICE_UUID)
        ).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(listOf(filter), settings, callback)
        } catch (e: Exception) {
            return emptyList()
        }
        try {
            Thread.sleep(timeoutMs)
        } finally {
            try { scanner.stopScan(callback) } catch (_: Exception) {}
        }
        synchronized(results) {
            val byMac = linkedMapOf<String, Found>()
            for (r in results.sortedByDescending { it.rssi }) {
                val mac = r.device.address
                val prev = byMac[mac]
                if (prev == null || r.rssi > prev.rssi) {
                    byMac[mac] = Found(r.device.name, mac, r.rssi)
                }
            }
            return byMac.values.sortedWith(
                compareByDescending<Found> { it.name == PREFERRED_NAME }
                    .thenByDescending { it.rssi }
            )
        }
    }
}