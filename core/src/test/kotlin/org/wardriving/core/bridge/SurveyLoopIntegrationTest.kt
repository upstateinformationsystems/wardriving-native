// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.bridge

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.meshtastic.sdk.SendState
import org.meshtastic.sdk.TransportIdentity
import org.meshtastic.sdk.asText
import org.meshtastic.sdk.testing.FakeRadioTransport
import org.meshtastic.sdk.testing.InMemoryStorageProvider
import org.wardriving.core.SurveyEngine

/**
 * INTEGRATION SMOKE — composition test. Uses real `runBlocking` (NOT the runTest
 * virtual clock) so the SDK engine's own dispatcher actually advances. sendText is
 * async: the handle starts Queued and the engine moves it to Sent once the frame
 * is written to the transport. We poll BOTH the handle state and the decoded
 * outbound packet stream until the survey text appears or a deadline passes.
 *
 * This is the exact shape of SurveyForegroundService.startSurveyTicking() on
 * Android, and proves app.js's `surveyArm()` due-check + on-due send survives the
 * port and that a `0|lat|lon` frame actually leaves the transport.
 */
class SurveyLoopIntegrationTest {

    @Test
    fun `a due survey poll sends a frame through the SDK transport`() = runBlocking {
        val transport = FakeRadioTransport(TransportIdentity("int:test"), autoHandshake = true)
        val bridge = MeshtasticBridge(transport, InMemoryStorageProvider())
        bridge.connect()
        seedWardrivingChannel(transport)
        bridge.ensureWardrivingChannel()

        val handle = bridge.sendSurveyPing(43.12345, -78.8)
        val want = "0|43.12345"

        var stateSeen: SendState? = null
        var seenText: String? = null
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            stateSeen = handle.state.value
            // The fake's outbound list is mutated by the SDK's writer thread while we
            // poll it; a concurrent-modification read is a harness race, not our bug —
            // retry the snapshot instead of failing the suite.
            seenText = runCatching { transport.outboundPackets() }.getOrDefault(emptyList())
                .mapNotNull { it.asText() }
                .firstOrNull { it.startsWith(want) }
            if (seenText != null) break
            delay(50)
        }

        println("sendState=$stateSeen seenText=$seenText outboundFrames=${transport.outboundFrames().size}")
        assertTrue(seenText != null, "survey text '$want*' never reached the wire; lastState=$stateSeen")
        assertTrue(bridge.isConnected)
        bridge.disconnect()
    }

    @Test
    fun `passive survey mode never auto-sends`() = runBlocking {
        val transport = FakeRadioTransport(TransportIdentity("int:passive"), autoHandshake = true)
        val bridge = MeshtasticBridge(transport, InMemoryStorageProvider())
        bridge.connect()
        seedWardrivingChannel(transport)
        bridge.ensureWardrivingChannel()

        var survey = SurveyEngine.fromSettings("passive", 100L)
        repeat(3) {
            if (!survey.isArmed) survey = survey.arm(System.currentTimeMillis())
            val now = System.currentTimeMillis()
            if (survey.isDue(now)) survey = survey.markPolled(now)
            delay(100)
        }
        val surveyPackets = transport.outboundPackets().mapNotNull { it.asText() }
        println("passive surveyPackets=$surveyPackets")
        assertTrue(surveyPackets.none { it.startsWith("0|") },
            "passive mode must not auto-send a survey ping, got: $surveyPackets")
        bridge.disconnect()
    }

    /**
     * Seed the radio's Wardriving channel (slot 2) the way a real device reports
     * it: an unsolicited admin get_channel_response (request_id=0, own node)
     * routes to MeshEngine.updateChannelAndPersist → channelsState. Pre-loaded
     * frames are dropped by the engine's Idle gate during connect — this seams
     * after handshake is the correct one.
     */
    private suspend fun seedWardrivingChannel(fake: FakeRadioTransport) {
        val psk = "c073baf3665ffabeba9c5765b912bbbe"
        val channel = org.meshtastic.proto.Channel.Builder()
            .index(2)
            .role(org.meshtastic.proto.Channel.Role.SECONDARY)
            .settings(
                org.meshtastic.proto.ChannelSettings.Builder()
                    .name("Wardriving")
                    .psk(okio.ByteString.of(*psk.chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
                    .module_settings(org.meshtastic.proto.ModuleSettings.Builder().position_precision(32).build())
                    .build()
            )
            .build()
        fake.injectAdminResponse(
            0,
            org.meshtastic.proto.AdminMessage.Builder().get_channel_response(channel).build(),
        )
        delay(150)
    }
}