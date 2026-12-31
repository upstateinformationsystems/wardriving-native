// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.shared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString
import org.meshtastic.proto.Channel
import org.meshtastic.proto.ChannelSettings
import org.meshtastic.proto.ModuleSettings
import org.meshtastic.proto.PortNum
import org.meshtastic.proto.Position
import org.meshtastic.proto.Telemetry
import org.meshtastic.sdk.AdminResult
import org.meshtastic.sdk.ChannelHelpers
import org.meshtastic.sdk.ChannelIndex
import org.meshtastic.sdk.ConnectionState
import org.meshtastic.sdk.MessageHandle
import org.meshtastic.sdk.RadioClient
import org.meshtastic.sdk.SendOutcome
import org.meshtastic.sdk.storage.sqldelight.SqlDelightStorageProvider
import org.meshtastic.sdk.transport.ble.BleTransport
import kotlin.coroutines.cancellation.CancellationException

/**
 * Swift-facing facade over the OFFICIAL meshtastic-sdk (same core + transport-ble
 * artifacts the Android app depends on — the wire protocol is upstream verbatim,
 * zero hand-rolled protobuf, per project rule).
 *
 * Channel safety is a VERBATIM port of our core/bridge/MeshtasticBridge.kt:
 * resolve the "Wardriving" channel BY NAME + PSK, provision + READ-BACK-VERIFY
 * when absent, and FAIL CLOSED — no verified channel, no transmission.
 *
 * The decision engines (SurveyEngine / SmartBackoff / SmartPing / LoRa-equivalence)
 * run HERE in the shared Kotlin so Android and iOS share one source of truth;
 * Swift supplies only plumbing data (position, grid rows) and renders.
 * Channel utilization is NOT supplied by Swift: RadioBridge.watchPackets decodes
 * TELEMETRY_APP (port 67) device_metrics.channel_utilization itself and exposes
 * it via freshChUtilPct(), which SurveyController passes to tick(utilPct:).
 * freshChUtilPct returns null once the last reading is older than
 * cfg.staleAfterMs (300_000 ms, SmartConfig default), so the gate fails open
 * instead of blocking pings forever on one stale high reading.
 */
class RadioBridge {

    // ---- Swift callbacks (assign before connect) ----
    var onConnState: ((String) -> Unit)? = null          // "connected" / "disconnected" / "failed: ..."
    // BLE debug telemetry (2026-12-13): the connect-scan's OWN ground truth, so a
    // field failure is readable ON-DEVICE without console capture (Gregory: the
    // wireless console channel keeps dropping; "same error" was ambiguous between
    // scan-empty and connect-timeout). Free-form line, emitted as the scan runs.
    var onBleDebug: ((String) -> Unit)? = null
    var onChannelReady: ((Int) -> Unit)? = null          // verified Wardriving slot index
    var onPingResult: ((Boolean, String) -> Unit)? = null // acked?, description
    var onHeardText: ((String, Int) -> Unit)? = null      // decoded text + rssi
    var onAlignmentNote: ((String) -> Unit)? = null        // "" = aligned; else warn text
    // ── recon parity (Android/PWA): structured RX facts for Swift to report ──
    // a FOREIGN `0|lat|lon` wardriving survey text heard on RF → recon observation.
    var onReconText: ((from: Int, text: String, pktId: Int, relayNode: Int, hops: Int) -> Unit)? = null
    // a FOREIGN position heard → co-travel evidence (server is the authority scorer).
    // rssi = MeshPacket.rx_rssi (0 = firmware supplied none), snr = rx_snr (0.0 =
    // none) — REAL values only; Swift omits zeros from flag bodies (never synthetic
    // rssi:-70/snr:6 like the web's legacy flags).
    // t_f97380ae: pktId = wire packet id, precisionBits / alt from the decoded
    // Position (precisionBits 0 = unset, alt null = absent), viaMqtt /
    // transportMechanism from the MeshPacket — Swift forwards POSITION_APP as
    // a recon observation (src="obs") only when RF-heard (!viaMqtt, != 5),
    // mirroring Android forwardReconPosition / PWA reconForwardBody.
    var onPositionHeard: ((from: Int, latI: Int, lonI: Int, relayNode: Int, hops: Int, rssi: Int, snr: Double,
                           pktId: Int, precisionBits: Int, alt: Int?, viaMqtt: Boolean, transportMechanism: Int) -> Unit)? = null
    // the survey packet id we just TX'd (Swift records it to tag cyan/purple flags).
    var onSurveyPacketId: ((Int) -> Unit)? = null
    /** Tapback reaction send outcome (P1, web app.js:2007 parity): acked?, detail. */
    var onReactionResult: ((Boolean, String) -> Unit)? = null

    /** IMPLICIT ACK (web `onImplicitAck` parity): we HEAR our OWN `0|lat|lon`
     *  survey echoed back by a router → the mesh delivered our packet even if the
     *  direct want_ack handle didn't resolve. Args: lat, lon (our embedded pos),
     *  pktId, plus the REAL rx_rssi (0 = none) / rx_snr (0.0 = none) / hops of the
     *  echoing packet — the acked flag carries these, never fabricated. */
    var onImplicitAck: ((Double, Double, Int, Int, Double, Int) -> Unit)? = null

