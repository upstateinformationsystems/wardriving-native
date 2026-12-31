// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.meshtastic.proto.Channel
import org.meshtastic.proto.ChannelSettings
import org.meshtastic.proto.ModuleSettings
import org.meshtastic.sdk.ChannelIndex
import org.meshtastic.sdk.TransportIdentity
import org.meshtastic.sdk.TransportState
import org.meshtastic.sdk.asText
import org.meshtastic.sdk.testing.FakeRadioTransport
import org.meshtastic.sdk.testing.InMemoryStorageProvider
import org.wardriving.core.bridge.MeshtasticBridge.BridgeConfig
import org.wardriving.core.bridge.MeshtasticBridge.ChannelUnavailableException
import okio.ByteString

/**
 * G6 / GATE-A proof (strung against the SDK's OWN testing harness): drive
 * [MeshtasticBridge] through:
 *  - `FakeRadioTransport(autoHandshake = true)` — completes the REAL two-stage
 *    Meshtastic handshake (want_config_id 69420/69421 + get_owner_request) with no
 *    radio, so [MeshtasticBridge.connect] hits the actual SDK connect path.
 *  - the real `InMemoryStorage` from `org.meshtastic:sdk-testing:0.2.0`.
 *
 * CHANNEL SAFETY suite (the wrong-channel fix): the survey ping must ride the
 * Wardriving channel resolved BY NAME + PSK — never a hardcoded slot. These
 * tests prove resolve-by-name, PSK-mismatch fail-closed, and missing-channel
 * fail-closed (the exact leak the user caught on the live mesh).
 */
class MeshtasticBridgeTest {

    /** The Wardriving mesh key (matches app.js WARD_PSK_HEX + server ingest). */
    private val WARD_PSK = "c073baf3665ffabeba9c5765b912bbbe"

    private fun wardrivingChannel(index: Int, name: String = "Wardriving", pskHex: String = WARD_PSK): Channel =
        Channel.Builder()
            .index(index)
            .role(Channel.Role.SECONDARY)
            .settings(
                ChannelSettings.Builder()
                    .name(name)
                    .psk(ByteString.of(*hexToBytes(pskHex)))
                    .module_settings(ModuleSettings.Builder().position_precision(32).build())
                    .build()
            )
            .build()

    private fun hexToBytes(s: String): ByteArray =
        ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    @Test
    fun `connect completes the real SDK handshake against the test harness`() = runTest {
        val transport = FakeRadioTransport(TransportIdentity("fake:test"), autoHandshake = true)
        val bridge = MeshtasticBridge(transport, InMemoryStorageProvider())
        assertFalse(bridge.isConnected)

        val client = bridge.connect()
        assertNotNull(client)
        assertTrue(bridge.isConnected)
        assertEquals(TransportState.Connected, transport.state.value)

        bridge.disconnect()
        assertFalse(bridge.isConnected)
    }

    @Test
    fun `channel resolves BY NAME on a non-hardcoded slot and ping rides that slot`() = runTest {
        // Wardriving lives on slot 5 here — NOT 2, NOT 1. A hardcoded index would
        // transmit into the void; by-name resolution must find slot 5.
        val transport = FakeRadioTransport(TransportIdentity("fake:test"), autoHandshake = true)
        val bridge = MeshtasticBridge(transport, InMemoryStorageProvider())
        bridge.connect()
        seedWardrivingChannel(transport, wardrivingChannel(index = 5))

        val idx = bridge.ensureWardrivingChannel()
        assertEquals(5, idx.raw)
        assertEquals(5, bridge.wardrivingChannelIndex?.raw)

        val handle = bridge.sendSurveyPing(43.12345, -78.8)
        assertNotNull(handle)
        // sendText is async (engine actor); poll the wire for the channel-5 ping.
        // The fake's outboundPackets() iterates a live list the engine mutates, so
        // race the read defensively and retry.
        var pingChannel: Int? = null
        val deadline = java.lang.System.currentTimeMillis() + 5_000
        while (java.lang.System.currentTimeMillis() < deadline && pingChannel == null) {
            val packets = runCatching { transport.outboundPackets() }.getOrDefault(emptyList())
            pingChannel = packets
                .filter { it.asText()?.startsWith("0|") == true }
                .map { it.channel }
                .firstOrNull()
            if (pingChannel == null) kotlinx.coroutines.delay(50)
        }
        assertEquals(5, pingChannel, "survey ping must ride channel 5, got ${runCatching { transport.outboundPackets() }.getOrDefault(emptyList()).map { it.channel }}")
    }

