// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.bridge

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import org.meshtastic.proto.Channel
import org.meshtastic.proto.ChannelSettings
import org.meshtastic.proto.ModuleSettings
import org.meshtastic.sdk.AdminResult
import org.meshtastic.sdk.ChannelHelpers
import org.meshtastic.sdk.ChannelIndex
import org.meshtastic.sdk.ConfigBundle
import org.meshtastic.sdk.MeshtasticException
import org.meshtastic.sdk.RadioClient
import org.meshtastic.sdk.RadioTransport
import org.meshtastic.sdk.StorageProvider
import org.wardriving.core.LoraSettings
import org.wardriving.core.net.NodeIds
import okio.ByteString
import kotlin.math.abs

/**
 * Thin adapter over the released `org.meshtastic:sdk-core` — GATE-A. The SDK owns
 * the wire protocol (handshake, NodeDB, ACK correlation, channel decryption); we
 * do NOT re-port GATT/protobuf (that was the web client's `radio.js` job).
 *
 * CHANNEL SAFETY (matches the web client `app.js`/`radio.js` exactly — this is
 * the WHOLE POINT of the alignment fix): the survey ping must ride the PRIVATE
 * "Wardriving" secondary channel, resolved BY NAME (case-insensitive) and
 * VERIFIED BY PSK — NEVER by a hardcoded channel slot. A hardcoded index is how
 * pings leak onto the wrong channel (e.g. LongFast primary or another mesh's
 * secondary). Flow:
 *
 *  1. [connect] — SDK handshake; the radio's channel table lands in
 *     `RadioClient.channels` (StateFlow, seeded from FromRadio.channel frames).
 *  2. [ensureWardrivingChannel] — find the channel whose settings.name matches
 *     `config.channelName` (case-insensitive) AND settings.psk matches
 *     `config.channelPskHex`. If both match → that slot is the survey channel.
 *     If the name matches but the PSK does NOT → FAIL (a different mesh with a
 *     look-alike name must never be treated as ours).
 *  3. If absent and [config.autoProvision] → provision it: SetChannel on the
 *     lowest free secondary slot with name + PSK + role SECONDARY + full
 *     position precision (mirroring radio.js provisionWardrivingCmd), then
 *     READ BACK (admin.getChannel) and only accept if the read-back matches.
 *  4. [sendSurveyPing] FAILS CLOSED (throws) until a channel has been verified —
 *     no verified channel, no transmission.
 *
 * Survey-ping mapping (strict port of the web client): send the TEXT_MESSAGE
 * payload `0|lat|lon` on the resolved Wardriving channel index. The radio relays
 * it as ordinary RF text, which the server ear ingests as `src=rf` —
 * authenticity boundary preserved (no forged counts possible).
 */
