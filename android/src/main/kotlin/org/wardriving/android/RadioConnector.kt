// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.meshtastic.sdk.storage.sqldelight.AndroidContextHolder
import org.meshtastic.sdk.storage.sqldelight.SqlDelightStorageProvider
import org.meshtastic.sdk.transport.ble.BleTransport
import org.wardriving.core.bridge.MeshtasticBridge
import org.wardriving.core.loraEquivalenceCheck

/**
 * BLE-connects the phone to a Meshtastic radio for the survey.
 *
 * Follows the SDK's Android integration guide (§4 BLE): the Android
 * `BleTransport(address:)` factory connects directly to a peripheral by MAC
 * (Kable handles bonding/GATT). GPS is owned by the service, not here.
 *
 * Channel safety: the bridge resolves the Wardriving channel BY NAME + PSK and
 * provisions it when absent; nothing is ever transmitted until that verifies
 * (fail-closed). Runs before the service hands the bridge to its survey loop.
 */
object RadioConnector {

    fun connectAndStart(
        context: Context,
        scope: CoroutineScope,
        fgs: SurveyForegroundService,
        macOverride: String? = null,
        onStatus: (String) -> Unit,
    ) {
        AndroidContextHolder.context = context.applicationContext
        LiveState.setConnection("connecting…", -1)
        scope.launch {
            try {
                // ONLY connect to a radio the user explicitly picked. This used to
                // fall back to an 8 s auto-scan (preferring a29a), which after a
                // service restart bonded the phone to a DIFFERENT node and popped an
                // unexpected pairing dialog. A scan pick is never the user's intent.
                val mac: String = macOverride?.takeIf { it.isNotBlank() } ?: run {
                    LiveState.setConnection("no radio selected", -1)
                    onStatus("No radio selected — tap Connect and pick one")
                    return@launch
                }

                val transport = BleTransport(address = mac)
                val storage = SqlDelightStorageProvider(baseDir = context.filesDir.absolutePath)
                val bridge = MeshtasticBridge(transport, storage)
                bridge.connect()
                bridge.ensureWardrivingChannel()
                val chIdx = bridge.wardrivingChannelIndex?.raw ?: -1

                // Self-serve access: a user who connects a radio must not need an
                // admin secret. The server issues a client key on demand, so
                // reports work out of the box (401s before this were silent).
                val settings = Settings(context)
                if (settings.apiKey.isBlank()) {
                    ServerApi(settings).registerClient("wardriving-android")?.let { (cid, secret) ->
                        settings.apiKey = secret
                        settings.clientId = cid
                        LiveState.authError = false
                        onStatus("Server key issued for $cid")
                        android.util.Log.i("WardrivingConn", "registered client $cid")
                    }
                }

                delay(300)                       // let the SDK's transmit actor spin up
                fgs.bridge = bridge              // starts the survey + poll + flush loops

                // Read-only LoRa-equivalence alignment check (web radioSettingsCheck
                // parity): re-evaluated on every config update from the radio; NEVER
                // writes to the node (a config write would reboot it and could put
                // the live signal on the wrong band). Surfaces the mismatch in the
                // status bar + journal; the user fixes the radio in the Meshtastic app.
                launchAlignmentWatch(scope, bridge)

                LiveState.setConnection("connected", chIdx)
                onStatus("Connected $mac — Wardriving channel verified (slot $chIdx)")
            } catch (e: Exception) {
                android.util.Log.e("WardrivingConn", "connect/resolve failed", e)
                LiveState.setConnection("connect failed", -1)
                onStatus("BLE connect failed: ${e.message}")
            }
        }
    }

    /** Cancel the previous alignment watch, so reconnects never stack collectors. */
    @Volatile private var alignmentWatch: Job? = null

    /**
     * Subscribe to the radio's config bundle and, on every update, recompute the
     * READ-ONLY LoRa-equivalence verdict. Logs/surfaces only when the verdict
     * changes (never spams). Silent until a real LoRa config is read, so a fresh
     * connect doesn't false-alarm before the config burst lands.
     */
    private fun launchAlignmentWatch(scope: CoroutineScope, bridge: MeshtasticBridge) {
        alignmentWatch?.cancel()
        alignmentWatch = scope.launch(Dispatchers.Default) {
            var lastNote: String? = null   // change-gate: log only when the verdict flips
            bridge.configBundle().collect {
                val settings = bridge.loraSettings()
                if (settings == null) {
                    if (lastNote != null) {
                        lastNote = null
                        LiveState.radioAligned = true
                        LiveState.radioAlignmentNote = ""
                        LiveState.notifyChanged()
                    }
                    return@collect
                }
                val verdict = loraEquivalenceCheck(settings)
                val note = if (verdict.equivalent)
                    "" else "LoRa not aligned: " + verdict.mismatches.joinToString("; ")
                if (note != lastNote) {
                    lastNote = note
                    LiveState.radioAligned = verdict.equivalent
                    LiveState.radioAlignmentNote = note
                    LiveState.log(if (note.isEmpty())
                        "lora-equiv: OK (radio matches the wardriving mesh)"
                    else "lora-equiv: WARN — $note (read-only; set in Meshtastic app → Radio)")
                    LiveState.notifyChanged()
                }
            }
        }
    }
}