    /** THIS radio's node number (from ownNode); 0 = unknown. */
    private var ownNodeNum: Int = 0
    fun myNodeNum(): Int = ownNodeNum
    // Latest decoded TELEMETRY_APP device-metrics channel_utilization (%) and
    // the epoch-ms it was received. Fed to the iOS tick's ChannelUtilizationGate
    // via freshChUtilPct(). Staleness is enforced HERE (not just in
    // ChannelUtilizationGate.blocks): if Swift passed the stored value on every
    // tick, gate.next() would refresh lastTs every tick and a single high
    // reading would block pings forever. So the accessor returns null once the
    // reading is older than cfg.staleAfterMs (300_000 ms, SmartConfig default —
    // the same window the gate uses), letting the gate fail open.
    private var lastChUtilPct: Int? = null
    private var lastChUtilAtMs: Long = 0L
    /** Fresh channel-utilization % (0..100), or null when never seen or stale. */
    fun freshChUtilPct(nowMs: Long): Int? {
        val v = lastChUtilPct ?: return null
        if (nowMs - lastChUtilAtMs > cfg.staleAfterMs) return null
        return v
    }
    /** Record a decoded channel-utilization reading (watchPackets seam; tests use it too). */
    internal fun recordChUtil(utilPct: Int, nowMs: Long) {
        lastChUtilPct = utilPct
        lastChUtilAtMs = nowMs
    }
    /** THIS radio's user-assigned short name (e.g. "d63a"); "" until known.
     *  Gregory 2026-11-09: the top-bar chip must show THIS, not node-number hex
     *  (user short name ≠ lower-16 of node number). */
    private var ownShort: String = ""
    fun myNodeShortName(): String = ownShort

    /** Server-issued ladder (from /api/ladder) — never hard-code ranks. */
    var ladder: LadderOrder? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var client: RadioClient? = null
    private var wardrivingIndex: Int? = null
    private var packetsJob: Job? = null
    private var ownNodeJob: Job? = null
    // connect serialization: overlapping connect() calls spawn rival engines that
    // tear each other down ("engine cancelled before connection completed").
    private var connecting = false
    private var connectJob: Job? = null
    // mid-session drop watch (t_aa416d9c): the SDK's own AutoReconnectConfig is
    // DISABLED by default and its reconnect re-invokes transport.connect() on the
    // SAME stale peripheral — which fails against Meshtastic's rotating BLE random
    // addresses (the exact 2026-11-08 bug the live-scan transport works around).
    // So we WATCH the client's connection state here and, on an unexpected drop,
    // release the stale client and fire onLinkLost — the platform side then drives
    // a bounded-backoff reconnect from a FRESH scan (Swift: SurveyController.
    // scheduleReconnectAfterDrop). userDisconnect suppresses the watch: a user
    // un-pair is NOT a drop to recover.
    var onLinkLost: (() -> Unit)? = null               // unexpected mid-session drop
    private var userDisconnect = false
    private var dropWatchJob: Job? = null
    /** Bounded exponential-backoff reconnect policy (pure + unit-testable). */
    val reconnectPolicy = ReconnectPolicy()

    /** Survey state (the shared engines, live). */
    private var engine = SurveyEngine.fromSettings(null, null)
    private var backoff = SmartBackoff()
    private var cfg = SmartConfig(enabled = true)
    private var grid: GridIndex = GridIndex.of(emptyMap())
    private var gate = UtilizationGateState()

    // ---- config (mirrors core BridgeConfig defaults) ----
    val channelName = "Wardriving"
    val channelPskHex = "c073baf3665ffabeba9c5765b912bbbe"
    val positionPrecision = 32

    /** P3 web-parity STRICT survey-text contract (app.js:2416 WARD_POS_RE).
     *  Anchored: rejects 1e5 exponents, trailing junk, and any non `0|lat|lon`
     *  shape the loose prefix check used to accept. */
    private val WARD_POS_RE = Regex("^0\\|-?\\d+(\\.\\d+)?\\|-?\\d+(\\.\\d+)?$")

    // ================= connection =================

