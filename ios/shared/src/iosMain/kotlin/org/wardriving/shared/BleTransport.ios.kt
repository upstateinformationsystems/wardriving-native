// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.shared

import com.juul.kable.Peripheral
import com.juul.kable.Scanner
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.meshtastic.sdk.RadioTransport
import org.meshtastic.sdk.transport.ble.BleTransport
import platform.Foundation.NSLog
import kotlin.time.Duration.Companion.seconds

/** Meshtastic MeshBluetoothService UUID (firmware src/BluetoothCommon.h). */
private const val MESH_SERVICE = "6ba1b218-15a8-461f-9fa8-5dcae273eafd"

/**
 * The same service UUID as a [Uuid] for Kable's native `Filter.Service` scan filter. Kable
 * passes a lone Filter.Service to CoreBluetooth `scanForPeripherals(withServices:)`, so the
 * connect scan sees only Meshtastic Mesh radios — the official Meshtastic-Apple pattern.
 */
private val MESH_SERVICE_UUID = Uuid.parseHex("6ba1b21815a8461f9fa85dcae273eafd")

/**
 * iOS BLE transport: borrow the OFFICIAL meshtastic-sdk pattern — SCAN for the live
 * advertisement and build the Kable Peripheral from it, instead of constructing
 * `Peripheral(identifier = uuid)` (Kable = `retrievePeripherals`, a CACHED CBPeripheral).
 *
 * Why: Meshtastic rotates its BLE random address, so a peripheral retrieved by a saved
 * identifier "may not be available to be connected to" (Apple CoreBluetooth best
 * practices) and CoreBluetooth never completes the connect — surfaced downstream as
 * "engine cancelled before connection completed". Connecting to a freshly scanned
 * advertisement is what the official Meshtastic iOS app and Bluefy (Web Bluetooth)
 * both do, and why they succeed where the retrieved path failed on the same phone/node.
 *
 * NATIVE SERVICE-FILTERED SCAN (2026-12-13, ALIGN WITH OFFICIAL Meshtastic-Apple):
 * the connect scan now carries a single `Filter.Service` (the Mesh UUID). Kable hands a
 * Filter.Service straight to CoreBluetooth `scanForPeripherals(withServices:)` WHEN IT IS
 * THE ONLY FILTER — i.e. exactly the official app's `BLEManager.startScanning()` call and
 * our own Swift picker scan. The previous nil-services scan is what came up empty
 * (total=0) after a connection cycle while the service-filtered scans kept working;
 * Kable's warning + README tip both prescribe this ("provide only Filter.Service filters").
 *
 * Rotation-proof matching (2026-12-13): match the live advertisement by CBPeripheral
 * identifier OR by advertised NAME (gated on the Mesh service UUID). The name is stable
 * across address rotation, so a stale identifier no longer breaks connect.
 *
 * Bounded scan (12s): if the radio isn't advertising we fail fast so the connect path
 * retries and ultimately reverts to "Connect Radio" instead of hanging.
 */
internal actual suspend fun bleTransportFor(
    identifier: String,
    name: String?,
    onDebug: ((String) -> Unit)?,
): RadioTransport {
    val wantAny = identifier == "*"
    val wantId8 = identifier.lowercase().take(8)
    val wantName = name ?: "null"
    val seenIds = mutableSetOf<String>()
    val meshNames = mutableListOf<String>()
    var totalSeen = 0
    val ad = withTimeoutOrNull(12.seconds) {
        Scanner {
            filters {
                match {
                    services = listOf(MESH_SERVICE_UUID)
                }
            }
        }.advertisements.first { adv ->
            totalSeen++
            // Scan is natively service-filtered ⇒ everything emitted is a Mesh radio, but keep
            // the uuids check for the diagnostic log (and as a belt-and-braces guard).
            val isMesh = adv.uuids.any { it.toString().equals(MESH_SERVICE, ignoreCase = true) }
            val matchesId = !wantAny && adv.identifier.toString().equals(identifier, ignoreCase = true)
            val matchesName = !wantAny && !name.isNullOrEmpty() &&
                adv.name?.equals(name, ignoreCase = true) == true
            val match = if (wantAny) true else (matchesId || matchesName)
            val id8 = adv.identifier.toString().lowercase().take(8)
            val advName = adv.name ?: "null"
            val rssi = adv.rssi ?: 0
            // Diagnostic (2026-12-13 investigation): log each UNIQUE Mesh advertiser (plus any
            // match) so we can see what the connect-scan ACTUALLY sees vs. what we match on.
            val firstSeen = seenIds.add(id8)
            if (firstSeen && meshNames.size < 10) meshNames.add("$advName($rssi)")
            if (firstSeen || matchesId || matchesName) {
                NSLog("[ble-scan] MESH id=$id8 name='$advName' rssi=$rssi mesh=$isMesh matchId=$matchesId matchName=$matchesName | want id=$wantId8 name='$wantName'")
                // On-device telemetry: the FIRST time we see the target (or any mesh node),
                // report what we matched on — id vs name is the crux of the rotation bug.
                if (firstSeen) {
                    onDebug?.invoke("saw '$advName' rssi=$rssi" +
                        (if (matchesId) " — MATCH by id" else "") +
                        (if (matchesName) " — MATCH by name" else "") +
                        (if (!matchesId && !matchesName && !wantAny) " (not target)" else ""))
                }
            }
            match
        }
    }
    NSLog("[ble-scan] END total=$totalSeen matched=${ad != null} want id=$wantId8 name='$wantName'")
    onDebug?.invoke("scan ended: saw $totalSeen Mesh, matched=${if (ad != null) "YES" else "NO"}")
    val finalAd = ad ?: throw IllegalStateException(
        if (wantAny) "no advertising Meshtastic radio found"
        // Enriched so a failure is self-diagnosing on-device: 0 seen ⇒ scan still empty;
        // N seen without the target ⇒ radio not advertising / name drift.
        else "radio not advertising (scan saw $totalSeen Mesh" +
            (if (meshNames.isEmpty()) ")" else ": ${meshNames.joinToString(", ")} )")
    )
    return BleTransport(peripheral = Peripheral(finalAd), address = identifier)
}