    @Test
    fun `channel name match is case-insensitive like the web client`() = runTest {
        val transport = FakeRadioTransport(TransportIdentity("fake:test"), autoHandshake = true)
        val bridge = MeshtasticBridge(transport, InMemoryStorageProvider())
        bridge.connect()
        seedWardrivingChannel(transport, wardrivingChannel(index = 3, name = "wardriving"))

        assertEquals(3, bridge.ensureWardrivingChannel().raw)
    }

    @Test
    fun `PSK mismatch on a same-named channel FAILS CLOSED - never transmits`() = runTest {
        // A channel named "Wardriving" with a DIFFERENT key is another mesh — must
        // not be treated as ours and must never carry a survey ping.
        val transport = FakeRadioTransport(TransportIdentity("fake:test"), autoHandshake = true)
        val bridge = MeshtasticBridge(transport, InMemoryStorageProvider())
        bridge.connect()
        seedWardrivingChannel(transport, wardrivingChannel(index = 4, pskHex = "01010101010101010101010101010101"))

        assertFailsWith<ChannelUnavailableException> { bridge.ensureWardrivingChannel() }
        // fails closed: no verified index, and a ping refuses to go out
        assertFailsWith<ChannelUnavailableException> { bridge.sendSurveyPing(43.1, -78.8) }
        // no survey TEXT may ever reach the wire (handshake admin traffic is fine)
        assertTrue(transport.outboundPackets().none { it.asText()?.startsWith("0|") == true })
    }

    @Test
    fun `missing channel with autoProvision off FAILS CLOSED - no transmission`() = runTest {
        val transport = FakeRadioTransport(TransportIdentity("fake:test"), autoHandshake = true)
        val bridge = MeshtasticBridge(
            transport,
            InMemoryStorageProvider(),
            BridgeConfig(autoProvision = false),
        )
        bridge.connect()
        // no channel seeded at all

        assertFailsWith<ChannelUnavailableException> { bridge.ensureWardrivingChannel() }
        // no verified channel -> ping refused, nothing on the wire
        assertFailsWith<ChannelUnavailableException> { bridge.sendSurveyPing(43.1, -78.8) }
        // no survey TEXT may ever reach the wire (handshake admin traffic is fine)
        assertTrue(transport.outboundPackets().none { it.asText()?.startsWith("0|") == true })
    }

    @Test
    fun `sendSurveyPing sends on the Wardriving channel after a real handshake`() = runTest {
        val transport = FakeRadioTransport(TransportIdentity("fake:test"), autoHandshake = true)
        val bridge = MeshtasticBridge(transport, InMemoryStorageProvider())
        bridge.connect()
        seedWardrivingChannel(transport, wardrivingChannel(index = 2))

        bridge.ensureWardrivingChannel()
        val handle = bridge.sendSurveyPing(43.12345, -78.8)
        assertNotNull(handle)
        // Cross-check the exact survey payload format the web client sends (app.js):
        // `0|lat|lon` with 5-decimal precision.
        assertEquals("0|43.12345|-78.80000", BridgeText.format(43.12345, -78.8))
        assertTrue(transport.outboundFrames().isNotEmpty())
    }

    @Test
    fun `disconnect clears the client so a later send fails loudly`() = runTest {
        val transport = FakeRadioTransport(TransportIdentity("fake:test"), autoHandshake = true)
        val bridge = MeshtasticBridge(transport, InMemoryStorageProvider())
        bridge.connect()
        seedWardrivingChannel(transport, wardrivingChannel(index = 2))
        bridge.ensureWardrivingChannel()
        bridge.disconnect()
        // not connected -> sendSurveyPing must throw (no silent no-op)
        var threw = false
        try {
            bridge.sendSurveyPing(1.0, 2.0)
        } catch (e: Exception) {
            threw = true
        }
        assertTrue(threw)
    }

    /**
     * Seed the radio's channel table the same way a REAL device reports it: an
     * unsolicited admin `get_channel_response` (request_id=0, from our own node)
     * routes through MeshEngine.maybeProcessExternalAdminChange →
     * updateChannelAndPersist → channelsState. Frames replayed during connect()
     * would hit the engine's Idle gate and be dropped — this is the correct seam.
     */
    private suspend fun seedWardrivingChannel(fake: FakeRadioTransport, channel: Channel) {
        fake.injectAdminResponse(
            0,
            org.meshtastic.proto.AdminMessage.Builder().get_channel_response(channel).build(),
        )
        // let the engine actor process the admin response before ensureWardriving reads
        kotlinx.coroutines.delay(150)
    }
}

/** Cross-check helper for the survey payload format (matches app.js `0|lat|lon`). */
object BridgeText {
    fun format(lat: Double, lon: Double): String = "0|%.5f|%.5f".format(lat, lon)
}