    /**
     * Connect to the radio whose iOS CoreBluetooth identifier Swift scanned and
     * the user picked. Kable (inside transport-ble) owns GATT/bonding.
     */
    fun connect(identifier: String, name: String? = null) {
        // Serialize connects. An overlapping connect (double-tap, re-entrant call,
        // or a tap while one is in flight) builds a SECOND RadioClient whose engine
        // cancels the first — surfacing as "engine cancelled before connection
        // completed". Ignore new attempts until this one settles.
        if (connecting || client != null) { return }
        connecting = true
        connectJob = scope.launch {
            // Teardown-first (SDK/Kable recommended): release any prior client so
            // Kable never runs a rival CBCentralManager against a stale attempt.
            runCatching { client?.disconnect() }
            client = null
            var lastErr = "connect failed"
            var attempt = 0
            // HOLD-THROUGH-BONDING (2026-12-13): build the transport ONCE from a fresh
            // scan, then retry c.connect() on the SAME peripheral for attempts 2..N.
            // The SDK's BleTransport.connect() already holds the link open 120s for the
            // iOS pairing sheet (BOND_WARMUP_TIMEOUT_MS) — but rebuilding the transport
            // per attempt (fresh scan + fresh Peripheral) DESTROYS the in-flight bonding
            // session each retry, so the PIN sheet never completes. Reusing the peripheral
            // lets the bond survive across attempts. The fresh-scan transport is built
            // once (rotation-proof: live advertisement, not a cached identifier).
            var transport: org.meshtastic.sdk.RadioTransport? = null
            while (attempt < 6) {
                attempt++
                var c: RadioClient? = null
                try {
                    onConnState?.invoke(if (attempt == 1) "connecting…" else "connecting… (retry $attempt)")
                    // Pairing UX (t_a8f3d240 item 1): during the first (unbonded 90s)
                    // window iOS may show a "Bluetooth Pairing Request" sheet whose
                    // "Just Works" code field is BLANK — a user can read that as a stall.
                    // Emit a non-lifecycle "hint:" token (the chip's lifecycle gate
                    // ignores it) so the sheet can show a one-line nudge. Cleared on
                    // terminal state / retry below.
                    if (attempt == 1) onConnState?.invoke("hint:On the iPhone, tap Pair if it asks (one-time)")
                    // Build the transport ONCE (attempt 1) from a fresh scan; reuse it on
                    // retries so the peripheral (and any in-flight bonding) survives.
                    if (transport == null) {
                        onBleDebug?.invoke("attempt $attempt: scanning for Mesh…")
                        transport = bleTransportFor(identifier, name) { line -> onBleDebug?.invoke(line) }
                    } else {
                        onBleDebug?.invoke("attempt $attempt: reusing transport (bond hold-through)")
                    }
                    val storage = SqlDelightStorageProvider(baseDir = "")  // in-memory
                    c = RadioClient.Builder()
                        .transport(transport)
                        .storage(storage)
                        .autoSyncTimeOnConnect(true)
                        .build()
                    // Bounded, BONDING-AWARE connect window — the SDK's BleTransport
                    // already holds the link 120s for the iOS pairing sheet
                    // (BOND_WARMUP_TIMEOUT_MS), so our outer window only needs to cover
                    // the SDK's own GATT-retry cycle (3 attempts) + bond warmup + the
                    // PhoneAPI handshake. 150s on attempt 1 gives the user ample time to
                    // tap Pair; retries get 60s so a dead/out-of-range radio still fails
                    // fast. NOTE: the SDK's internal SEED_TIMEOUT_MS (10s, hardcoded) is
                    // the actual bottleneck for slow radios like 🧪 — our outer window
                    // can't extend it without forking the SDK.
                    val windowMs = if (attempt == 1) 150_000L else 60_000L
                    onBleDebug?.invoke("found — connecting (window ${windowMs / 1000}s)…")
                    val ok = withTimeoutOrNull(windowMs) { c.connect(); true } == true
                    if (!ok) {
                        lastErr = if (attempt == 1)
                            "timed out completing pairing (radio busy or out of range)"
                        else "radio not reachable (connection timed out)"
                        onBleDebug?.invoke("CONNECT TIMEOUT (${windowMs / 1000}s) — $lastErr")
                        onConnState?.invoke("hint:")
                        runCatching { c?.disconnect() }
                        client = null
                        // Longer backoff: the iOS pairing sheet needs the user to notice
                        // and tap Pair. 2s * attempt gives a growing window without
                        // hanging forever on a truly absent radio.
                        delay(2_000L * attempt)
                        continue
                    }
                    client = c
                    connecting = false
                    onBleDebug?.invoke("CONNECTED ✓")
                    userDisconnect = false   // a real connect cancels any pending user-disconnect intent
                    // capture THIS node number + short name for recon
                    // actor/listener binding + self-skip. Owned job: cancelled on
                    // disconnect (a leaked collector from the PREVIOUS radio kept
                    // clobbering identity after a radio swap — Gregory saw the old
                    // radio's a164 where d63a was expected, 2026-11-09).
                    ownNodeJob?.cancel()
                    ownNodeJob = scope.launch {
                        c.ownNode.collect { ni ->
                            if (client === c) ni?.let {
                                ownNodeNum = it.num
                                // proto-Kotlin fields are snake_case (org.meshtastic.proto.User.short_name)
                                ownShort = it.user?.short_name.orEmpty()
                            }
                        }
                    }
                    // FRESH connect semantics: FULL ladder reset + session-start armed
                    // (user rule 2026-10-06 — NOT on background resume).
                    backoff = backoff.fullReset("fresh-connect")
                    engine = SurveyEngine.fromSettings("active", engine.intervalMs)
                    reconnectPolicy.recordSuccess()   // a real connect resets the reconnect backoff
                    onConnState?.invoke("hint:")
                    onConnState?.invoke("connected")
                    // Detect-only on connect (web-onboarding parity): never silently
                    // write the channel. Ready -> Ping; absent -> "needs-provision".
                    checkWardrivingChannel()
                    watchPackets(c)
                    startDropWatch(c)
                    return@launch
                } catch (e: CancellationException) {
                    runCatching { c?.disconnect() }
                    connecting = false
                    throw e
                } catch (e: Exception) {
                    // SEED-TIMEOUT FAST RETRY (2026-12-13): the SDK's hardcoded
                    // SEED_TIMEOUT_MS=10s is too tight for slow radios like 🧪 that take
                    // 12-15s to complete handshake stages 1+2 before seeding even starts.
                    // When we catch a HandshakeTimeout, the bond is already established, so
                    // the next attempt should skip pairing and go straight to handshake —
                    // potentially fitting within the 10s seed window. Retry IMMEDIATELY
                    // (no backoff) to give the radio a second chance while the bond is hot.
                    val isSeedTimeout = e is org.meshtastic.sdk.MeshtasticException.HandshakeTimeout ||
                        (e.message?.contains("Handshake timed out") == true &&
                         e.message?.contains("Seeding") == true)
                    if (isSeedTimeout && attempt < 6) {
                        onBleDebug?.invoke("seed timeout — retrying immediately (bond already established)")
                        runCatching { c?.disconnect() }
                        client = null
                        onConnState?.invoke("hint:")
                        delay(500L)  // brief pause, then retry (no exponential backoff)
                        continue
                    }
                    // Transient mid-connect cancel/timeout (Kable "engine cancelled"):
                    // release this client, back off briefly, and retry up to 6x.
                    lastErr = e.message ?: "unknown"
                    runCatching { c?.disconnect() }
                    client = null
                    onConnState?.invoke("hint:")
                    delay(700L * attempt)
                }
            }
            connecting = false
            onConnState?.invoke("hint:")
            onBleDebug?.invoke("GAVE UP after $attempt attempts — $lastErr")
            onConnState?.invoke("failed: $lastErr")
        }
    }

