// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core.bridge

import kotlin.test.Test
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.meshtastic.proto.FromRadio
import org.meshtastic.proto.MyNodeInfo
import org.meshtastic.proto.ToRadio
import org.meshtastic.sdk.MeshtasticException
import org.meshtastic.sdk.TransportIdentity
import org.meshtastic.sdk.testing.FakeRadioTransport
import org.meshtastic.sdk.testing.InMemoryStorageProvider
import org.meshtastic.sdk.testing.toFrame

/**
 * SEED-GATE REGRESSION + PROVENANCE GATE (inverted 2026-12-14 per the original
 * repro's docstring, t_ca257621 2026-12-13; android fix:
 * gates/android-seed-fix-2026-12-14/).
 *
 * The 🧪_0be1 failure pattern (proven live on iOS 2026-12-13: 6 attempts, all
 * "Handshake timed out during stage: Seeding Session"):
 *
 *   A radio that completes Stage 1 + Stage 2 but NEVER answers get_owner_request
 *   (the engine arms delay(SEED_TIMEOUT_MS = 10_000) after the seed request).
 *
 * UPSTREAM sdk-core 0.2.0 makes that timeout FATAL: HandshakeTimeout(
 * SeedingSession) → pendingConnectDeferred.completeExceptionally. The wardriving
 * fork (branch wardriving/seed-nonfatal, patch preserved at
 * gates/ble-seed-fix-2026-12-13/sdk-seed-nonfatal.patch) makes it NON-FATAL:
 * ProtocolWarning "seed response never arrived" + transitionToReady() — Ready
 * with an empty session passkey, exactly the official Meshtastic-Apple app's
 * end state (local admin needs no passkey; any later admin response re-latches).
 *
 * This test asserts the PATCHED behavior: a seed-silent radio reaches Ready
 * (connect() returns, no HandshakeTimeout). It is ALSO the provenance gate for
 * the fork: it passes only while the build resolves the patched sdk-core 0.2.0
 * from mavenLocal. If ~/.m2 is wiped (or the fork never published), the build
 * silently resolves UPSTREAM core and this test goes RED with the alarm message
 * below — that red is the alarm, not a flake (same lesson as the iOS G9 UTF-16
 * provenance probe).
 *
 * runTest virtual time fast-forwards the 10 s seed window; the responder plays
 * a seed-silent radio by answering the want_config nonces (69420/69421) and
 * ignoring every ADMIN_APP packet — exactly what 🧪 does.
 */
class SeedGateReproTest {

    @Test
    fun `seed-silent radio reaches Ready on patched sdk-core (wardriving fork)`() = runTest {
        val transport = FakeRadioTransport(TransportIdentity("fake:seed-silent"), autoHandshake = false)

        // Play 🧪: complete Stage 1 (my_info + config_complete_id 69420) and
        // Stage 2 (config_complete_id 69421), then stay silent forever — the
        // engine's get_owner_request (want_config_id == 0, ADMIN_APP packet)
        // is deliberately never answered.
        val answeredNonces = mutableSetOf<Int>()
        val responder = launch(UnconfinedTestDispatcher(testScheduler)) {
            while (true) {
                for (f in transport.outboundFrames()) {
                    val bytes = f.bytes.toByteArray()
                    if (bytes.size < 4) continue
                    val toRadio = runCatching {
                        ToRadio.ADAPTER.decode(bytes.copyOfRange(4, bytes.size))
                    }.getOrNull() ?: continue
                    val nonce: Int = toRadio.want_config_id ?: 0
                    if (nonce != 0 && answeredNonces.add(nonce)) {
                        when (nonce) {
                            69420 -> {
                                transport.injectFrame(
                                    FromRadio.Builder().also { wb ->
                                        wb.my_info = MyNodeInfo.Builder().also { m -> m.my_node_num = 42 }.build()
                                    }.build().toFrame(),
                                )
                                transport.injectFrame(
                                    FromRadio.Builder().also { wb -> wb.config_complete_id = 69420 }.build().toFrame(),
                                )
                            }
                            69421 -> {
                                transport.injectFrame(
                                    FromRadio.Builder().also { wb -> wb.config_complete_id = 69421 }.build().toFrame(),
                                )
                            }
                            else -> Unit
                        }
                    }
                    // get_owner_request (nonce == 0): SILENT — the 🧪 behavior.
                }
                delay(5)
            }
        }

        try {
            val bridge = MeshtasticBridge(transport, InMemoryStorageProvider())
            val thrown = runCatching { bridge.connect() }.exceptionOrNull()
            println(
                "SEEDGATE-FORK: thrown=${thrown?.let { it::class.qualifiedName } ?: "none"}" +
                    " stage=${(thrown as? MeshtasticException.HandshakeTimeout)?.stage}" +
                    " message='${thrown?.message}'" +
                    " connected=${bridge.isConnected}" +
                    " seedRequestOnWire=${transport.outboundPackets().any { it.decoded?.portnum == org.meshtastic.proto.PortNum.ADMIN_APP }}"
            )
            check(thrown == null) {
                "seed-silent radio must reach Ready on the PATCHED sdk-core fork " +
                    "(gates/android-seed-fix-2026-12-14/), got: " +
                    (thrown?.let { "${it::class.qualifiedName}: ${it.message}" }
                        ?: "UNEXPECTED") +
                    " — if this is HandshakeTimeout(SeedingSession), the build resolved " +
                    "UPSTREAM sdk-core: the fork is missing from mavenLocal " +
                    "(republish per scratch/fork_publish.sh / gates ledger G1)"
            }
            check(bridge.isConnected) {
                "connect() returned but the bridge reports not connected"
            }
        } finally {
            responder.cancel()
        }
    }
}