class MeshtasticBridge(
    val transport: RadioTransport,
    val storage: StorageProvider,
    val config: BridgeConfig = BridgeConfig(),
    private val clock: TimeSource = DefaultTimeSource,
) {
    interface TimeSource { fun currentTimeMillis(): Long }
    object DefaultTimeSource : TimeSource {
        override fun currentTimeMillis(): Long = System.currentTimeMillis()
    }

    data class BridgeConfig(
        /** Wardriving channel NAME (case-insensitive match) — the survey channel. */
        val channelName: String = "Wardriving",
        /** Wardriving channel PSK, hex — MUST match the radio's Wardriving slot
         *  exactly (server side: ingest.py WARD_AUTO_PROVISION same key). */
        val channelPskHex: String = "c073baf3665ffabeba9c5765b912bbbe",
        /** Position precision for the Wardriving slot when we provision it (32 = full). */
        val positionPrecision: Int = 32,
        /** Provision the Wardriving channel if the radio has no matching slot. */
        val autoProvision: Boolean = true,
        /** autoSyncTimeOnConnect: keep the radio clock in sync. */
        val autoSyncTimeOnConnect: Boolean = true,
    )

    /** Thrown when the Wardriving channel cannot be resolved/verified — the bridge
     *  FAILS CLOSED: a survey ping is never broadcast on an unverified channel. */
    class ChannelUnavailableException(message: String) : Exception(message)

    private var _client: RadioClient? = null
    private val client: RadioClient
        get() = _client ?: error("bridge not connected; call connect() first")

    /** The verified Wardriving channel index, or null until [ensureWardrivingChannel]. */
    var wardrivingChannelIndex: ChannelIndex? = null
        private set

    val isConnected: Boolean get() = _client != null

    /** Build + connect the SDK radio client. Throws MeshtasticException on failure. */
    suspend fun connect(): RadioClient {
        if (_client != null) return client
        val built = RadioClient.Builder()
            .transport(transport)
            .storage(storage)
            .autoSyncTimeOnConnect(config.autoSyncTimeOnConnect)
            .build()
        built.connect()
        _client = built
        return built
    }

    suspend fun disconnect() {
        _client?.disconnect()
        _client = null
        wardrivingChannelIndex = null
    }

    /**
     * Resolve (by NAME + PSK) — or provision + verify — the Wardriving channel
     * this bridge may broadcast on. Must be called after [connect]; throws
     * [ChannelUnavailableException] when the radio has no matching channel AND
     * provisioning is disabled or fails verification. Survey pings FAIL CLOSED
     * until this succeeds.
     */
    suspend fun ensureWardrivingChannel(): ChannelIndex {
        // wait for the radio's channel table (seeded during the SDK handshake);
        // a plain deadline poll keeps the failure as ChannelUnavailableException
        val channels = awaitChannels(deadlineMs = clock.currentTimeMillis() + WARD_CHANNEL_TIMEOUT_MS)
            ?: throw ChannelUnavailableException(
                "radio did not report its channels within ${WARD_CHANNEL_TIMEOUT_MS / 1000}s — survey is paused"
            )

        // 1) name + PSK match wins
        channels.firstOrNull { it.settings?.name.equals(config.channelName, ignoreCase = true) }?.let { found ->
            if (!pskMatches(found.settings?.psk)) {
                throw ChannelUnavailableException(
                    "channel '${config.channelName}' exists on slot ${found.index} but its PSK does not match " +
                        "the Wardriving key — refusing to use it (a different mesh?)"
                )
            }
            wardrivingChannelIndex = ChannelIndex(found.index)
            return wardrivingChannelIndex!!
        }

        // 2) absent + autoProvision → provision, then VERIFY by read-back
        if (config.autoProvision) {
            val provisioned = provisionAndVerify()
            wardrivingChannelIndex = provisioned
            return provisioned
        }

        throw ChannelUnavailableException(
            "no '${config.channelName}' channel on this radio (autoProvision is off) — survey is paused"
        )
    }

    private fun pskMatches(psk: okio.ByteString?): Boolean {
        if (psk == null) return false
        val want = parseHex(config.channelPskHex)
        return psk.toByteArray().contentEquals(want)
    }

    /** Poll the SDK's channel StateFlow until non-null or the deadline passes. */
    private suspend fun awaitChannels(deadlineMs: Long): List<Channel>? {
        while (true) {
            client.channels.value?.let { return it }
            if (clock.currentTimeMillis() >= deadlineMs) return null
            delay(100)
        }
    }

    /** Provision the Wardriving secondary on the lowest free slot and REQUIRE a
     *  matching read-back before returning (mirrors radio.js provisioning). */
    private suspend fun provisionAndVerify(): ChannelIndex {
        val channels = client.channels.value ?: emptyList()
        val slot = ChannelHelpers.findEmptySlot(channels, MAX_CHANNELS)
            ?: throw ChannelUnavailableException("no free secondary slot to provision '${config.channelName}'")

        val newChannel = Channel.Builder()
            .index(slot)
            .role(Channel.Role.SECONDARY)
            .settings(
                ChannelSettings.Builder()
                    .name(config.channelName)
                    .psk(ByteString.of(*parseHex(config.channelPskHex)))
                    .module_settings(ModuleSettings.Builder().position_precision(config.positionPrecision).build())
                    .build()
            )
            .build()

        val write = client.admin.setChannel(newChannel)
        if (write !is AdminResult.Success) {
            throw ChannelUnavailableException("SetChannel for '${config.channelName}' failed: $write")
        }
        // read back and require name + PSK to match (web client: VERIFIED only on a true read-back)
        val readBack = client.admin.getChannel(ChannelIndex(slot))
        val got = (readBack as? AdminResult.Success)?.value
        val verified = got != null &&
            got.settings?.name.equals(config.channelName, ignoreCase = true) &&
            pskMatches(got.settings?.psk)
        if (!verified) {
            throw ChannelUnavailableException(
                "provisioned '${config.channelName}' on slot $slot but read-back verification failed — not transmitting"
            )
        }
        return ChannelIndex(slot)
    }

    /**
     * Send ONE survey ping on the VERIFIED Wardriving channel. Mirrors app.js
     * `_surveyPing()`. FAILS CLOSED ([ChannelUnavailableException]) when no
     * channel has been verified.
     *
     * GUID v2 (2026-11-28, board t_db1a19b3): the payload is `2|<guid>` — NO
     * coordinates on the RF path. The caller registers guid->coords over the
     * internet FIRST and refuses to call this until that registration is acked.
     * The legacy `0|lat|lon` shape stays accepted forever SERVER-side for old
     * apps; new callers use [sendSurveyPingGuid].
     */
    @Deprecated("v0 puts coordinates on the mesh — use sendSurveyPingGuid (v2). Kept for rollback/tests only.")
    @Throws(MeshtasticException::class)
    fun sendSurveyPing(lat: Double, lon: Double): org.meshtastic.sdk.MessageHandle {
        val text = "0|%.5f|%.5f".format(lat, lon)
        return sendRawSurveyText(text)
    }

    /** v2 survey ping: broadcast `2|<guid>` (guid minted by the caller, e.g.
     *  DotSyncSpool.surveyGuid()). want_ack remains by SDK construction. */
    @Throws(MeshtasticException::class)
    fun sendSurveyPingGuid(guid: String): org.meshtastic.sdk.MessageHandle =
        sendRawSurveyText("2|$guid")

    private fun sendRawSurveyText(text: String): org.meshtastic.sdk.MessageHandle {
        val idx = wardrivingChannelIndex
            ?: throw ChannelUnavailableException("no verified Wardriving channel — survey ping refused")
        // SDK signature: sendText(text, to: NodeId = BROADCAST, channel: ChannelIndex,
        // replyId: Int = 0). want_ack is hardcoded true inside the SDK (RadioClient.kt
        // line 367) — the survey ping is want_ack by construction.
        return client.sendText(
            text = text,
            channel = idx,
        )
    }

    /**
     * OUR node number as an unsigned 32-bit value, or null before the handshake
     * lands. The SDK exposes it as [org.meshtastic.sdk.RadioClient.ownNode]
     * (`NodeInfo.num`, a signed Int on the wire); [NodeIds.unsigned] normalises it so
     * self-echo filtering compares like with like.
     */
    fun myNodeNum(): Long? = runCatching {
        client.ownNode.value?.let { NodeIds.unsigned(it.num) }
    }.getOrNull()?.takeIf { NodeIds.isValid(it) }

    /** The live packet stream from the SDK (FromRadio decoded). Platform subscribes
     *  to surface hearings/acks on the map. */
    fun packets() = client.packets

    /** The node-changes stream (NodeDB). */
    fun nodes() = client.nodes

    /** Connection-state flow. */
    fun connection() = client.connection

    /**
     * The radio's full config bundle (StateFlow, updates as the node reports
     * config during/after the handshake). Read-only — never written by us.
     */
    fun configBundle(): StateFlow<ConfigBundle?> = client.configBundle

    /**
     * The node's LoRa config (region/modem-preset/frequency-slot/override)
     * decoded to a proto-agnostic [LoraSettings], or null when no LoRa config
     * has been read yet. This feeds the READ-ONLY alignment check — never
     * auto-fixes the radio (a config write would reboot the node).
     */
    fun loraSettings(): LoraSettings? {
        val lora = client.configBundle.value?.configs?.firstNotNullOfOrNull { it.lora } ?: return null
        return LoraSettings(
            usePreset = lora.use_preset,
            modemPreset = lora.modem_preset?.value,
            region = lora.region?.value,
            channelNum = lora.channel_num,
            overrideFrequencyHz = if (abs(lora.override_frequency) >= 1e-6f) lora.override_frequency else null,
        )
    }

    private fun parseHex(s: String): ByteArray {
        require(s.length % 2 == 0) { "psk hex must have even length" }
        return ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private companion object {
        const val WARD_CHANNEL_TIMEOUT_MS = 20_000L
        const val MAX_CHANNELS = 8
    }
}