    /** Cancel an in-flight connect/reconnect attempt (user tapped Cancel).
     *  Distinct from [disconnect]: nothing is connected yet, so there is no session
     *  to end and no drop-watch to suppress — just stop the attempt, release any
     *  partial client, and return to idle so the user can re-pick or retry. */
    fun cancelConnect() {
        scope.launch {
            connectJob?.cancel()
            connectJob = null
            connecting = false
            runCatching { client?.disconnect() }
            client = null
            onConnState?.invoke("disconnected")
        }
    }

    fun disconnect() {
        scope.launch {
            // cancel any in-flight connect attempt so it can't resurrect after us
            connectJob?.cancel()
            connectJob = null
            connecting = false
            userDisconnect = true   // suppress the drop watch: a user un-pair is NOT a drop
            dropWatchJob?.cancel()
            dropWatchJob = null
            packetsJob?.cancel()
            ownNodeJob?.cancel()
            ownNodeJob = null
            runCatching { client?.disconnect() }
            client = null
            wardrivingIndex = null
            ownNodeNum = 0
            ownShort = ""
            lastChUtilPct = null
            lastChUtilAtMs = 0L
            onConnState?.invoke("disconnected")
        }
    }

    /**
     * Mid-session drop watch (t_aa416d9c). The SDK's own AutoReconnectConfig is
     * DISABLED by default, and even when enabled its reconnect re-invokes
     * transport.connect() on the SAME stale peripheral — which fails against
     * Meshtastic's rotating BLE random addresses (the 2026-11-08 bug the
     * live-scan transport exists to work around). So instead of the SDK's
     * reconnect we WATCH the connected client's connection state and, on an
     * unexpected drop, release the stale client and fire [onLinkLost] so the
     * platform side rebuilds the transport from a FRESH scan with bounded
     * exponential backoff (Swift: SurveyController.scheduleReconnectAfterDrop).
     *
     * Suppressed when the user asked to disconnect (userDisconnect): a user
     * un-pair ends the session and is never auto-recovered.
     */
    private fun startDropWatch(c: RadioClient) {
        dropWatchJob?.cancel()
        dropWatchJob = scope.launch {
            c.connection.collect { st ->
                if (userDisconnect) return@collect
                when (st) {
                    is ConnectionState.Disconnected -> {
                        // Only react if THIS client is still the live one — a
                        // stale client from a prior connect must not fire.
                        if (client !== c) return@collect
                        runCatching { c.disconnect() }
                        client = null
                        onLinkLost?.invoke()
                    }
                    else -> { /* Connecting/Connected/Configuring/Reconnecting: fine */ }
                }
            }
        }
    }

    /**
     * Detect-only pass on connect (web-onboarding parity): if the wardriving
     * channel is already present + PSK-matched we're ready to transmit; if it's
     * absent we do NOT write it here — we surface "needs-provision" so the UI
     * can explain provisioning and let the user proceed deliberately.
     */
    private suspend fun checkWardrivingChannel() {
        val c = client ?: return
        val channels = awaitChannels(c, deadlineMs = nowMs() + 20_000L)
            ?: run {
                onConnState?.invoke("no-channels-timeout")
                return
            }
        val found = channels.firstOrNull { it.settings?.name.equals(channelName, ignoreCase = true) }
        if (found != null) {
            if (!pskMatches(found.settings?.psk)) {
                onConnState?.invoke("channel-psk-mismatch-refusing")
                return
            }
            wardrivingIndex = found.index
            onChannelReady?.invoke(found.index)
            return
        }
        // absent: do NOT write — ask the user to proceed via provisionNow().
        onConnState?.invoke("needs-provision")
    }

    /**
     * Explicit, user-initiated provisioning (web "Proceed" + Android provisionNow
     * parity): add the Wardriving secondary channel in a free slot, then READ
     * BACK to VERIFY the node accepted it — never trust the write ack alone.
     */
    fun provisionNow() {
        scope.launch {
            val c = client ?: run { onConnState?.invoke("provision-failed: not connected"); return@launch }
            val channels = awaitChannels(c, deadlineMs = nowMs() + 20_000L)
                ?: run { onConnState?.invoke("no-channels-timeout"); return@launch }
            val found = channels.firstOrNull { it.settings?.name.equals(channelName, ignoreCase = true) }
            if (found != null) {
                if (pskMatches(found.settings?.psk)) {
                    wardrivingIndex = found.index
                    onChannelReady?.invoke(found.index)
                } else {
                    onConnState?.invoke("channel-psk-mismatch-refusing")
                }
                return@launch
            }
            // absent -> provision in the lowest free secondary slot, then verify.
            val slot = ChannelHelpers.findEmptySlot(channels, 8) ?: run {
                onConnState?.invoke("no-free-secondary-slot")
                return@launch
            }
            val newChannel = Channel.Builder()
                .index(slot)
                .role(Channel.Role.SECONDARY)
                .settings(
                    ChannelSettings.Builder()
                        .name(channelName)
                        .psk(ByteString.of(*parseHex(channelPskHex)))
                        .module_settings(ModuleSettings.Builder().position_precision(positionPrecision).build())
                        .build()
                )
                .build()
            val write = c.admin.setChannel(newChannel)
            if (write !is AdminResult.Success) {
                onConnState?.invoke("provision-failed: $write")
                return@launch
            }
            val readBack = c.admin.getChannel(ChannelIndex(slot))
            val got = (readBack as? AdminResult.Success)?.value
            val verified = got != null &&
                got.settings?.name.equals(channelName, ignoreCase = true) &&
                pskMatches(got.settings?.psk)
            if (!verified) {
                onConnState?.invoke("provision-readback-UNVERIFIED-not-transmitting")
                return@launch
            }
            wardrivingIndex = slot
            onChannelReady?.invoke(slot)
        }
    }

    /** Poll the client's channel table until non-null or deadline (bridge parity). */
    private suspend fun awaitChannels(c: RadioClient, deadlineMs: Long): List<Channel>? {
        while (true) {
            c.channels.value?.let { return it }
            if (nowMs() >= deadlineMs) return null
            delay(100)
        }
    }

    private suspend fun watchPackets(c: RadioClient) {
        packetsJob?.cancel()
        packetsJob = scope.launch {
            c.packets.collect { pkt ->
                val decoded = pkt.decoded
                // decoded text on any channel → surface for the journal ("heard").
                val text = runCatching { decoded?.payload?.utf8() }.getOrNull()
                val port = runCatching { decoded?.portnum?.value }.getOrNull() ?: 0
                val from = pkt.from
                val pktId = pkt.id
                // relay_node = the node that relayed THIS packet into OUR radio
                // (MeshPacket.relay_node), as the recon node saw it (Android parity).
                val relay = runCatching { pkt.relay_node }.getOrNull() ?: 0
                // hops: hopStart - hopLimit when either present (0 = direct hear).
                val hops = if (pkt.hop_start != 0 || pkt.hop_limit != 0) pkt.hop_start - pkt.hop_limit else 0
                // skip our OWN echoes (a node hears its own packet re-broadcast).
                val isSelf = ownNodeNum != 0 && from == ownNodeNum

                if (text != null && text.isNotEmpty() && port == 1 /* TEXT_MESSAGE */) {
                    onHeardText?.invoke(text, pkt.rx_rssi ?: 0)
                    // P3: the web's STRICT survey-text contract (WARD_POS_RE,
                    // app.js:2416 `^0\|-?\d+(\.\d+)?\|-?\d+(\.\d+)?$`) — replaces the
                    // old loose "0|" prefix + parts>=3 (which accepted 1e5 exponents
                    // and trailing junk the server rejects).
                    val strictWardPos = WARD_POS_RE.matches(text)
                    // REAL rx metrics of THIS packet (0 = firmware supplied none);
                    // flag bodies omit zeros, never synthesize rssi/snr.
                    val rxRssi = pkt.rx_rssi ?: 0
                    val rxSnr = pkt.rx_snr.toDouble()
                    // RECON (web/Android parity): a FOREIGN `0|lat|lon` wardriving
                    // survey report heard on RF → forward to the server as an
                    // observation (src="obs"), extending coverage past the server's
                    // own RF ear. Never forward our own node (would self-prove).
                    if (!isSelf && strictWardPos) {
                        onReconText?.invoke(from, text, pktId, relay, hops)
                    } else if (isSelf && strictWardPos) {
                        // IMPLICIT ACK: our own survey echoed back by the mesh = delivered.
                        val p = text.split("|")
                        if (p.size >= 3) {
                            val ilat = p[1].toDoubleOrNull()
                            val ilon = p[2].toDoubleOrNull()
                            if (ilat != null && ilon != null) onImplicitAck?.invoke(ilat, ilon, pktId, rxRssi, rxSnr, hops)
                        }
                    }
                }
                // FOREIGN POSITION heard → co-travel evidence; the SERVER is the
                // authority that scores it and mints pink (no local co-travel engine).
                if (!isSelf && port == PortNum.POSITION_APP.value && decoded != null) {
                    val pos = runCatching { Position.ADAPTER.decode(decoded.payload!!) }.getOrNull()
                    // latitude_i/longitude_i are nullable in this SDK; skip a packet
                    // with no real coords rather than forward a fake 0,0 companion.
                    val latI = pos?.latitude_i
                    val lonI = pos?.longitude_i
                    if (latI != null && lonI != null) {
                        // REAL rx_rssi/rx_snr of the triggering packet (0 = none);
                        // the heard flag omits them when absent — never fabricated.
                        onPositionHeard?.invoke(from, latI, lonI, relay, hops, pkt.rx_rssi ?: 0, pkt.rx_snr.toDouble(),
                            pktId, pos?.precision_bits ?: 0, pos?.altitude, pkt.via_mqtt,
                            pkt.transport_mechanism.value)
                    }
                }
                // TELEMETRY_APP (port 67): device_metrics.channel_utilization
                // feeds the ChannelUtilizationGate via freshChUtilPct() in
                // tick(). Mirrors Android SurveyForegroundService.kt:875-877
                // (same SDK 0.2.0 decode; no sender filter there, none here).
                // A malformed payload just leaves the last good reading.
                if (port == PortNum.TELEMETRY_APP.value && decoded != null) {
                    decodeChannelUtilization(decoded.payload)?.let { u -> recordChUtil(u, nowMs()) }
                }
            }
        }
    }

    // ================= survey tick =================

    /**
     * One smartTick — the SHARED decision path (backoff.track → SmartPing.decide).
     * Swift feeds: position, this cell's green/ts/rank from its loaded grid, the
     * utilization % if known, and the current survey mode. Returns whether to ping.
     */
    fun tick(
        lat: Double,
        lon: Double,
        nowMs: Long,
        modeActive: Boolean,
        cellGreen: Boolean,
        cellGreenTs: Long,
        cellRank: Int,
        cellKnown: Boolean,
        gridHasData: Boolean,
        utilPct: Int?,
    ): TickResult {
        engine = engine.withMode(if (modeActive) SurveyMode.ACTIVE else SurveyMode.PASSIVE)
        // PASSIVE HARD GATE (Gregory field report 2026-11-27: an iOS "passive"
        // session auto-TX'd want_ack pings every ~21 s — server ear logged them
        // hops=0 at -66 dBm). Root cause: SmartPing.decide is mode-BLIND
        // (PingDecisionInput carries no survey mode) and this tick returned its
        // verdict under PASSIVE too (session-start/fixed/refresh reasons all
        // ping=true). Android survived only because its SERVICE gates separately
        // (SurveyForegroundService "MODE GATE"); the shared tick was the hole.
        // Passive NEVER transmits, never steps the ladder, never touches the
        // utilization gate — the decision is not even computed.
        if (engine.mode == SurveyMode.PASSIVE) {
            return TickResult(false, "passive", 0L)
        }
        val c = GridMath.latLonToCell(lat, lon)
        // Smart-OFF freeze (Gregory 2026-12-12: "if smarting is disabled the
        // time should be at a max of 20s (the configured usual timer)"; web
        // parity — app.js smartTick never runs with smartCfg.enabled false).
        // Fixed-cadence pings used to step the ladder 20→60→…→3600 s across an
        // OFF session, inflating the displayed wait and poisoning the ramp on
        // re-enable. While Smart is off the ladder does not move at all.
        backoff = backoff.trackIfEnabled(c.x, c.y, cellRank, cfg.enabled)
        gate = ChannelUtilizationGate.next(gate, utilPct, cfg, nowMs)
        val blocks = ChannelUtilizationGate.blocks(gate, cfg, nowMs)
        val view = if (cellKnown) CellView(cellGreen, cellGreenTs, cellRank) else null
        val decision = SmartPing.decide(
            PingDecisionInput(
                smartEnabled = cfg.enabled,
                nowMs = nowMs,
                lastPingAtMs = backoff.lastPingAtMs,
                gateBlocks = blocks,
                current = view,
                gridHasData = gridHasData,
                backoffMs = backoff.nextWaitMs(cfg, cfg.enabled),
                sessionStart = backoff.sessionStart,
                cfg = cfg,
            )
        )
        // ladder stepping mirrors the Android service: judge the previous cycle
        // (frozen while Smart is OFF — see trackIfEnabled above)
        if (decision.ping && !cellGreen) backoff = backoff.stepOnPollIfEnabled(cellRank, cfg, cfg.enabled)
        // Skip-dot classification (Gregory 2026-11-29): ship the classification
        // WITH the verdict so paint layers never re-derive it from reason
        // strings (the smart-off pink-dot bug was exactly that drift).
        return TickResult(decision.ping, decision.reason, backoff.nextWaitMs(cfg, cfg.enabled),
                          if (decision.ping) DotSkip.NONE
                          else PingDecision.classify(decision.reason, cfg.enabled))
    }

    /** LIVE countdown to the next allowed ping (ms): lastPingAtMs + interval − now.
     *  Same schedule SmartPing/backoff gate uses, so the iOS chip counts down instead
     *  of resetting to the fixed interval every tick. 0 = ping is due / no ping yet.
     *  Smart-OFF floor (Gregory 2026-12-12): with Smarting disabled the wait is the
     *  configured usual timer (intervalFloorMs, 20 s) — the ladder must never leak
     *  into a displayed wait while Smart is off ("the time at a max of 20s"). */
    fun nextPingInMs(nowMs: Long): Long {
        val last = backoff.lastPingAtMs
        if (last == 0L) return 0L            // session start: first ping is due now
        return maxOf(0L, last + backoff.nextWaitMs(cfg, cfg.enabled) - nowMs)
    }

    /** Smart-ping switch (user 2026-10-31 UI request): toggles the ladder-backoff
     *  scheduler in SmartPing.decide. Off = fixed-interval cadence (cfg default path). */
    fun setSmart(on: Boolean) {
        cfg = cfg.copy(enabled = on)
    }

    /** Fire one verified-channel survey ping: `0|lat|lon`, want_ack by SDK design.
     *  @deprecated v0 puts coordinates on the mesh; use [sendPingGuid] (GUID v2,
     *  2026-11-28 board t_db1a19b3). Server still accepts v0 forever for old apps. */
    @Deprecated("v0 leaks coordinates on RF — use sendPingGuid")
    fun sendPing(lat: Double, lon: Double) {
        sendRaw("0|${fmt5(lat)}|${fmt5(lon)}")
    }

    /** GUID v2 parity with Android DotSyncSpool.surveyGuid(): 8 hex + '1'
     *  version token (9 chars; no '.'/possible → no coordinate constructible). */
    fun surveyGuid(): String {
        val hex = "0123456789abcdef"
        return buildString(9) {
            val rnd = kotlin.random.Random.Default
            repeat(8) { append(hex[rnd.nextInt(16)]) }
            append('1')
        }
    }

    /** v2 survey ping: broadcast `2|<guid>`; the caller registered
     *  guid->coords INTERNET-side first (fail-closed for privacy regardless —
     *  an unregistered guid is unresolvable server-side). */
    fun sendPingGuid(guid: String) = sendRaw("2|$guid")

    private fun sendRaw(text: String) {
        val c = client ?: run { onPingResult?.invoke(false, "not connected"); return }
        val idx = wardrivingIndex ?: run { onPingResult?.invoke(false, "no verified Wardriving channel"); return }
        scope.launch {
            try {
                val handle: MessageHandle = c.sendText(text = text, channel = ChannelIndex(idx))
                when (val outcome = handle.await()) {
                    is SendOutcome.Success -> onPingResult?.invoke(true, "acked")
                    is SendOutcome.Failure -> onPingResult?.invoke(false, "${outcome.reason}")
                    else -> onPingResult?.invoke(false, "pending?")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onPingResult?.invoke(false, e.message ?: "send failed")
            }
        }
    }
    /** Mark the tick as fired (re-arms the engine timer; preserves ramp). */
    fun markPolled(nowMs: Long) {
        backoff = backoff.copy(lastPingAtMs = nowMs, sessionStart = false)
    }

    /**
     * P1 tapback reaction send (web app.js:2007-2016 + radio.js sendReaction
     * ~1475 parity): transmit the SERVER-CHOSEN glyph as a reaction to
     * `replyId` on the verified Wardriving channel. The observer never chooses
     * the glyph. Wire shape verified byte-for-byte against radio.js
     * encodeReactionData/encodeMeshPacket: Data{portnum=TEXT_MESSAGE_APP,
     * payload=glyph UTF-8, reply_id, emoji=1} + MeshPacket{to, channel,
     * want_ack} — the SDK's sendReaction builds exactly this (upstream, zero
     * hand-rolled protobuf per project rule).
     */
    fun sendReaction(glyph: String, replyId: Int, channelIndex: Int) {
        val c = client ?: run { onReactionResult?.invoke(false, "not connected"); return }
        val idx = wardrivingIndex ?: run { onReactionResult?.invoke(false, "no verified Wardriving channel"); return }
        scope.launch {
            try {
                c.sendReaction(emoji = glyph, channel = ChannelIndex(idx), replyId = replyId)
                onReactionResult?.invoke(true, "reply=0x${(replyId.toUInt()).toString(16)} ch=$idx")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onReactionResult?.invoke(false, e.message ?: "reaction send failed")
            }
        }
    }

    /** Background resume: preserve the earned ramp — NEVER full-reset here. */
    fun resumePreservingRamp() {
        backoff = backoff.reconnectPreservingRamp()
    }

    /** Cell key for Swift's grid loading (server-parity math). */
    fun cellX(lat: Double, lon: Double): Int = GridMath.latLonToCell(lat, lon).x
    fun cellY(lat: Double, lon: Double): Int = GridMath.latLonToCell(lat, lon).y

    /** Grid loading from Swift-parsed /api/grid rows. Ranks/green are computed
     *  Swift-side FROM THE SERVER LADDER (/api/ladder — never hard-coded), so
     *  the bridge just stores server truth. */
    fun loadGrid(rows: List<GridRowInput>) {
        grid = GridIndex.of(rows.associate { r ->
            Cell(r.cellX, r.cellY) to GridRow(green = r.green, provenTs = r.lastTsMs, rank = r.rank)
        })
    }

    /** Incremental grid update (t_95510b1d F2): returns changed-cell count;
     *  identical input is a no-op instead of a full GridIndex rebuild. */
    fun updateGrid(rows: List<GridRowInput>): Int {
        val next = rows.associate { r ->
            Cell(r.cellX, r.cellY) to GridRow(green = r.green, provenTs = r.lastTsMs, rank = r.rank)
        }
        return grid.apply(next)
    }

    /** Delta grid update (drawer-perf 2026-12-23): upsert ONLY the changed
     *  cells — O(delta) instead of updateGrid's O(all-rows) associate+diff on
     *  the main thread. Mirrors the ?since= merge path (GridIndex.upsert);
     *  untouched cells survive, so this is safe for delta polls. The full
     *  resync backstop still uses updateGrid/loadGrid (decay re-base + drops). */
    fun upsertGrid(rows: List<GridRowInput>): Int {
        if (rows.isEmpty()) return 0
        val delta = rows.associate { r ->
            Cell(r.cellX, r.cellY) to GridRow(green = r.green, provenTs = r.lastTsMs, rank = r.rank)
        }
        return grid.upsert(delta)
    }

    fun gridSize(): Int = grid.size()

    // ================= helpers =================

    private fun pskMatches(psk: ByteString?): Boolean {
        if (psk == null) return false
        return psk.toByteArray().contentEquals(parseHex(channelPskHex))
    }

    private fun parseHex(s: String): ByteArray {
        require(s.length % 2 == 0) { "psk hex must have even length" }
        return ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun fmt5(v: Double): String {
        val neg = v < 0
        val scaled = (if (neg) -v else v) * 100000.0
        val whole = scaled.toLong()
        val rem = scaled - whole
        val r5 = if (rem >= 0.5) whole + 1 else whole
        val s = r5.toString().padStart(6, '0')
        return (if (neg) "-" else "") + s.dropLast(5) + "." + s.takeLast(5)
    }

    fun nowMs(): Long = nowEpochMs()
}

/**
 * Decode a TELEMETRY_APP payload's `device_metrics.channel_utilization` (%),
 * or null when the payload is malformed or carries no such field. Pure: a
 * missing field is IGNORED (caller keeps the last good reading), never zeroed.
 */
internal fun decodeChannelUtilization(payload: ByteString): Int? =
    runCatching { Telemetry.ADAPTER.decode(payload) }.getOrNull()
        ?.device_metrics?.channel_utilization?.toInt()

/**
 * Bounded exponential-backoff reconnect policy (t_aa416d9c). PURE + unit-testable
 * (no coroutines / no BLE) so the reconnect-retry behavior is proven on the JVM
 * without a radio. Used by the Swift side to pace automatic reconnects after a
 * transient BLE drop: try, fail, wait, try again — up to [maxAttempts], with the
 * delay doubling each failure (capped at [maxDelayMs]) and reset on success.
 *
 * Why bounded: Meshtastic rotates its BLE random address, so a missed live
 * advertisement fails the connect; retrying a few times with growing gaps recovers
 * from a transient drop WITHOUT hammering a dead/out-of-range node forever.
 */
class ReconnectPolicy(
    private val initialDelayMs: Long = 2_000L,
    private val maxDelayMs: Long = 30_000L,
    private val maxAttempts: Int = 6,
) {
    private var attempts = 0

    /** Number of reconnect attempts made so far (0 = fresh). */
    val attemptCount: Int get() = attempts

    /** True once [maxAttempts] failures have been recorded — stop retrying. */
    val exhausted: Boolean get() = attempts >= maxAttempts

    /** Delay before the NEXT attempt (call only when [exhausted] is false). */
    fun nextDelayMs(): Long =
        (initialDelayMs * (1L shl (attempts - 1).coerceAtLeast(0)))
            .coerceAtMost(maxDelayMs)

    /** Record a FAILED attempt; returns whether another attempt is allowed. */
    fun recordFailure(): Boolean {
        attempts++
        return !exhausted
    }

    /** Record a SUCCESS: reset the counter so a later drop starts fresh. */
    fun recordSuccess() { attempts = 0 }

    /** Full reset (e.g. a fresh user-initiated connect). */
    fun reset() { attempts = 0 }
}

/** Platform clock (Foundation-based on iOS). */
internal expect fun nowEpochMs(): Long

internal expect suspend fun bleTransportFor(
    identifier: String,
    name: String?,
    onDebug: ((String) -> Unit)? = null,
): org.meshtastic.sdk.RadioTransport

/** Grid row input bridged from Swift (/api/grid parse; rank/green via server ladder). */
data class GridRowInput(
    val cellX: Int,
    val cellY: Int,
    val green: Boolean,
    val rank: Int,
    val lastTsMs: Long,
)

/** The tick verdict surfaced to Swift: ping?, why, and the current ladder wait. */
data class TickResult(val ping: Boolean, val reason: String, val waitMs: Long,
                     val skip: DotSkip = DotSkip.NONE)
