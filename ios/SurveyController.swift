// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import Foundation
import CoreLocation
import SwiftUI
import WidgetKit
import WardrivingShared

/// Drives the survey: position → shared-Kotlin tick decision → verified-channel
/// ping; polls the server grid/ladder/nodes/noise; keeps the bounded journal;
/// queues /api/report payloads with core PendingReports semantics.
/// Decision logic is NOT here — it lives in the shared Kotlin engines verbatim.

/// Isolated map-state feed (drawer-perf 2026-12-23): grid/node/dot/route/
/// position publishes re-evaluate ONLY the views that observe THIS object
/// (MapPane, GridStatsChip) — never ContentView.body + the drawer tree.
/// SurveyController proxies these names so internal call sites are unchanged.
final class MapFeed: ObservableObject {
    @Published var rows: [ServerClient.GridRow] = []
    @Published var nodes: [ServerClient.NodeInfo] = []
    @Published var dots: [SessionDot] = []
    /// P34 web-parity session route (app.js refreshSessionPath): the session's
    /// OWN GPS-locked positions — moved here with the other map inputs.
    @Published var route: [CLLocationCoordinate2D] = []
    @Published var position: CLLocationCoordinate2D?
    /// Set while the painted grid came from the DISK cache (t_1befd442), nil
    /// once live server truth has painted — the chip annotates "saved HH:mm".
    /// Published on EVERY successful grid fetch, so it must not churn the
    /// drawer tree (was @Published on SurveyController).
    @Published var gridRetainedAt: Date?

    var gridRetainedTime: String {
        guard let at = gridRetainedAt else { return "" }
        let f = DateFormatter()
        f.dateFormat = "HH:mm"
        return f.string(from: at)
    }
}

/// Isolated 1 Hz ping countdown (drawer-perf 2026-12-23): the per-second
/// survey tick re-evaluates ONLY the small countdown views that observe this —
/// not the whole view tree (was @Published countdown on SurveyController: a
/// guaranteed 1 Hz full-body re-eval while surveyOn).
final class PingClock: ObservableObject {
    @Published var seconds: Int = 0
}

@MainActor
final class SurveyController: NSObject, ObservableObject, CLLocationManagerDelegate {

    // UI state
    @Published var connState = "offline"
    /// Pairing UX hint shown while connecting (t_a8f3d240). Set from the bridge's
    /// non-lifecycle "hint:" token; empty = nothing to show.
    @Published var connectHint = ""
    // BLE debug panel (2026-12-13): the connect-scan's ground truth, shown on-device so
    // a field failure is readable without console capture (Gregory: "same error" was
    // ambiguous between scan-empty and connect-timeout; the wireless console drops).
    @Published var bleDebugLines: [String] = []
    // Persisted (AppSettings.bleDebugOn, default TRUE during the 🧪 bonding
    // investigation — Gregory 2026-12-13). didSet persists every user toggle; the
    // init() restore assigns BEFORE settings is usable in a didSet, so the restore
    // path writes explicitly and this guard keeps the two from fighting.
    @Published var showBleDebug = false {
        didSet { if isRestoringBleDebug == false { settings.bleDebugOn = showBleDebug } }
    }
    private var isRestoringBleDebug = true   // suppress didSet-persist during init restore
    @Published var channelIdx = -1
    // Radio-gated primary button + provisioning onboarding (web parity). The
    // bridge detects the wardriving channel on connect; if absent it emits
    // "needs-provision" and we present a screen that explains provisioning and
    // lets the user PROCEED. Never offer Ping until connected AND provisioned.
    @Published var provisioningInProgress = false
    @Published var showProvisioning = false
    @Published var provisionMessage = ""

    /// The three phases of the radio — drives the primary drawer button.
    enum RadioPhase { case notConnected, needsProvision, ready }
    var radioPhase: RadioPhase {
        if connState != "connected" { return .notConnected }
        if channelIdx < 0 { return .needsProvision }
        return .ready
    }
    @Published var btPoweredOn = false
    @Published var devices: [RadioScanner.Found] = []
    @Published var surveyOn = false      // loop armed when the node connects (web parity: no master toggle)
    @Published var modeActive = true     // true = auto-TX (active), false = passive (listen/forward only)
    // auto-reconnect / arm bookkeeping
    private var connectedId: String = ""       // CoreBluetooth id of the node we're (auto)connecting to
    private var sessionRadioId = ""            // radio THIS session was driven from — a swap starts a NEW session
    private var connectedName: String = ""
    private var surveyArmed = false            // survey loop started once, on first connect
    private var autoReconnectAttempted = false // try the saved node at most once per launch
    private var lastResumeReconnectAt: TimeInterval = 0 // foreground-flap debounce for the resume redial
    /// Last foreground-resume timestamp (drawer-perf 2026-12-23): the poll
    /// loops yield ~1.2 s after it so iOS re-render + BLE redial + first poll
    /// never stack on the main actor at once.
    private var lastResumeAt: TimeInterval = 0
    /// Mid-session reconnect loop task (t_aa416d9c): bounded exponential-backoff
    /// reconnect after an unexpected BLE drop. Cancelled on a successful connect,
    /// a manual connect, or a user disconnect.
    private var reconnectTask: Task<Void, Never>?
    @Published var smartOn = true
    @Published var lastFix: String = "no fix yet"
    // GPS FLOOR (parity with Android `gpsLocked || accuracy<=80m` + the web GPS-floor
    // rule): a coarse fix must NEVER mint a cell/ack/recon observation — at highway
    // speed (~60-70 mph) a coarse fix lands in the WRONG cell.
    // drawer-perf 2026-12-23: PLAIN var, not @Published — no view reads it
    // (gpsLocked derives from it; the chip shows accuracy inside lastFix).
    // Publishing it per GPS fix re-evaluated the whole view tree ~1 Hz for
    // nothing.
    var gpsAccuracyM: Double = -1
    // Widget / Live Activity mirror (Variant C): session-scoped "new cells"
    // = gridRows keys first seen during this app-process session, and the
    // last snapshot write time for the >=2 s write throttle.
    private var sessionSeenCellKeys: Set<String> = []
    private var sessionNewCells = 0
    private var lastSnapshotWrite: Date?
    private let liveActivityManager = SurveyLiveActivityManager()
    private let gpsGateM: Double = 80.0
    var gpsLocked: Bool { gpsAccuracyM >= 0 && gpsAccuracyM <= gpsGateM }
    private var implicitAckAt: [String: Int64] = [:]      // implicit-ack per-cell throttle
    @Published var lastDecision = "—"
    /// Isolated 1 Hz ping countdown (drawer-perf 2026-12-23): its own
    /// ObservableObject so the per-second tick re-evaluates ONLY the small
    /// countdown views (chip slot, drawer "Next in" row) — not ContentView.body
    /// + the whole drawer tree. Was @Published countdown on this object: a
    /// guaranteed 1 Hz full-tree re-eval while surveyOn (the churn behind the
    /// drawer-scroll/jank reports).
    let pingClock = PingClock()
    @Published var pingCount = 0
    @Published var heard: [String] = []
    @Published var journal: [String] = []
    /// Map-state feed (drawer-perf 2026-12-23): grid/nodes/dots/route/position/
    /// retained-timestamp live on their own ObservableObject, so grid/node/dot
    /// publishes re-evaluate ONLY MapPane + GridStatsChip (which observe it) —
    /// never ContentView.body + the drawer tree. The computed proxies below
    /// keep EVERY internal SurveyController call site unchanged.
    let mapFeed = MapFeed()
    var gridRows: [ServerClient.GridRow] {
        get { mapFeed.rows }
        set { mapFeed.rows = newValue }
    }
    /// On-screen error banner for TX-not-attempted (no radio/no channel).
    /// Distinct from provisioning errors: this is "ping attempted but radio
    /// not ready" — the user must see it, not just a log line.
    @Published var txError: String? = nil
    /// Timestamp of last TX error (for auto-clear after 10s).
    private var txErrorAt: Date? = nil
    /// TEST HOOK (-centerOn=lat,lon): when set, ContentView eases the map camera
    /// to this coordinate so an XCUITest can frame a specific coverage cell for
    /// screenshot validation. nil = normal behavior (user/autofit controls camera).
    @Published var testCameraCenter: CLLocationCoordinate2D? = nil
    /// Set while the painted grid came from the DISK cache (t_1befd442), nil
    /// once live server truth has painted — the status chip annotates retained
    /// display as "saved HH:mm" so it's visually distinct from a live grid.
    /// Lives on mapFeed (published per successful grid fetch → must not churn
    /// the drawer tree); proxy keeps internal call sites unchanged.
    var gridRetainedAt: Date? {
        get { mapFeed.gridRetainedAt }
        set { mapFeed.gridRetainedAt = newValue }
    }
    var nodes: [ServerClient.NodeInfo] {
        get { mapFeed.nodes }
        set { mapFeed.nodes = newValue }
    }
    var position: CLLocationCoordinate2D? {
        get { mapFeed.position }
        set { mapFeed.position = newValue }
    }
    @Published var queueCount = 0
    @Published var noiseText = "—"
    @Published var clientId = ""
    var dots: [SessionDot] {
        get { mapFeed.dots }
        set { mapFeed.dots = newValue }
    }
    @Published var selectedDot: SessionDot?
    // Leaderboard (drawer section): fetched on first drawer open + explicit
    // Reload only — never on the 5 s poll loop or per-render.
    @Published var leaderboard: ServerClient.Leaderboards?
    @Published var leaderboardLoading = false
    @Published var leaderboardFailed = false
    private var leaderboardLoaded = false

    // persisted settings (UserDefaults prefs + Keychain credentials via
    // AppSettings/SecureStore; Android Settings.kt parity keys)
    @Published var reconOn = true
    // Follow-my-location: PERSISTED user preference (Gregory 2026-11-30 —
    // "a new setting on iOS to follow the users location flag like we do on
    // the PWA", then "retain user preference"). Unlike Android's per-session
    // toggle, this one survives relaunches. Behavior gate identical to web/
    // Android: only PRECISE fixes move the camera (web isImpreciseFix warn /
    // Android gpsLocked<=80m), 10 m jitter floor (shared core FollowGate),
    // and the toggle follows ONLY explicit taps (Gregory rule 2026-10-25).
    @Published var followOn = false
    // Colorblind palette (t_738baf47): persisted user choice (AppSettings.palette,
    // Android 'palette' key parity). Drives CellPalette paint + the drawer picker.
    @Published var paletteName = "default"
    // Node badges on the map (t_19bde4e2): persisted; default visible. Pure
    // render gate — hiding never stops the server node poll.
    @Published var showNodes = true
    @Published var reconCount = 0
    @Published var heardCount = 0
    let settings = AppSettings()

    // engine pieces
    let bridge = RadioBridge()
    /// P34 web-parity session route (app.js refreshSessionPath, dashed line
    /// #3b82f6): the session's OWN GPS-locked positions — every dot event that
    /// arms the web route (poll/report/rx/skip dots) appends here. Not foreign
    /// heard positions (the web route excludes "radio"-source dots the same way).
    /// Lives on mapFeed (map input; drawer-perf 2026-12-23 isolation).
    var routePoints: [CLLocationCoordinate2D] {
        get { mapFeed.route }
        set { mapFeed.route = newValue }
    }
    /// TEST HOOK (-wvNodeNum <hex>): stand-in node number so the top-bar chip can
    /// be proven in the simulator where no radio is present (Gregory-visible chip).
    var nodeNumOverride: UInt32?
    /// TEST HOOK (-wvNodeShort <s>): stand-in user short name (chip precedence path).
    var nodeShortOverride: String?
    /// TEST HOOK (-wvFakeConnected): renders the connected chrome on the simulator.
    /// Bridge lifecycle callbacks can still overwrite connState when a real radio
    /// connects — acceptable for a sim-only UI proof.
    func fakeConnectedForTests() { connState = "connected"; channelIdx = 0 }
    /// Chip identity, Meshtastic semantics (Gregory 2026-11-09): the radio's
    /// USER-ASSIGNED short name (e.g. "d63a") wins; lower-16-bit hex of the node
    /// number ("%04x") is only the fallback when no short name is set; nil = 📡.
    var nodeShortId: String? {
        let s = nodeShortOverride ?? bridge.myNodeShortName()
        if !s.isEmpty { return s }
        let n = nodeNumOverride ?? UInt32(truncatingIfNeeded: bridge.myNodeNum())
        return n == 0 ? nil : String(format: "%04x", n & 0xFFFF)
    }
    private let scanner = RadioScanner()
    private let server: ServerClient
    private let locationManager = CLLocationManager()
    // P4 web-adaptive cadence (app.js:2959-2961 + 3570): grid 10 s, nodes 30 s,
    // noise 60 s — one differentiated timer per feed, WS pushes drive instant
    // refreshes. No fixed 5 s full-poll of every endpoint.
    private var gridTask: Task<Void, Never>?
    private var nodesTask: Task<Void, Never>?
    private var noiseTask: Task<Void, Never>?
    // P35 server health pill: poll /api/health every 15 s (web setInterval(checkHealth, 15000)).
    private var healthTask: Task<Void, Never>?
    @Published var serverReachable = false
    @Published var serverVersion = ""
    private var tickTask: Task<Void, Never>?
    private var flushTask: Task<Void, Never>?
    private var lastPosition: CLLocationCoordinate2D?
    // recon parity throttles (web/Android parity: obs 5 s, heard flag per-cell 10 s)
    private var lastReconForwardAt: Int64 = 0
    private var heardFlagPostAt: [String: Int64] = [:]
    private var lastSurveyPacketId: Int?
    /// Position of the in-flight ping whose mesh ack has not resolved yet. The
    /// report is queued AFTER the ack lands (Android parity, reportAfterAck), so it
    /// must carry the position the ack belongs to — stored here at send time.
    private var pendingPingPos: CLLocationCoordinate2D?
    private var sessionDots = SessionDots()
    /// D1/D6: durable per-dot sync spool (survives relaunch; server acks trim it).
    private let dotSpool = DotSyncSpool()
    private var dotsSyncTask: Task<Void, Never>?
    /// D5: drawer/banner pending-sync count (updated after each flush/ack).
    @Published var pendingDotsSync = 0
    /// Sync-exception band (Gregory 2026-11-27): non-nil ONLY while the spool
    /// is genuinely stalled (≥10 attempted cycles, zero acks) with dots
    /// pending. Drives the "Dots not syncing" banner — never a resume notice.
    @Published var dotsStall: (count: Int, minutes: Int)?
    private var bandLogged: (count: Int, minutes: Int)?
    /// Session id sent with dot batches (same id the /api/sessions rows key on).
    private var dotsSessionId: String?
    /// Set only when WE asked for the disconnect (user tapped); consumed by
    /// the conn-state callback so an auto-reconnectable drop never ends the
    /// session (D3).
    private var intentionalDisconnect = false
    /// D4: the restore window measures from the LAST DOT, not the save time
    /// (a crash may write a frozen savedAt while dots still flow).
    private var lastDotAt = Date.distantPast

    // server ladder — SEEDED with the shipping green_top defaults (t_08a23705;
    // Android LiveState.ladder = Ladder.DEFAULT parity, Ladder.swift mirrors
    // core/.../net/Ladder.kt:25-29) so a FAILED /api/ladder can never blank
    // smart-skip / skip-dots: the old empty collections computed rank 0 /
    // green=false for every status — a silent death. The first successful
    // fetch fully replaces both; the server stays the ONLY source of ladder
    // TRUTH (defaults are bootstrap-only — a teal_top bench ships fine).
    // All ladder decisions (TTL / force / coalescing / never-blank) live in
    // the pure, unit-tested LadderState (t_ece69f0e) — refreshLadder only
    // performs the network fetch and applies its result.
    var ladderState = LadderState.bootstrap
    /// Log a fetch failure once until the next success, not on every 10 s poll.
    private var ladderFailLogged = false

    private var logBuf: [String] = []
    private let reports = ReportQueue()

    override init() {
        server = ServerClient(settings: settings)
        super.init()
        reconOn = settings.reconEnabled   // persisted; default ON (PWA/Android parity)
        followOn = settings.followMe      // persisted follow preference (Gregory 2026-11-30)
        paletteName = settings.paletteName   // persisted colorblind palette (t_738baf47)
        showNodes = settings.showNodes       // persisted node-badge visibility (t_19bde4e2)
        // BLE debug panel: persisted, default ON during the 🧪 bonding investigation
        // (Gregory 2026-12-13: "keep ble debug on by default until this issue is fully
        // resolved"). Restored before first render so a relaunch keeps the trace visible.
        showBleDebug = settings.bleDebugOn
        isRestoringBleDebug = false   // restore done — later user toggles now persist
        // Smart-ping toggle is a persisted preference (Android/web parity):
        // restore BEFORE the first tick so a relaunch never silently runs the
        // ladder while the user had Smart off (Gregory 2026-12-12 iOS report:
        // "smart ping off doesn't work as expected on iOS").
        smartOn = settings.smartEnabled
        bridge.setSmart(on: smartOn)
    }

    func bootstrap() {
        // bridge callbacks → UI (all hopped to main actor already by our queue choice)
        // Mid-session unexpected drop (t_aa416d9c): the shared bridge's drop
        // watch fired onLinkLost after releasing the stale client. Surface the
        // reconnecting… state + drive the bounded-backoff reconnect HERE
        // (foregrounded) so a transient BLE drop recovers WITHOUT the user
        // re-picking the node. User-initiated disconnect never reaches this
        // branch (intentionalDisconnect + the bridge's userDisconnect flag
        // suppress the drop watch entirely).
        bridge.onLinkLost = { [weak self] in Task { @MainActor in
            guard let self else { return }
            guard !self.intentionalDisconnect else { return }   // user un-pair: no auto-reconnect
            // Only recover a link that was actually UP this session (surveyArmed):
            // a launch auto-reconnect failure arrives as "failed:", not a drop.
            guard self.surveyArmed else { return }
            self.connState = "reconnecting…"
            self.log("link lost — auto-reconnect scheduled")
            self.scheduleReconnectAfterDrop()
        }}
        // BLE debug telemetry → on-device panel AND server (2026-12-13). Bounded ring
        // so a long session can't grow it unbounded; newest last. The server POST
        // mirrors the PWA radio.js clientLog so a native connect failure/success is
        // readable from the server log without on-screen reading or console capture.
        bridge.onBleDebug = { [weak self] line in Task { @MainActor in
            guard let self else { return }
            self.bleDebugLines.append(line)
            if self.bleDebugLines.count > 40 { self.bleDebugLines.removeFirst(self.bleDebugLines.count - 40) }
            self.server.clientDebug("ios-ble", line)
        }}
        bridge.onConnState = { [weak self] s in Task { @MainActor in
            guard let self else { return }
            self.log("conn: \(s)")
            if s.hasPrefix("hint:") {
                self.connectHint = String(s.dropFirst("hint:".count))
                return
            }
            if s == "connected" || s == "disconnected" || s.hasPrefix("failed:") {
                self.connectHint = ""
            }
            // Only connection-LIFECYCLE tokens may change connState. Provisioning
            // notices (needs-provision / psk / slot / readback) arrive WHILE the
            // radio is CONNECTED; clobbering connState with them makes radioPhase
            // collapse to .notConnected (button reverts to "Connect Radio") and makes
            // provisionNow()'s `guard connState == "connected"` fail (button no-op).
            let connStates: Set<String> = ["connected", "connecting…", "disconnected", "reconnecting…"]
            let isConnState = connStates.contains(s) || s.hasPrefix("connecting…") || s.hasPrefix("failed:") || s.hasPrefix("reconnecting…")
            if isConnState { self.connState = s; self.publishWidgetSnapshot() }
            // Connect-lifecycle → server (2026-12-13): report WHICH radio connected or
            // failed, so the server log shows the 🧪 outcome without on-screen reading.
            // The PWA already does this via radio.js clientLog; iOS had no equivalent.
            if s == "connected" || s == "disconnected" || s.hasPrefix("failed:") {
                let who = self.connectedName.isEmpty ? String(self.connectedId.prefix(8)) : self.connectedName
                self.server.clientDebug("ios-conn", "\(s) [\(who)]")
            }
            if s == "connected" {
                // A successful (re)connect ends any in-flight drop-reconnect loop
                // and resets its backoff (t_aa416d9c).
                self.reconnectTask?.cancel()
                self.reconnectTask = nil
                self.bridge.reconnectPolicy.recordSuccess()
                if await self.server.ensureKey() {
                    self.clientId = await self.server.clientId
                    self.log("registered client \(self.clientId.prefix(8))")
                }
                // Remember this node so we can auto-reconnect it on next launch.
                if !self.connectedId.isEmpty {
                    self.settings.lastNodeId = self.connectedId
                    self.settings.lastNodeName = self.connectedName
                }
                // RADIO SWAP = SESSION RESET (Gregory 2026-11-27: "changing
                // radio should clear the old session and start a new session").
                // A session belongs to the radio it was driven from; a new
                // radio is a new walk. Hand the offline spool one flush chance
                // (unsynced rows stay durable there — retention rule intact),
                // close the old server session, wipe the local store + route
                // + map paint, then open a FRESH session with a new
                // dotsSessionId. Same-radio reconnects (auto-reconnect,
                // background resume) carry the same connectedId and KEEP the
                // session — that pairing is what the 30-min restore is for.
                if self.sessionRadioId.isEmpty {
                    self.sessionRadioId = self.connectedId
                } else if !self.connectedId.isEmpty, self.connectedId != self.sessionRadioId {
                    self.log("radio changed → closing old session, fresh dots")
                    self.flushDotsSyncQuickly()
                    self.closeSessionNow(reason: "radio-change")
                    self.clearStoreIfSynced(reason: "radio-change")
                    self.sessionDots = SessionDots()
                    self.routePoints = []
                    self.syncDots()               // repaints the overlay empty
                    self.lastSessionStartAt = 0   // bypass the 60-s cooldown
                    self.startSessionIfNeeded()   // stamps a new dotsSessionId (D1)
                    self.sessionRadioId = self.connectedId
                }
                // Arm the survey loop the first time a node connects (no master toggle).
                if !self.surveyArmed { self.surveyArmed = true; self.setSurvey(on: true) }
                // Radio (re)connect = session (re)start: refetch the ladder
                // NOW, regardless of TTL (t_34d4d99a), so a WARD_LADDER
                // hot-switch is adopted without an app restart. The forced
                // flag survives an in-flight fetch and is consumed by the
                // next refreshLadder that actually starts one.
                self.ladderState.refreshForced = true
                Task { @MainActor in await self.refreshLadder(force: true) }
                return
            }
            // Provisioning gate (web-onboarding parity): while a connected radio
            // isn't verified yet, explain it and let the user proceed via
            // provisionNow(). Any provisioning failure keeps the screen open.
            let fails: Set<String> = ["provision-readback-UNVERIFIED-not-transmitting",
                                       "no-free-secondary-slot",
                                       "no-channels-timeout",
                                       "channel-psk-mismatch-refusing"]
            if s == "needs-provision" || fails.contains(s) || s.hasPrefix("provision-failed") {
                self.provisionMessage = Self.provisionCopy(for: s)
                self.provisioningInProgress = false
                self.showProvisioning = true
            } else if s == "disconnected" || s.hasPrefix("failed") {
                // D3: distinguish intentional un-pair (session end NOW) from a
                // brief drop (session stays open, TTL is the backstop).
                if self.intentionalDisconnect {
                    self.intentionalDisconnect = false
                    self.log("radio un-paired by user — ending session")
                    self.flushDotsSyncQuickly()
                    self.closeSessionNow(reason: "radio-disconnect")
                }
                // A failed connect/reconnect attempt: reset the launch one-shot
                // guard so maybeAutoReconnect can RETRY (t_aa416d9c root cause #1)
                // and record the failure against the mid-session backoff policy so
                // the reconnect loop paces its next attempt (root cause #2/#3).
                if s.hasPrefix("failed:") {
                    self.autoReconnectAttempted = false
                    self.bridge.reconnectPolicy.recordFailure()
                }
                self.channelIdx = -1
                self.provisioningInProgress = false
                self.showProvisioning = false
            }
        }}
        bridge.onChannelReady = { [weak self] idx in Task { @MainActor in
            guard let self else { return }
            self.channelIdx = idx.intValue
            self.provisioningInProgress = false
            self.showProvisioning = false
            self.provisionMessage = ""
            self.log("wardriving channel verified slot \(idx.intValue)")
        }}
        bridge.onPingResult = { [weak self] ok, desc in Task { @MainActor in
            guard let self else { return }
            let acked = ok.boolValue
            self.log(acked ? "ping acked" : "ping failed: \(desc)")
            if acked {
                self.pingCount += 1
                // web parity markDotAcked: exact ackId (stamped by
                // onSurveyPacketId) first, newest-pending fallback only if the
                // id did not stick; then seed the ACK-RECEIVED dot (web
                // addAckDot: "the position where a client received an ack is
                // valuable data to grow the map").
                _ = self.sessionDots.ack(requestId: self.lastSurveyPacketId.map { UInt32(bitPattern: Int32($0)) })
                self.addAckDot(at: self.lastPosition ?? self.position, requestId: self.lastSurveyPacketId)
                self.syncDots()
            } else {
                // Web/Android parity (app.js:2642, SurveyForegroundService.kt:626):
                // DO NOT redden on failed/pending ack. The dot stays PENDING and
                // the reaper (expirePending, 28s timeout) handles it. This matches
                // the web reference which only calls reportAckedFact on successful
                // acks and lets the timeout reaper turn unresolved dots red.
                // The dot stays gray while waiting for the mesh ack window.
                self.log("ping not acked yet — dot stays pending until timeout")
                // If the send never happened (no radio/channel), surface an error
                self.showTxErrorIfNeeded(desc: desc)
            }
            // ── the fix: report AFTER the mesh ack resolves, stating the real ack
            // state (Android parity: reportAfterAck → maybeQueueReport). Posting the
            // position only at send time with client_acked=false was why cells under
            // CYAN (acked) dots stayed RED: server classify() had no ack evidence and
            // returned DROP. client_acked=true here promotes the cell to RX (cyan).
            if let pos = self.pendingPingPos ?? self.lastPosition {
                self.queueReport(pos, acked: acked)
                self.pendingPingPos = nil
                // web reportAckedFact: a SECOND acked fact at the CURRENT
                // position when the ack lands — skipped when it falls in the
                // same 300 m cell as the first (same-cell dedupe: one POST
                // per cell). Gated on GPS + real ack, like web.
                if acked, self.gpsLocked, let cur = self.lastPosition {
                    let a = SessionDots.parityCell(pos.latitude, pos.longitude, size: 300)
                    let b = SessionDots.parityCell(cur.latitude, cur.longitude, size: 300)
                    if a.x != b.x || a.y != b.y { self.queueReport(cur, acked: true) }
                }
            }
        }}
        // ── IMPLICIT ACK (web parity): our OWN survey echoed back by a router = the
        // mesh DELIVERED our packet even if the direct want_ack handle didn't resolve.
        // Promote the breadcrumb to cyan + upload client_acked=true at the embedded
        // position (server classify is monotone, so a later ack can't demote a green). ──
        bridge.onImplicitAck = { [weak self] lat, lon, pkt, rssi, snr, hops in Task { @MainActor in
            guard let self else { return }
            guard self.settings.reportOverInternet else { return }
            let la = lat.doubleValue, lo = lon.doubleValue   // KotlinDouble wrappers → Double
            // web parity onImplicitAck: THE dot that sent the echoed packet goes
            // cyan — match by the echoed pkt id, not by guessing recency.
            _ = self.sessionDots.ack(requestId: UInt32(bitPattern: Int32(pkt.intValue)))
            self.addAckDot(at: self.lastPosition ?? self.position, requestId: pkt.intValue)
            self.syncDots()
            let cx = Int(self.bridge.cellX(lat: la, lon: lo))
            let cy = Int(self.bridge.cellY(lat: la, lon: lo))
            let key = "\(cx),\(cy)"
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            if now - (self.implicitAckAt[key] ?? 0) < 10000 { return }            // per-cell throttle
            self.implicitAckAt[key] = now
            // REAL rx metrics of the echoing packet (0 = firmware supplied none →
            // omit; never synthetic like the web's legacy rssi:-70/snr:6).
            self.queueReport(CLLocationCoordinate2D(latitude: la, longitude: lo), acked: true,
                             rssi: rssi.intValue != 0 ? rssi.intValue : nil,
                             snr: snr.doubleValue != 0 ? snr.doubleValue : nil,
                             hops: hops.intValue)
            self.log("implicit ack (our ping echoed) → cyan @ \(cx),\(cy)")
        }}
        bridge.onHeardText = { [weak self] text, rssi in Task { @MainActor in
            guard let self else { return }
            self.heard.insert("\(rssi.intValue)dBm  \(text)", at: 0)
            if self.heard.count > 50 { self.heard.removeLast() }
            self.addRxDot()   // web parity markRx: purple burst dot (coalesced)
        }}
        // ── RECON forward (web/Android parity): a FOREIGN `0|lat|lon` wardriving
        // survey text heard on RF → POST src="obs" so the server combos recon and
        // updates cells (teal/yellow/co-travel) past its own RF ear. Never self. ──
        bridge.onReconText = { [weak self] from, text, pktId, relay, hops in Task { @MainActor in
            guard let self, self.settings.reconEnabled, self.settings.reportOverInternet else { return }
            guard let pos = self.lastPosition, self.gpsLocked else { return }   // obs needs a locked fix
            // P3 web parity (WARD_POS_RE, app.js:2416): STRICT anchored shape
            // ^0|-?\d+(\.\d+)?|-?\d+(\.\d+)?$ — the old loose "0|" prefix +
            // parts>=3 check accepted 1e5 exponents and trailing junk.
            guard self.isWardPos(text) else { return }
            let parts = text.split(separator: "|")
            guard parts.count >= 3, let lat = Double(parts[1]), let lon = Double(parts[2]) else { return }
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            if now - self.lastReconForwardAt < 5000 { return }   // throttle (web parity)
            self.lastReconForwardAt = now
            var body: [String: Any] = [
                "src": "obs", "observer_role": "recon", "app_id": AppSettings.appId,
                "actor_node": NSNumber(value: from.uint32Value),          // the heard node (unsigned)
                "listener_node": NSNumber(value: UInt32(bitPattern: self.bridge.myNodeNum())),
                "lat": lat, "lon": lon,                                            // where WE heard it was
                "obs_lat": pos.latitude, "obs_lon": pos.longitude,             // our own position
                "hops": hops.intValue, "portnum": "TEXT_MESSAGE_APP",
                "pkt_id": NSNumber(value: pktId.uint32Value),
            ]
            if relay.intValue != 0 { body["relay_node"] = NSNumber(value: relay.uint32Value) }
            self.reports.enqueue(body); self.queueCount = self.reports.size
            self.reconCount += 1
            self.log("recon-forward actor=0x\(String(from.uint32Value, radix: 16)) @ \(String(format: "%.5f,%.5f", lat, lon)) hops=\(hops.intValue)")
        }}
        // ── PURPLE client_heard flag + co-travel evidence: we heard incidental
        // foreign RF traffic HERE. Marks a purple dot locally and posts a
        // client_heard flag naming the companion + its coords → the SERVER scores
        // co-travel and mints pink (server is the authority; no local engine). ──
        bridge.onPositionHeard = { [weak self] from, latI, lonI, relay, hops, rssi, snr, pktId, precisionBits, alt, viaMqtt, transportMechanism in Task { @MainActor in
            guard let self, let pos = self.lastPosition, self.gpsLocked else { return }  // obs needs a locked fix
            // Blink fix (diagnostic 2026-11-23): a stationary repeater re-broadcasts
            // one foreign node's position every few seconds — a new dot PER PACKET
            // accumulated ~500 purple dots and repainted the map forever. Coalesce
            // per (node, ~11 m cell): re-heard = refresh ONE dot in place (newest
            // position wins); only a moved companion paints a new dot.
            self.addForeignHeardDot(node: from.uint32Value, at: pos)
            self.heardCount += 1
            // ── RECON FORWARD (t_f97380ae, Android forwardReconPosition / PWA
            // reconForwardBody parity): a FOREIGN standard POSITION_APP heard
            // over RF → POST src="obs" so the server records it src='recon'.
            // RF-only: MQTT-heard packets (via_mqtt / transport_mechanism 5)
            // are never forwarded; never our own node. Shares the 5 s throttle
            // with the text recon forward (lastReconForwardAt). lat/lon from
            // the wire 1e7-scaled coords; precision_bits / alt only when the
            // packet carries them, rssi/snr only when reported (0 = none),
            // pkt_id = the wire packet id. ──
            let myNode = UInt32(bitPattern: self.bridge.myNodeNum())
            if self.settings.reconEnabled, self.settings.reportOverInternet,
               !viaMqtt.boolValue, transportMechanism.intValue != 5,
               myNode != 0, from.uint32Value != myNode,
               latI.intValue != 0 || lonI.intValue != 0 {
                let now = Int64(Date().timeIntervalSince1970 * 1000)
                if now - self.lastReconForwardAt >= 5000 {
                    self.lastReconForwardAt = now
                    var body: [String: Any] = [
                        "src": "obs", "observer_role": "recon", "app_id": AppSettings.appId,
                        "actor_node": NSNumber(value: from.uint32Value),
                        "listener_node": NSNumber(value: myNode),
                        "lat": Double(latI.intValue) / 1e7, "lon": Double(lonI.intValue) / 1e7,
                        "obs_lat": pos.latitude, "obs_lon": pos.longitude,
                        "hops": hops.intValue, "portnum": "POSITION_APP",
                        "pkt_id": NSNumber(value: pktId.uint32Value),
                        "via_mqtt": false,
                        "transport_mechanism": transportMechanism.intValue,
                    ]
                    if precisionBits.intValue != 0 { body["precision_bits"] = precisionBits.intValue }
                    if let a = alt, a.intValue != 0 { body["alt"] = a.intValue }
                    if rssi.intValue != 0 { body["rssi"] = rssi.intValue }
                    if snr.doubleValue != 0 { body["snr"] = snr.doubleValue }
                    if relay.intValue != 0 { body["relay_node"] = NSNumber(value: relay.uint32Value) }
                    self.reports.enqueue(body); self.queueCount = self.reports.size
                    self.reconCount += 1
                    self.log("recon-forward POSITION_APP actor=0x\(String(from.uint32Value, radix: 16)) hops=\(hops.intValue)")
                }
            }
            // User rule 2026-11-23 (overrides the web 'radio'-source exclusion):
            // purple Intercept is a VALID dot here and the dashed path may run
            // through it — keep extending the route (coalescing above keeps
            // stationary re-hears ONE dot, so a quiet home still doesn't grow).
            guard self.settings.reportOverInternet, self.settings.reconEnabled else { return }
            let cx = Int(self.bridge.cellX(lat: pos.latitude, lon: pos.longitude))
            let cy = Int(self.bridge.cellY(lat: pos.latitude, lon: pos.longitude))
            let key = "\(cx),\(cy)"
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            if now - (self.heardFlagPostAt[key] ?? 0) < 10000 { return }          // per-cell throttle
            self.heardFlagPostAt[key] = now
            var body: [String: Any] = [
                "lat": pos.latitude, "lon": pos.longitude,
                "hops": hops.intValue,
                "actor_node": NSNumber(value: UInt32(bitPattern: self.bridge.myNodeNum())),
                "src": "app", "app_id": AppSettings.appId, "role": "wardriver",
                "client_heard": 1,
                "heard_from": NSNumber(value: from.uint32Value),
                "heard_lat": Double(latI.intValue) / 1e7, "heard_lon": Double(lonI.intValue) / 1e7,
                "pkt_id": self.lastSurveyPacketId.map { NSNumber(value: $0) } ?? NSNull(),
            ]
            // REAL rssi/snr from the triggering packet (0 = firmware supplied
            // none → omit; never the web's synthetic rssi:-70/snr:6).
            if rssi.intValue != 0 { body["rssi"] = rssi.intValue }
            if snr.doubleValue != 0 { body["snr"] = snr.doubleValue }
            if relay.intValue != 0 { body["relay_node"] = NSNumber(value: relay.uint32Value) }
            if !self.settings.activeClientId.isEmpty { body["client_id"] = self.settings.activeClientId }
            self.reports.enqueue(body); self.queueCount = self.reports.size
        }}
        // record the survey TX packet id so the cyan/purple flags can tag pkt_id
        bridge.onSurveyPacketId = { [weak self] id in Task { @MainActor in
            guard let self else { return }
            self.lastSurveyPacketId = id.intValue
            // web parity: the sending dot carries its ackId so exact-match
            // acks, server confirms and co-travel promotions can find it.
            self.sessionDots.stampLatestPending(pktId: id.intValue)
            self.syncDots()
        } }
        // P1 tapback reaction outcome → journal (web clientLog tapback-relayed).
        bridge.onReactionResult = { [weak self] ok, desc in Task { @MainActor in
            guard let self else { return }
            let sent = ok.boolValue   // Kotlin Boolean arrives boxed (onPingResult style)
            self.log(sent ? "tapback-relayed ✓ \(desc)" : "tapback-relay-err: \(desc)")
        } }

        scanner.onPower = { [weak self] on in Task { @MainActor in
            self?.btPoweredOn = on
            if on { self?.maybeAutoReconnect() }
        }}
        scanner.onFound = { [weak self] list in Task { @MainActor in self?.devices = list } }

        locationManager.delegate = self
        locationManager.desiredAccuracy = kCLLocationAccuracyBest
        locationManager.activityType = .automotiveNavigation
        locationManager.allowsBackgroundLocationUpdates = true
        // NEVER let Core Location pause on its own (was true): Apple's own
        // warning on pausesLocationUpdatesAutomatically — for a When-In-Use
        // app a pause ENDS location access until the next launch, and a
        // paused session invites suspension → jetsam kill → lost session.
        // A car idles at lights; "unlikely to move" is exactly our user.
        locationManager.pausesLocationUpdatesAutomatically = false
        locationManager.requestAlwaysAuthorization()

        clientId = settings.activeClientId
        queueCount = reports.size
        // Last-known grid first (t_1befd442): paint this server's disk cache
        // before the first poll resolves. Display only — server truth still
        // drives every update; a successful fetch replaces the file whole.
        loadCachedGridFromDisk()
        restoreSessionFromDisk()   // session retention (Gregory 2026-11-22):
                                   // dots + route + last fix + survey arming
                                   // survive a system kill of the process
        startPolling()
        startLive()
        startFlushTimer()
        startHealthPoll()   // P35: /api/health every 15 s → top-bar version/reach chip
        // Restore persisted transmit mode. The survey LOOP is armed on first connect
        // (see onConnState "connected"), NOT at launch — there is nothing to survey
        // until a node is connected. Auto-reconnect the last node once Bluetooth is on.
        modeActive = (settings.surveyMode == "active")
        Task {
            if await server.checkKey() { log("auth key valid") }
            else if clientId.isEmpty { log("no key yet") }
        }
    }

    // MARK: - radio

    func beginScan() { scanner.startScan(); log("scanning…") }
    func stopScan() { scanner.stopScan() }

    func connect(_ device: RadioScanner.Found) {
        // ignore taps while a connect is already in flight (prevents rival engines)
        if connState == "connecting…" { return }
        // A manual pick supersedes any in-flight auto-reconnect loop (t_aa416d9c).
        reconnectTask?.cancel()
        bridge.reconnectPolicy.reset()
        connectedId = device.id.uuidString
        connectedName = device.name
        stopScan()
        connState = "connecting…"
        bleDebugLines = []   // fresh trace per connect attempt (2026-12-13 debug panel)
        log("connect \(device.name)")
        bridge.connect(identifier: device.id.uuidString, name: device.name)
    }

    /// Cancel an in-flight connect/reconnect attempt (user tapped Cancel). Stops the
    /// bounded-backoff loop AND the bridge's connect job, returning to idle so the
    /// user can re-pick a node or retry. Distinct from disconnect(): nothing is
    /// connected yet, so there is no session to end (intentionalDisconnect stays false).
    func cancelConnect() {
        reconnectTask?.cancel()
        reconnectTask = nil
        autoReconnectAttempted = false   // allow a fresh auto/manual attempt later
        log("connect cancelled by user")
        bridge.cancelConnect()
    }

    func disconnect() {
        // D3 (2026-11-25): the user un-pairing the radio IS a session end.
        // A brief drop that auto-reconnects never takes this path — it only
        // closes the server row via the 30-min TTL if the node never returns.
        intentionalDisconnect = true
        reconnectTask?.cancel()   // a user un-pair cancels any auto-reconnect loop
        bridge.disconnect()
    }

    /// Best-effort auto-reconnect to the last used node when Bluetooth comes on, so a
    /// driver isn't forced to re-pick it every launch. Silent on failure — the primary
    /// button simply shows "Connect Radio" for manual selection. Kable uses a direct
    /// (non-autoConnect) connect, so an out-of-range saved node fails fast (and the
    /// connect path's 3x backoff applies) rather than hanging on launch.
    ///
    /// RETRY on failure (t_aa416d9c root cause #1): the old one-shot guard
    /// (autoReconnectAttempted=true, never reset) gave up for the WHOLE launch on
    /// the first failed attempt — and Meshtastic rotates its BLE random address, so
    /// a missed live advertisement fails the first connect. On "failed:" we now
    /// RESET the guard and re-arm via the bounded-backoff reconnect loop, so a
    /// transient launch failure recovers without the user re-picking the node.
    private func maybeAutoReconnect() {
        guard !autoReconnectAttempted else { return }
        autoReconnectAttempted = true
        let id = settings.lastNodeId
        guard !id.isEmpty else { return }
        guard connState != "connected", connState != "connecting…" else { return }
        connectedId = id
        connectedName = settings.lastNodeName
        // A launch auto-reconnect failure must RETRY, not give up for the whole
        // launch (t_aa416d9c root cause #1): on "failed:" the guard is reset and
        // the bounded-backoff loop takes over. Start the loop's backoff fresh.
        bridge.reconnectPolicy.reset()
        connState = "connecting…"
        log("auto-reconnect \(connectedName.isEmpty ? String(id.prefix(8)) : connectedName)…")
        bridge.connect(identifier: id, name: connectedName)
        // If the attempt FAILS, onConnState("failed:") resets autoReconnectAttempted
        // and records the failure; the bounded-backoff loop then retries so a
        // transient launch miss (Meshtastic's rotating BLE address) recovers
        // without a manual re-pick. The loop self-cancels on "connected".
        startReconnectLoop(id: id, logPrefix: "launch reconnect")
    }

    // MARK: - mid-session reconnect (t_aa416d9c root causes #2/#3)

    /// Schedule a bounded exponential-backoff reconnect after an UNEXPECTED mid-session
    /// drop (the bridge's drop watch fired onLinkLost). Uses the shared ReconnectPolicy
    /// (2 s → 4 s → 8 s → … capped at 30 s, up to 6 attempts, reset on success) so we
    /// recover from a transient BLE drop WITHOUT hammering a dead/out-of-range node and
    /// WITHOUT the user re-picking it. User-initiated disconnect never reaches here
    /// (intentionalDisconnect + the bridge's userDisconnect flag suppress the watch).
    /// Each attempt goes through bridge.connect() — the SAME fresh-scan path a manual
    /// pick uses — so the 2026-11-08 live-advertisement fix + bonding-aware windows +
    /// pairing hint are all preserved. The UI sees "reconnecting…" (set by onLinkLost)
    /// then "connecting…" (from bridge.connect) via the existing connState channel.
    private func scheduleReconnectAfterDrop() {
        let id = connectedId.isEmpty ? settings.lastNodeId : connectedId
        guard !id.isEmpty else { return }
        if connectedId.isEmpty {
            connectedId = id
            connectedName = settings.lastNodeName
        }
        startReconnectLoop(id: id, logPrefix: "reconnect", showFailureOnExhaust: true)
    }

    /// The bounded exponential-backoff reconnect loop (shared by the launch and
    /// mid-session drop paths). Never stacks: cancels any prior loop first.
    /// Self-cancels on "connected" (onConnState also records the success); a new
    /// drop re-fires onLinkLost → scheduleReconnectAfterDrop → fresh loop.
    /// `showFailureOnExhaust` surfaces a visible "failed:" chip when the budget is
    /// spent (mid-session drop); the launch path stays quiet (the Connect Radio
    /// button is the manual fallback there).
    private func startReconnectLoop(id: String, logPrefix: String, showFailureOnExhaust: Bool = false) {
        reconnectTask?.cancel()
        reconnectTask = Task { [weak self] in
            guard let self else { return }
            while !Task.isCancelled {
                // Stop if the link came back or a fresh connect superseded us.
                guard self.connState != "connected",
                      !self.connState.hasPrefix("connecting…") else { return }
                guard !self.intentionalDisconnect else { return }   // user un-paired meanwhile
                guard !self.bridge.reconnectPolicy.exhausted else {
                    self.log("\(logPrefix): giving up after \(self.bridge.reconnectPolicy.attemptCount) attempts")
                    if showFailureOnExhaust {
                        self.connState = "failed: radio not reachable (auto-reconnect exhausted)"
                    }
                    return
                }
                let delayMs = self.bridge.reconnectPolicy.nextDelayMs()
                self.log("\(logPrefix): attempt \(self.bridge.reconnectPolicy.attemptCount + 1) in \(Int(delayMs / 1000)) s")
                try? await Task.sleep(nanoseconds: UInt64(delayMs) * 1_000_000)
                if Task.isCancelled { return }
                guard !self.intentionalDisconnect else { return }
                self.connState = "connecting…"
                self.bridge.connect(identifier: id, name: self.connectedName)
                // Wait for this attempt to settle (connected / failed / dropped again)
                // before the next backoff tick. "connected" cancels this task + resets
                // the policy (onConnState); "failed:" is recorded there too and loops;
                // a new drop re-fires onLinkLost which cancels this task + restarts fresh.
                try? await Task.sleep(nanoseconds: 20_000_000_000)  // 20 s settle window
                if Task.isCancelled { return }
                if self.connState == "connected" {
                    self.bridge.reconnectPolicy.recordSuccess()
                    return
                }
                if self.connState == "reconnecting…" {
                    // dropped again mid-attempt: onLinkLost already cancelled this
                    // task and restarted the loop fresh — nothing to record here.
                    return
                }
                // "failed:" was already recorded by onConnState's failed branch
                // (which also reset the launch one-shot guard); loop paces the next try.
            }
        }
    }

    // MARK: - survey loop

    /// Publish the widget / Live Activity snapshot (Variant C). Throttled to
    /// >= 2 s between App Group writes unless forced (survey toggle). The
    /// snapshot is a status mirror only: the widget/LA never write back and
    /// never change survey mode. New-cell counting is defined in
    /// GATES.carplay-c-widget.md (first-seen cell keys this session).
    private func publishWidgetSnapshot(force: Bool = false) {
        let now = Date()
        if !force, let last = lastSnapshotWrite, now.timeIntervalSince(last) < 2 {
            return
        }
        for r in gridRows where !sessionSeenCellKeys.contains(r.cellKey) {
            sessionSeenCellKeys.insert(r.cellKey)
            sessionNewCells += 1
        }
        let snapshot = SurveySnapshot(
            surveyOn: surveyOn, modeActive: modeActive, connState: connState,
            nodeName: settings.lastNodeName,
            cellsScanned: gridRows.count, newCells: sessionNewCells,
            gpsLocked: gpsLocked, gpsAccuracyM: gpsAccuracyM,
            heatStrip: SurveySnapshot.sampleHeatStrip(gridRows.map(\.status)),
            updatedAt: now.timeIntervalSince1970)
        if SurveySnapshotStore.write(snapshot) {
            lastSnapshotWrite = now
            WidgetCenter.shared.reloadAllTimelines()
        }
        liveActivityManager.sync(with: snapshot, force: force)
    }

    func setSurvey(on: Bool) {
        surveyOn = on
        settings.surveyOn = on   // arming survives a process kill (restore at boot)
        publishWidgetSnapshot(force: true)
        log(on ? "survey ON (\(modeActive ? "active" : "passive"))" : "survey OFF")
        if !on {  // closed map = a finished wardrive: store + server + freeze
            clearStoreIfSynced(reason: "survey-off")
            persistenceSuspended = true
            closeSessionNow(reason: "survey-off")
        }
        if on {
            startSessionIfNeeded()
            locationManager.startUpdatingLocation()
            tickTask?.cancel()
            tickTask = Task { [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    self?.tickOnce()
                }
            }
        } else {
            tickTask?.cancel(); tickTask = nil
            pingClock.seconds = 0
        }
    }

    /// drawer-perf 2026-12-23: lastDecision is @Published and read by the
    /// drawer summary + smart-pause notice. Several paths re-assign the SAME
    /// string every second (awaiting-channel/GPS while waiting) — @Published
    /// fires objectWillChange even on equal values, so each was a free
    /// full-tree re-eval at the tick rate. Gate on actual change.
    private func setDecision(_ s: String) {
        if lastDecision != s { lastDecision = s }
    }

    /// When survey is running in auto-TX on a connected, provisioned radio but
    /// smart has NOT scheduled a ping (countdown == 0), explain WHY instead of
    /// leaving the countdown slot blank (Gregory 2026-11-07: notify when
    /// smart-pause is applied). Mirrors SmartPing.decide reasons: "covered" =
    /// green/fresh skip, "utilization" = airtime backoff, plus the survey-level
    /// GPS / provisioning holds.
    /// drawer-perf 2026-12-23: countdown arrives as a parameter (it lives on
    /// the isolated PingClock now); called ONLY from the small countdown views
    /// so the drawer tree never depends on the 1 Hz value.
    func smartPauseNotice(countdownSeconds: Int) -> String? {
        guard surveyOn, smartOn, modeActive,
              connState == "connected", radioPhase == .ready,
              countdownSeconds == 0 else { return nil }
        let d = lastDecision.lowercased()
        if d.contains("awaiting gps") { return "⏳ Waiting for GPS (<262 ft)" }
        if d.contains("awaiting channel") { return "⚙️ Provision radio first" }
        if d.contains("covered") { return "✓ Proven here — paused" }
        if d.contains("utilization") { return "📡 Airtime busy — holding" }
        if d.contains("congested") { return "📡 Cell congested — holding" }
        if d.contains("refresh") { return "Coverage holding — re-check" }
        if d.contains("floor") { return "Min interval — holding" }
        if d.contains("no data") || d.contains("nodata") { return "No coverage data yet" }
        if d.contains("discovery") { return "Discovery hold" }
        return "Smart paused"
    }

    func setMode(active: Bool) {
        modeActive = active
        settings.surveyMode = active ? "active" : "passive"
        setDecision("mode=\(active ? "active" : "passive")")
    }

    func setSmart(on: Bool) {
        smartOn = on
        settings.smartEnabled = on   // persist — survives an iOS background kill (Android/web parity)
        bridge.setSmart(on: on)
        log("smart ping \(on ? "ON (ladder backoff)" : "OFF (fixed cadence)")")
    }

    func setRecon(on: Bool) {
        reconOn = on
        settings.reconEnabled = on
        log("recon \(on ? "ON (forward foreign pings I hear → server)" : "OFF")")
    }

    /// User tapped "Proceed with provisioning": write the channel + read-back
    /// verify (the bridge reports ready on success, which dismisses the screen).
    func provisionNow() {
        guard connState == "connected" else { log("provision: connect a radio first"); return }
        provisioningInProgress = true
        provisionMessage = "Provisioning… writing the “Wardriving” channel and verifying read-back…"
        bridge.provisionNow()
    }
    func dismissProvisioning() { showProvisioning = false }

    /// Web-onboarding parity copy for each provisioning phase / failure state.
    private static func provisionCopy(for s: String) -> String {
        if s == "needs-provision" {
            return "This radio isn't on the wardriving mesh yet. Proceeding adds a “Wardriving” secondary channel carrying the mesh's shared PSK, then reads it back to confirm your radio accepted it — we never trust the write ack alone. Your PSK must match the mesh (Meshtastic app → Channels → PSK)."
        }
        if s.hasPrefix("provision-failed") {
            return "Provisioning write failed. Keep the radio powered and close, then proceed again."
        }
        switch s {
        case "provision-readback-UNVERIFIED-not-transmitting":
            return "Your radio didn't confirm the channel on read-back. Power-cycle it, stay close, then proceed again."
        case "no-free-secondary-slot":
            return "All 7 secondary channels are in use. Remove one in the Meshtastic app, then proceed."
        case "no-channels-timeout":
            return "Couldn't read the radio's channel list. Stay connected, then proceed again."
        case "channel-psk-mismatch-refusing":
            return "A “Wardriving” channel exists but its PSK doesn't match the mesh. Set it in Meshtastic app → Channels → PSK."
        default:
            return "Proceed to provision this radio onto the wardriving mesh."
        }
    }

    func pingNow() {
        guard let pos = lastPosition else { log("ping-now: no fix — holding"); return }
        guard connState == "connected", channelIdx >= 0 else {
            let msg = "Radio not connected — cannot transmit"
            log("ping-now: \(msg)")
            showTxError(msg)
            return
        }
        guard gpsLocked else { 
            let msg = "GPS not locked (<80m) — ping held"
            log("ping-now: \(msg)")
            showTxError(msg)
            return
        }
        pendingPingPos = pos
        // Web/Android parity: add the pending dot BEFORE sending, but sendSurveyPing
        // must succeed for the dot to stay. If the send fails (no radio/channel),
        // the onPingResult handler will NOT redden it (the reaper handles timeouts).
        addPendingDot(pos)
        sendSurveyPing(CLLocation(latitude: pos.latitude, longitude: pos.longitude))
        bridge.markPolled(nowMs: bridge.nowMs())
        setDecision("manual")
    }

    /// GUID v2 send path (2026-11-28, board t_db1a19b3): mint a guid, fire the
    /// internet-side registration (guid+coords) async, and put ONLY `2|<guid>`
    /// on the mesh. A lost registration leaves the guid unresolvable server-side
    /// (grid heals never / late) but leaks nothing on RF — coordinates never
    /// touch the mesh. Android parity: SurveyForegroundService.sendPing.
    private func sendSurveyPing(_ pos: CLLocation) {
        let guid = bridge.surveyGuid()
        Task { [weak self] in
            guard let self else { return }
            let ok = await self.server.registerSurveyGuid(guid: guid,
                                                          lat: pos.coordinate.latitude,
                                                          lon: pos.coordinate.longitude)
            if !ok {
                await MainActor.run { self.log("guid \(guid) unregistered (offline) — coverage may lag") }
            }
        }
        bridge.sendPingGuid(guid: guid)
    }

    private func tickOnce() {
#if DEBUG
        DrawerPerfProbe.notePollEvent()
#endif
        reapExpiredPendingDots()   // web parity reaper: runs even while waiting
        guard surveyOn, let pos = lastPosition, channelIdx >= 0 else {
            if surveyOn { setDecision(channelIdx < 0 ? "awaiting channel" : "awaiting GPS fix") }
            return
        }
        // GPS FLOOR: don't ping / mint a cell from a coarse fix (wrong-cell risk at speed).
        guard gpsLocked else { setDecision("awaiting GPS fix (<80 m)"); return }
        // MODE GATE (Gregory 2026-11-27): passive = web parity "no AUTO TX".
        // The bridge tick is now hard-gated too, but stopping HERE also keeps
        // passive from minting SKIP dots (the else-branch below paints
        // black/white/PINK — that plus the bogus pending→red cycle is what
        // produced "dots in passive"). No bridge call, no backoff churn, no
        // dots at all. Manual "Ping now" stays available (pingNow()).
        guard modeActive else {
            setDecision("passive")
            pingClock.seconds = 0
            return
        }
        let cx = Int(bridge.cellX(lat: pos.latitude, lon: pos.longitude))
        let cy = Int(bridge.cellY(lat: pos.latitude, lon: pos.longitude))
        let key = "\(cx),\(cy)"
        let row = gridMap[key]
        let res = bridge.tick(
            lat: pos.latitude, lon: pos.longitude,
            nowMs: bridge.nowMs(),
            modeActive: modeActive,
            cellGreen: row?.green ?? false,
            cellGreenTs: row?.lastTsMs ?? 0,
            cellRank: row?.rank ?? Int32(0),
            cellKnown: row != nil,
            gridHasData: !gridRows.isEmpty,
            // Live channel utilization decoded from TELEMETRY_APP in
            // RadioBridge.watchPackets (nil when never seen / stale >300s).
            utilPct: bridge.freshChUtilPct(nowMs: bridge.nowMs())
        )
        setDecision("\(res.reason) (\(cx),\(cy))")
        if res.ping {
            pendingPingPos = pos
            // Web/Android parity: add the pending dot BEFORE sending. If the send
            // fails (no radio/channel), the onPingResult handler will NOT redden it —
            // the reaper handles timeouts after 28s.
            addPendingDot(pos)
            sendSurveyPing(CLLocation(latitude: pos.latitude, longitude: pos.longitude))
            bridge.markPolled(nowMs: bridge.nowMs())
            log("tick→ping \(res.reason)")
        } else {
            // SKIP DOT — classification fix (Gregory 2026-11-29): consume the
            // SHARED engine's res.skip (RadioBridge.TickResult.skip) instead of
            // mapping reason strings here. The field bug: every non-covered/
            // congested reason — incl. "fixed" with smart OFF and "floor" —
            // fell through to pink .skipOther, painting breadcrumbs every
            // sub-floor tick. NONE (smart off / session-start) and PENDING
            // (countdown draining toward an imminent send) paint NO dot.
            // COVERED -> black, UTILIZATION -> white; oldest-collapse rule
            // (2026-11-25) still governs how those two survive in a cell.
            let kind: DotKind?
            switch res.skip {
            case .covered: kind = .covered
            case .utilization: kind = .congested
            default: kind = nil
            }
            if let kind {
                let sc = SessionDots.parityCell(pos.latitude, pos.longitude, size: 300)
                let cellKey = "\(sc.x),\(sc.y)"
                let before = sessionDots.all()
                sessionDots.addSkip(pos.latitude, pos.longitude, kind: kind, cellKey: cellKey)
                appendRoutePoint(pos)   // P34 web parity: skip dots extend the route
                // A stationary repeat with nothing to collapse leaves the store
                // bit-identical — publishing it re-renders the whole overlay for
                // free (the 1 s churn behind the blackout report). Skip the
                // publish when the store didn't change.
                if sessionDots.all() != before { syncDots() }
            }
        }
        // LIVE countdown to the next allowed ping (backoff/SmartPing schedule),
        // computed AFTER any ping so it anchors to a fresh lastPingAtMs; ticks down
        // every second until the next ping fires. Passive has no auto-ping (web parity)
        // -> show no countdown. Writes to the ISOLATED PingClock (drawer-perf
        // 2026-12-23): the 1 Hz tick no longer re-evaluates the view tree.
        if modeActive {
            pingClock.seconds = Int(bridge.nextPingInMs(nowMs: bridge.nowMs()) / 1000)
        } else {
            pingClock.seconds = 0
        }
    }

    // MARK: - reports (queue → server; web-client semantics)

    /// Local-only breadcrumb for a freshly-sent ping (gray pending). The server
    /// report is queued separately, AFTER the ack resolves (see queueReport).
    private func addPendingDot(_ pos: CLLocationCoordinate2D) {
        _ = sessionDots.add(pos.latitude, pos.longitude, kind: .pending)
        appendRoutePoint(pos)   // P34: a poll dot arms/extends the session route
        syncDots()
    }

    /// Queue ONE position report, carrying the RESOLVED mesh ack state — Android
    /// parity (`maybeQueueReport`). `client_acked=true` is real `want_ack` success
    /// from `bridge.sendPing`'s `handle.await()`; the server promotes the cell from
    /// born-red DROP to RX (cyan). REAL flag values: rssi/snr/hops arrive ONLY
    /// when a triggering packet actually measured them (implicit-ack echo, heard
    /// packet); a direct-ack report has no measurement of its own packet — those
    /// keys are omitted, never fabricated (Android comment, same rule).
    private func queueReport(_ pos: CLLocationCoordinate2D, acked: Bool,
                             rssi: Int? = nil, snr: Double? = nil, hops: Int? = nil) {
        // P2 web postReport parity: actor_node = the connected radio's own node
        // num (web reportActorNode: 0xDEADBEEF fallback with no radio keeps the
        // actor identifiable); antenna = null on auto (web antennaWireValue).
        // The server sinks node telemetry from actor_node (app.py:1591-1596).
        // P5: no client timestamp — the SERVER stamps (web omits).
        let me = UInt32(bitPattern: bridge.myNodeNum())
        var body: [String: Any] = [
            "lat": pos.latitude, "lon": pos.longitude,
            "src": "app", "app_id": AppSettings.appId,
            "role": "wardriver",
            "client_acked": acked,
            "actor_node": NSNumber(value: me != 0 ? me : 0xDEADBEEF),
            "antenna": NSNull(),
        ]
        if let rssi { body["rssi"] = rssi }
        if let snr { body["snr"] = snr }
        if let hops { body["hops"] = hops }
        // Attribution: tag every report with THIS device's registered client_id
        // (issued by /api/register, backed by the X-API-Key header) so the
        // server credits iOS-sent data to the registered device, not an
        // anonymous app_id. The server re-binds client_id authoritatively from
        // the key, but we send it so the linkage is inspectable end-to-end.
        if !settings.activeClientId.isEmpty { body["client_id"] = settings.activeClientId }
        reports.enqueue(body)
        queueCount = reports.size
    }

    private func startFlushTimer() {
        flushTask?.cancel()
        flushTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(ReportQueue.flushIntervalMs) * 1_000_000)
                // (persist belt removed 2026-11-25: after a lifecycle clear it
                // resurrected live dots; syncDots' own schedulePersist covers
                // continuous saves, background/terminate cover the flush.)
                await self?.flushReports()
                await self?.flushDots()
            }
        }
    }

    func flushReports() async {
        guard settings.reportOverInternet, await server.hasKey else { return }
        let (kept, sent, dropped) = await reports.flush { [server] item in
            await server.postReport(item)
        }
        queueCount = kept
        if sent > 0 || dropped > 0 { log("reports flush: sent=\(sent) dropped=\(dropped) kept=\(kept)") }
    }

    // MARK: - settings actions

    func setReportNet(on: Bool) { settings.reportOverInternet = on; log("report-over-internet=\(on)") }
    func setFollow(on: Bool) {
        // Persisted user preference (Gregory 2026-11-30). Explicit taps only —
        // never auto-enabled on connect (Gregory rule 2026-10-25, web and
        // Android alike). ContentView observes followOn + position for the tick.
        followOn = on
        settings.followMe = on
        log("follow me → \(on ? "on" : "off")")
    }
    /// Colorblind palette picker (t_738baf47). Persists via AppSettings.palette
    /// (Android Settings.palette parity). @Published paletteName drives the map
    /// re-render (CoverageMapView Equatable includes it).
    func setPalette(_ name: String) {
        paletteName = StatusPaletteMirror.names.contains(name) ? name : "default"
        settings.paletteName = paletteName
        log("palette → \(paletteName)")
    }
    /// Node-badge visibility (t_19bde4e2). Persists via AppSettings.showNodes;
    /// @Published showNodes drives the map re-render (CoverageMapView Equatable
    /// includes it). Hiding only gates the Annotation emission — the 30 s
    /// server node poll is untouched, so re-show paints from cached data.
    func setShowNodes(_ on: Bool) {
        showNodes = on
        settings.showNodes = on
        log("show nodes → \(on ? "on" : "off")")
    }
    func setHops(_ v: Int?) { settings.consumedHops = v; log("hops filter=\(v.map(String.init) ?? "off")"); Task { await pollOnce() } }

    // MARK: - server / region (contract v1 §8)

    /// Drawer row: region code when known, else the raw URL, else "not set".
    var serverLabel: String {
        let url = settings.serverBase
        if url.isEmpty { return "not set" }
        let code = settings.activeRegionCode
        return code.isEmpty ? url : code
    }

    /// The region picker finished a connect/switch (settings already written by
    /// the picker): refresh the active-client mirror, drop stale boards, re-poll
    /// the grid, and drain THIS server's queue partition (foreign-srv entries
    /// stay queued — roaming).
    func serverChanged(previousServerBase: String?) {
        clientId = settings.activeClientId
        log("server → \(settings.serverBase) (\(settings.activeRegionCode.isEmpty ? "?" : settings.activeRegionCode))")
        leaderboard = nil
        leaderboardLoaded = false
        // Failed fetches now retain the last-known grid (2026-11-09 drop fix)
        // — that retention must NOT survive a server switch: server A's cells
        // may never paint under server B. Drop retained truth; the switch's
        // own pollOnce re-paints from the new server.
        gridRows = []
        nodes = []
        gridMap = [:]
        gridRetainedAt = nil
        // …then paint the NEW server's OWN disk cache if it has one (file is
        // keyed by server base + verified inside GridDiskStore — another
        // server's rows can never load here, t_1befd442).
        loadCachedGridFromDisk()
        Task { await pollOnce() }
        Task { await flushReports() }

        // Dots are session state OF THE SERVER they were earned on (Gregory
        // 2026-12-01): switching PROD<->DEV (or regions) must never carry the
        // old server's dots/route into the new one's map. Mirrors the
        // radio-change fresh-dots pattern: the per-server-partitioned
        // report/dot queues (contract §8 srv stamping) keep un-delivered
        // uploads queued FOR the old server and roam them back when the
        // user returns — durable offline spool, untouched here. What DOES
        // reset is the session: the old server's disk dot-cache is deleted,
        // live dots + route clear, the overlay repaints empty, and a new
        // dotsSessionId is stamped. Display state never crosses servers.
        if let prevBase = previousServerBase, !prevBase.isEmpty {
            SessionDiskStore.clear(serverBase: prevBase)
        }
        sessionDots = SessionDots()
        routePoints = []
        syncDots()                // repaints the overlay empty
        lastSessionStartAt = 0    // bypass the 60-s cooldown
        startSessionIfNeeded()    // stamps a new dotsSessionId
        log("server switch → fresh dots (session cache cleared)")
    }

    // MARK: - leaderboard (drawer; first-open fetch + Reload only)

    /// Drawer just opened → fetch once per launch (Reload is the refresh path).
    func maybeLoadLeaderboard() {
#if DEBUG
        if leaderboardLoaded || leaderboardLoading {
            DrawerPerfProbe.noteLeaderboardSkipped(cached: leaderboardLoaded)
        } else {
            DrawerPerfProbe.noteLeaderboardStart()
        }
#endif
        guard !leaderboardLoaded, !leaderboardLoading else { return }
        Task { await refreshLeaderboard() }
    }

    func refreshLeaderboard() async {
        guard !leaderboardLoading else { return }
        leaderboardLoading = true
        leaderboardFailed = false
        defer { leaderboardLoading = false }
#if DEBUG
        let fetchStart = CFAbsoluteTimeGetCurrent()
#endif
        // me= identity: prefer THIS radio's node num once paired (ownNodeNum is
        // 0 until known, uint32 like the server's node_num); else the registered
        // client_id; omit entirely when neither is available.
        var me: String?
        let node = UInt32(bitPattern: bridge.myNodeNum())
        if node != 0 { me = String(node) }
        else if !clientId.isEmpty { me = clientId }
        else if !settings.activeClientId.isEmpty { me = settings.activeClientId }
        if let lb = await server.fetchLeaderboards(me: me) {
            leaderboard = lb
            leaderboardLoaded = true
        } else {
            leaderboardFailed = true
        }
#if DEBUG
        DrawerPerfProbe.noteLeaderboardEnd(fetchMs: (CFAbsoluteTimeGetCurrent() - fetchStart) * 1000)
#endif
    }

    // MARK: - TEST HOOKS (launch-argument gated; never alter default behavior)

    /// -demoDots: render breadcrumbs of every kind around the current fix so the
    /// dots layer + route + popup are visually verifiable without RF.
    func injectDemoDots() {
        Task { [weak self] in
            for _ in 0..<20 {
                if self?.lastPosition != nil { break }
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
            guard let self, let pos = self.lastPosition ?? self.position else {
                self?.log("demoDots: no fix yet — TEST HOOK skipped"); return
            }
            let kinds: [DotKind] = [.pending, .acked, .heard, .drop, .obsTeal, .obsYellow, .covered]
            for (i, k) in kinds.enumerated() {
                _ = self.sessionDots.add(pos.latitude + Double(i) * 0.0025,
                                          pos.longitude + Double(i) * 0.0035, kind: k)
            }
            self.syncDots()
            self.log("demoDots injected (\(kinds.count)) — TEST HOOK")
        }
    }

    /// -testReport: enqueue one identifiable sim report and flush immediately,
    /// proving queue → auth → POST → classify end-to-end against the live server.
    func testReportFlush() {
        Task { [weak self] in
            for _ in 0..<20 {
                if self?.lastPosition != nil { break }
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
            guard let self, let pos = self.lastPosition ?? self.position else {
                self?.log("testReport: no fix yet — TEST HOOK skipped"); return
            }
            let body: [String: Any] = [
                "lat": pos.latitude, "lon": pos.longitude,
                "src": "app", "app_id": "wardriving-ios-simtest",
                "role": "wardriver", "client_acked": true,
                "ts": Int64(Date().timeIntervalSince1970 * 1000),
            ]
            self.reports.enqueue(body)
            self.queueCount = self.reports.size
            if await self.server.ensureKey() { await self.flushReports() }
            self.log("testReport queued+flushed — TEST HOOK")
        }
    }

    /// Blink fix (diagnostic 2026-11-23): this fires from many hot paths (rx
    /// dots, acks, lifecycle). Re-publishing the SAME dots re-ran the Map
    /// ForEach diff forever (web repaints a canvas with identical pixels
    /// invisibly; SwiftUI re-hosts Annotation views visibly = the blink).
    /// Publish only when painted content actually differs — same rule as the
    /// grid/nodes render-identity fixes.
    private func dotsPainted(_ a: [SessionDot], _ b: [SessionDot]) -> Bool {
        a.count == b.count && zip(a, b).allSatisfy {
            $0.lat == $1.lat && $0.lon == $1.lon && $0.kind == $1.kind
        }
    }
    private func syncDots() {
        let next = sessionDots.all()
        if dotsPainted(next, dots) { return }
        dots = next
        schedulePersist()
        lastDotAt = Date()
        // D1: every painted dot (positions, ACKs, purple hears) must reach the
        // server — enqueue CURRENT state; server idempotency makes re-sends free.
        dotSpool.enqueue(next.map { dotSyncRow($0) })
        pendingDotsSync = dotSpool.pendingCount
        if dotsSyncTask == nil { dotsSyncTask = Task { await self.flushDots() } }
    }

    /// Wire row for one dot. Cell coords use the dot's own 1e-4° bucket (the
    /// same bucketing dotId uses — a stable key, no grid dependency).
    private func dotSyncRow(_ d: SessionDot) -> DotSyncRow {
        // kind stays the enum NAME in the spool item (the spool's rank/fold
        // logic resolves DotKind(rawValue:) off it). The wire boundary in
        // batch() converts name -> hex for the server (dot-only wire contract,
        // Gregory 2026-12-07). pktId = THE JOIN KEY the server grades the dot
        // by (exact pkt_id match against a retained hearing); without it the
        // dot never climbs to green.
        DotSyncRow(dotId: d.dotId, ts: d.ts, lat: d.lat, lon: d.lon,
                   kind: "\(d.kind)", tier: d.kind.rank,
                   cellX: Int(d.lat * 1e4), cellY: Int(d.lon * 1e4),
                   count: d.kind.isSkipStyle ? max(1, d.skipCount) : 1,
                   firstTs: d.ts, lastTs: d.ts, session: dotsSessionId,
                   pktId: d.pktId)
    }

    /// Batched flush of the dot spool. Acks (not inference) trim it.
    func flushDots() async {
        dotsSyncTask = nil
        guard settings.reportOverInternet, await server.hasKey else { return }
        let (session, rows) = dotSpool.batch()
        guard !rows.isEmpty else {
            pendingDotsSync = 0
            dotSpool.resetIfDrained()   // drained backlog ends any open band
            return
        }
        let acked = await server.postDots(session: session, rows: rows)
        if let acked, !acked.isEmpty {
            dotSpool.markAcked(ids: acked)
            log("dots sync: sent=\(rows.count) acked=\(acked.count) pending=\(dotSpool.pendingCount)")
        } else {
            log("dots sync: retry (kept \(rows.count))")
        }
        // exception band (Gregory 2026-11-27): the banner is an EXCEPTION call,
        // not a pending-count ticker — a cycle with zero acks escalates, the
        // first ack closes it. pendingDotsSync stays the honest drawer count.
        dotSpool.noteSyncAttempt(rows: rows.count, acked: acked?.count ?? 0)
        dotsStall = dotSpool.bannerInfo()
        if let b = dotsStall, bandLogged?.count != b.count || bandLogged?.minutes != b.minutes {
            bandLogged = (b.count, b.minutes)
            log("Dots not syncing — \(b.count) pending for ~\(b.minutes) min (banner)")
        }
        pendingDotsSync = dotSpool.pendingCount
        if dotSpool.pendingCount > 0 {
            try? await Task.sleep(nanoseconds: 60_000_000_000)   // 60 s, report-queue cadence
            if dotsSyncTask == nil { dotsSyncTask = Task { await self.flushDots() } }
        }
    }

    /// Web parity addAckDot: an ack receipt is its OWN dot fact at the position
    /// where the ack was RECEIVED (cyan/acked), tagged with the request id so a
    /// later server_ack greens it. Same burst (< 2.5 s) MOVES the prior dot and
    /// bumps the stamp (web move-semantics; green survives the move). GPS
    /// floor: never seed from a coarse fix (web `_gpsLocked` gate).
    private var lastAckDotId: Int?
    private var lastAckDotAt: Int64 = 0
    private func addAckDot(at pos: CLLocationCoordinate2D?, requestId: Int? = nil) {
        guard gpsLocked, let pos else { return }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        if let id = lastAckDotId, now - lastAckDotAt < 2_500,
           sessionDots.move(id: id, lat: pos.latitude, lon: pos.longitude, nowMs: now,
                            rekindleIfNotConfirmed: .acked) != nil {
            if let rid = requestId { _ = sessionDots.stamp(id: id, pktId: rid) }
            lastAckDotAt = now
            appendRoutePoint(pos)
            return
        }
        let d = sessionDots.add(pos.latitude, pos.longitude, kind: .acked, pktId: requestId)
        lastAckDotId = d.id
        lastAckDotAt = now
        appendRoutePoint(pos)
    }

    /// Web parity addRxDot: one purple dot per local RX burst — inside a burst
    /// the dot MOVES with us (2.5 s coalesce), it does not stack. GPS-locked only.
    private var lastRxDotId: Int?
    private var lastRxDotAt: Int64 = 0
    private var lastRxDotQLat: Double = 0
    private var lastRxDotQLon: Double = 0
    private func addRxDot() {
        guard gpsLocked, let pos = lastPosition ?? position else { return }
        // Same new heard-here identity re-heard within 5 s stays ONE dot
        // regardless of packet spacing (diagnostic 2026-11-23 blink driver: a
        // busy channel re-heard every few seconds grew a dot per packet).
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let qLat = (pos.latitude * 10_000).rounded(), qLon = (pos.longitude * 10_000).rounded()
        let sameSpot = lastRxDotId != nil && now - lastRxDotAt < 5_000
            && lastRxDotQLat == qLat && lastRxDotQLon == qLon
        if sameSpot, let id = lastRxDotId,
           sessionDots.move(id: id, lat: pos.latitude, lon: pos.longitude, nowMs: now) != nil {
            lastRxDotAt = now
            appendRoutePoint(pos)
            return   // refreshed in place; syncDots sees identical painted content = no blink
        }
        if sameSpot {
            // Restored legacy dots (ids reset on restart) — claim one old
            // heard-rung dot in the SAME cell instead of growing a dot per
            // hear mid-burst (same >=90%-overlap rule as foreign hears).
            ensureLegacyHeardScan(nowMs: now)
            let myLatQ = (pos.latitude * 100_000).rounded(), myLonQ = (pos.longitude * 100_000).rounded()
            if let id = sameCellNearest(qlat: myLatQ, qlon: myLonQ, nowMs: now) {
                lastRxDotId = id
                appendRoutePoint(pos)
                return
            }
        }
        let d = sessionDots.add(pos.latitude, pos.longitude, kind: .heard)
        lastRxDotId = d.id
        lastRxDotAt = now
        lastRxDotQLat = qLat; lastRxDotQLon = qLon
        appendRoutePoint(pos)
        syncDots()   // publish on add — Android addRxDot parity; see addForeignHeardDot
    }

    // Web parity (app.js:1357-1377): a heard RADIO position packet is a FOREIGN
    // node's fix, never the client's own position: it does NOT arm or extend
    // the driven route (that rule killed the node-to-node "Iowa" lines web-side
    // 2026-09-30), and a stationary repeater re-broadcasting the same node
    // refreshes ONE dot (web coalesces per source+cell). Keyed per node, ~11 m.
    private var foreignDotIds: [UInt32: Int] = [:]
    // Session dots carry NO node attribution, so a re-heard foreign position
    // cannot always identify "its" dot: every unkeyed dot is consulted ONCE
    // per launch, FIFO. Cap the legacy scan so a huge restored list stays O(1)
    // in practice, and prefer purple-run .heard dots — never claim/recolor a
    // pink co-travel or other-tier dot from a radio hear.
    private var legacyHeardIds: [Int] = []
    // MAX age gate: claim only RESTORED-TIME dots (a restored session's ts
    // predate this launch). Fresh unkeyed .heard dots — co-travel evidence
    // mints — are NEVER claimable/relocatable; never demoted (move without
    // rekindle keeps their rung; co-travel rides on higher rungs, .heard rung
    // only refreshes its own purple in place).
    private var legacyScanAt: Int64 = 0
    private let legacyScanIntervalMs: Int64 = 15_000
    /// Launch wall-clock (ms): restored session dots carry save-time ts (< this)
    /// while fresh unkeyed dots carry launch ts (>= this) — MAX-age gate for
    /// legacy claims so co-travel evidence mints can never be claimed/relocated.
    private let launchTimeMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)

    private func ensureLegacyHeardScan(nowMs: Int64) {
        guard nowMs - legacyScanAt >= legacyScanIntervalMs else { return }
        legacyScanAt = nowMs
        let restoredCutoff = launchTimeMs - 1
        legacyHeardIds = sessionDots.all()
            .filter { $0.kind == .heard && $0.ts <= restoredCutoff }
            .suffix(200).map { $0.id }
    }

    /// Find + claim ONE candidate dot within ~350 m (cell rule: |dlat|<=1100 and
    /// |dlon|<=1500 at 1e-5 deg) from the FIFO list, move() it exactly onto my
    /// quantized pos, return its id; non-matching ids are dropped permanently.
    private func sameCellNearest(qlat myLatQ: Double, qlon myLonQ: Double, nowMs: Int64) -> Int? {
        while !legacyHeardIds.isEmpty {
            let id = legacyHeardIds.removeFirst()
            if let cand = sessionDots.all().first(where: { $0.id == id }),
               abs(cand.lat * 100_000 - myLatQ) <= 1100, abs(cand.lon * 100_000 - myLonQ) <= 1500,
               sessionDots.move(id: id, lat: myLatQ / 100_000, lon: myLonQ / 100_000, nowMs: nowMs) != nil {
                return id
            }
        }
        return nil
    }

    private func addForeignHeardDot(node: UInt32, at pos: CLLocationCoordinate2D) {
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let qLat = (pos.latitude * 10_000).rounded(), qLon = (pos.longitude * 10_000).rounded()
        let moved = foreignLastQLat[node] != qLat || foreignLastQLon[node] != qLon
        if !moved {
            if let id = foreignDotIds[node],
               sessionDots.move(id: id, lat: pos.latitude, lon: pos.longitude, nowMs: now) != nil {
                return   // refreshed in place — zero painted change, zero blink
            }
            ensureLegacyHeardScan(nowMs: now)
            let myLatQ = (pos.latitude * 100_000).rounded(), myLonQ = (pos.longitude * 100_000).rounded()
            if let id = sameCellNearest(qlat: myLatQ, qlon: myLonQ, nowMs: now) {
                foreignDotIds[node] = id
                return
            }
        }
        let d = sessionDots.add(pos.latitude, pos.longitude, kind: .heard)
        foreignDotIds[node] = d.id
        foreignLastQLat[node] = qLat
        foreignLastQLon[node] = qLon
        // Publish on add (Android addRxDot parity): paint + spool for the server
        // NOW. Passive mode has no other syncDots() trigger, so without this a
        // heard dot sits in the store invisible and unsynced until an unrelated
        // event (ping, ack, promotion) repaints the snapshot — field bug
        // 2026-12-30: purple heard dots only appeared after the first manual ping.
        syncDots()
    }
    private var foreignLastQLat: [UInt32: Double] = [:]
    private var foreignLastQLon: [UInt32: Double] = [:]

    /// P3 web-parity STRICT survey-text contract (WARD_POS_RE, app.js:2416):
    /// `^0\|-?\d+(\.\d+)?\|-?\d+(\.\d+)?$` — anchored, rejects 1e5 exponents
    /// and trailing junk the old loose "0|" prefix + parts>=3 check accepted.
    private static let wardPosRe = try! NSRegularExpression(
        pattern: "^0\\|-?\\d+(\\.\\d+)?\\|-?\\d+(\\.\\d+)?$")
    private func isWardPos(_ text: String) -> Bool {
        SurveyController.wardPosRe.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)) != nil
    }

    /// P34 web parity refreshSessionPath: the session route is the phone's OWN
    /// GPS-locked positions (poll/report/rx/skip dots arm + extend it; foreign
    /// "radio" positions never enter it). ~1 m coalescing keeps the polyline
    /// light; bounded so marathon drives cannot grow it without limit.
    private func appendRoutePoint(_ pos: CLLocationCoordinate2D?) {
        guard gpsLocked, let pos else { return }
        let qLat = (pos.latitude * 100000).rounded() / 100000
        let qLon = (pos.longitude * 100000).rounded() / 100000
        if let last = routePoints.last, last.latitude == qLat, last.longitude == qLon { return }
        routePoints.append(CLLocationCoordinate2D(latitude: qLat, longitude: qLon))
        if routePoints.count > 1000 { routePoints.removeFirst(routePoints.count - 1000) }
        schedulePersist()   // retention: route is session-owned overlay state
    }

    /// Web parity reapPendingDots: PENDING dots older than one poll cycle
    /// + 8 s grace go red (no relay); the poll-timeout report is filed at the
    /// DOT's position under the GPS floor (web postTimeoutReport), never the
    /// live position — the car may have moved cells since the ping.
    private func reapExpiredPendingDots() {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let expired = sessionDots.expirePending(nowMs: nowMs)
        let trimmed = sessionDots.trimOldFading(maxAgeMs: 45 * 60_000, nowMs: nowMs)
        guard !expired.isEmpty || trimmed > 0 else { return }
        if !expired.isEmpty, gpsLocked, settings.reportOverInternet {
            for d in expired { reportPollTimeout(d) }
        }
        if trimmed > 0 { pruneRouteToVisibleDots() }
        syncDots()
    }

    /// Show a TX-not-attempted error to the user (distinct from provisioning errors).
    /// Auto-clears after 10 seconds. This is visible UI, not just a log line.
    private func showTxError(_ message: String) {
        txError = message
        txErrorAt = Date()
        log("TX-ERROR: \(message)")
        // Auto-clear after 10s
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: 10_000_000_000)
            await MainActor.run {
                if let errAt = self?.txErrorAt, Date().timeIntervalSince(errAt) >= 9.5 {
                    self?.txError = nil
                    self?.txErrorAt = nil
                }
            }
        }
    }

    /// Check if the failure reason indicates TX was never attempted (vs sent but failed).
    /// If so, show an on-screen error. This prevents phantom red Drop dots.
    private func showTxErrorIfNeeded(desc: String) {
        // RadioBridge.sendRaw bails with these before attempting TX:
        // - "not connected"
        // - "no verified Wardriving channel"
        if desc.contains("not connected") || desc.contains("no verified Wardriving channel") {
            let msg = desc.contains("not connected") 
                ? "Radio not connected — cannot transmit"
                : "No verified Wardriving channel — cannot transmit"
            showTxError(msg)
        }
        // "pending?" means the ack didn't resolve yet — NOT an error, just wait for reaper
        // Other failures (e.g. send failed) are real TX attempts that failed, not "never attempted"
    }

    /// Route prune after a trim: keep only points within ~350 m of SOME visible
    /// dot (same 1e-5-deg cell rule as legacy claims). The dashed path never
    /// strands at purged dots — old purged evidence already lives on the server.
    private func pruneRouteToVisibleDots() {
        guard !routePoints.isEmpty else { return }
        let dotsNow = sessionDots.all()
        let keep = routePoints.filter { p in
            let qLat = (p.latitude * 100_000).rounded(), qLon = (p.longitude * 100_000).rounded()
            return dotsNow.contains { abs($0.lat * 100_000 - qLat) <= 1100 && abs($0.lon * 100_000 - qLon) <= 1500 }
        }
        if keep.count != routePoints.count {
            print("[map] route pruned \(routePoints.count)->\(keep.count) (dots aged out)")
            routePoints = keep
        }
    }

    /// Web postTimeoutReport parity: the timeout FACT — src app, our node,
    /// `note:"poll-timeout"`, rssi null — filed at the DOT's position (never
    /// the live one; the car may have moved cells since the ping).
    private func reportPollTimeout(_ d: SessionDot) {
        var body: [String: Any] = [
            "lat": d.lat, "lon": d.lon,
            "src": "app", "app_id": AppSettings.appId,
            "actor_node": NSNumber(value: UInt32(bitPattern: bridge.myNodeNum())),
            "rssi": NSNull(),
            "note": "poll-timeout",
        ]
        if !settings.activeClientId.isEmpty { body["client_id"] = settings.activeClientId }
        reports.enqueue(body)
    }

    /// Web parity: fold this grid refresh's promotion evidence into the dots —
    /// co-travel pink (pkt ids + flagged cells) and observer teal/yellow
    /// (+ popup detail). Runs on EVERY successful grid apply, so late server
    /// discovery still recolors the right dots.
    private func promoteFromGrid(_ rows: [ServerClient.GridRow]) {
        guard !rows.isEmpty else { return }
        var coPkts = Set<UInt32>(), teal = Set<UInt32>(), yellow = Set<UInt32>()
        var promos: [UInt32: ObsPromotion] = [:]
        var coCells: [(swLat: Double, swLon: Double, size: Double)] = []
        for r in rows {
            r.co_travel_pkts?.forEach { coPkts.insert(UInt32(truncatingIfNeeded: $0)) }
            r.obs_teal_pkts?.forEach { teal.insert(UInt32(truncatingIfNeeded: $0)) }
            r.obs_yellow_pkts?.forEach { yellow.insert(UInt32(truncatingIfNeeded: $0)) }
            for p in r.obs_promotions ?? [] {
                if let pid = p.pkt_id {
                    promos[UInt32(truncatingIfNeeded: pid)] = ObsPromotion(
                        actor: p.actor_node.map { UInt32(truncatingIfNeeded: $0) },
                        relay: p.relay_node.map { UInt32(truncatingIfNeeded: $0) },
                        hops: p.hops)
                }
            }
            if (r.co_travel_dots ?? 0) > 0, let sla = r.sw_lat, let slo = r.sw_lon {
                coCells.append((sla, slo, r.cell_size ?? 300))
            }
        }
        var n = sessionDots.promoteToCoTravel(pkts: coPkts)
        n += sessionDots.promoteToCoTravelInCells(coTravelCells: coCells)
        n += sessionDots.promoteToObserved(teal: teal, yellow: yellow, promotions: promos)
        if n > 0 { syncDots() }
    }

    // MARK: - location

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.last, loc.horizontalAccuracy >= 0 else { return }
        Task { @MainActor in
            self.lastPosition = loc.coordinate
            let wasLocked = self.gpsLocked
            self.gpsAccuracyM = loc.horizontalAccuracy   // plain var — no publish (drawer-perf)
            // Publish on ~1 m movement only: a still phone produces an equal
            // quantized coordinate → no @Published churn → map never repaints.
            let qLat = (loc.coordinate.latitude * 100000).rounded() / 100000
            let qLon = (loc.coordinate.longitude * 100000).rounded() / 100000
            let moved = self.position == nil || self.position!.latitude != qLat || self.position!.longitude != qLon
            if moved {
                self.position = CLLocationCoordinate2D(latitude: qLat, longitude: qLon)
                // Persist every published move (cheap 2-double UserDefaults
                // write): a kill mid-drive still relaunches centered on the
                // last known position instead of the default region.
                self.settings.lastFix = (qLat, qLon)
            }
            // drawer-perf 2026-12-23: lastFix is @Published and read by the
            // drawer — updating it on EVERY fix re-evaluated the drawer ~1 Hz
            // while accuracy jittered. Update only when the quantized position
            // moved or the lock state flipped, and never publish an identical
            // string. Stationary phone: zero churn; driving: updates per move.
            if moved || wasLocked != self.gpsLocked {
                // US units: show accuracy in FEET (metres × 3.281).
                let ft = loc.horizontalAccuracy * 3.28084
                let s = String(format: "%.5f, %.5f ±%.0f ft%@",
                               loc.coordinate.latitude, loc.coordinate.longitude, ft,
                               self.gpsLocked ? "" : "  (coarse — held)")
                if self.lastFix != s { self.lastFix = s }
                if wasLocked != self.gpsLocked { self.publishWidgetSnapshot() }
            }
        }
    }

    // MARK: - server polling

    private var gridMap: [String: (green: Bool, rank: Int32, lastTsMs: Int64)] = [:]

    /// Paint server rows — the SINGLE builder used by both the live poll and
    /// the disk-cache replay (t_1befd442), keeping gridRows, the lookup map
    /// and the bridge's native layer in sync. rank/green derive from the
    /// current ladder view; on a cold disk-start the ladder may not have
    /// resolved yet (rank 0) — the first successful poll repaints exact colors.
    private func applyGridRows(_ rows: [ServerClient.GridRow]) {
        promoteFromGrid(rows)   // web parity: every grid refresh re-runs the
                                // dot promotions (late co-travel/obs discovery)
        print("[map] GRID-RELOAD rows=\(rows.count)")
        gridRows = rows
        var map: [String: (green: Bool, rank: Int32, lastTsMs: Int64)] = [:]
        var inputs: [GridRowInput] = []
        for r in rows {
            // P9 web parity (app.js refreshGrid `fillCells` filter): a
            // co-travel-only row is DOT evidence, not coverage — it must not
            // enter the paint/smart-ping index (no pink fill, no "covered"
            // ping suppression off a phantom cell).
            if r.coTravelOnly { continue }
            let rank = ladderState.rank(of: r.status)
            let green = ladderState.isGreen(r.status)
            let tsMs = Int64(r.last_ts)  // server sends epoch-ms already
            map["\(r.cell_x),\(r.cell_y)"] = (green, rank, tsMs)
            inputs.append(GridRowInput(cellX: Int32(r.cell_x), cellY: Int32(r.cell_y),
                                       green: green, rank: rank, lastTsMs: tsMs))
        }
        gridMap = map
        bridge.updateGrid(rows: inputs)   // incremental: no-op when unchanged (F2)
        publishWidgetSnapshot()
    }

    /// Incremental delta apply (drawer-perf 2026-12-23): promotion + the SwiftUI
    /// publish ride ONLY the narrowed-== `changed` set (O(delta) instead of the
    /// full O(rows) pass per poll that blocked the main thread up to 2.3 s ahead
    /// of drawer opens, sample #17). The FRESHNESS feed — gridMap + the bridge
    /// (GridIndex.upsert) — rides ALL server delta rows (`serverRows`): see the
    /// smart-ping regression note inside. The full rebuild (applyGridRows) stays
    /// for disk replay, the full-resync backstop and server switches.
    /// Semantics match applyGridRows for the fed subset: promotion evidence is
    /// an idempotent set-fold (unchanged rows were folded when they last
    /// applied), rank/green derive from the CURRENT ladder, and a row that
    /// turned co-travel-only leaves the paint map (P9 web parity).
    private func applyGridDelta(merged: [ServerClient.GridRow],
                                changed: [ServerClient.GridRow],
                                serverRows: [ServerClient.GridRow]) {
        print("[map] GRID-DELTA cells=\(changed.count)/\(merged.count) fresh=\(serverRows.count)")
        promoteFromGrid(changed)
        // SMART-PING REGRESSION FIX (2026-12-23, d63a field report): the
        // freshness feed must cover EVERY server delta row, not just the
        // narrowed-== `changed` set. A last_ts-only re-prove of a locked-green
        // cell (status/opacity frozen) fails the render identity — last_ts is
        // deliberately excluded from GridRow.== to stop map blink — so it never
        // lands in `changed`. The old code then starved gridMap[cellKey].lastTsMs,
        // and tickOnce feeds THAT to bridge.tick as cellGreenTs -> the decision
        // CellView.greenTs ages past agingWindowMs -> REASON_REFRESH spam every
        // backoff interval instead of REASON_COVERED silence. (The bridge's
        // GridIndex starved the same way — both feeds were `changed`-only.)
        // gridMap is a plain dict (no @Published): refreshing it is invisible to
        // SwiftUI, and upsertGrid is O(delta)+idempotent — feeding it the delta
        // rows adds no render churn. Promotion + publish stay on `changed`, so
        // last_ts-only churn never re-renders (the build-46/47 drawer stalls).
        var inputs: [GridRowInput] = []
        inputs.reserveCapacity(serverRows.count)
        for r in serverRows {
            if r.coTravelOnly {
                // P9 web parity (applyGridRows rule): co-travel-only is DOT
                // evidence, not coverage — it must not enter the paint/smart-ping
                // index (no "covered" ping suppression off a phantom cell).
                gridMap.removeValue(forKey: r.cellKey)
                continue
            }
            let rank = ladderState.rank(of: r.status)
            let green = ladderState.isGreen(r.status)
            let tsMs = Int64(r.last_ts)  // server sends epoch-ms already
            gridMap[r.cellKey] = (green, rank, tsMs)
            inputs.append(GridRowInput(cellX: Int32(r.cell_x), cellY: Int32(r.cell_y),
                                       green: green, rank: rank, lastTsMs: tsMs))
        }
        _ = bridge.upsertGrid(rows: inputs)   // O(delta); untouched cells survive
        if !changed.isEmpty {
            gridRows = merged                  // publish for SwiftUI (via mapFeed)
            publishWidgetSnapshot()
        }                                      // — render-identity changes ONLY
    }

    /// Cold-start / server-switch paint (t_1befd442): replay the ACTIVE
    /// server's verbatim disk cache through the same builder before any fetch
    /// resolves. Missing/corrupt/foreign-server ⇒ silently absent (GridDiskStore
    /// verifies the serverUrl binding) — the poll loop supplies truth once the
    /// network does.
    private func loadCachedGridFromDisk() {
        let base = settings.serverBase
        guard !base.isEmpty else { return }
        // drawer-perf 2026-12-23: file read + ~1,756-row JSON decode ran on
        // the main actor at launch (and on every server switch) — part of the
        // multi-second main-thread block ahead of the first drawer open
        // (sample #17: preExpandedMs=2287). Decode off-main; the paint hops
        // back. Race-safe: a live poll that lands first wins (gridRows non-
        // empty ⇒ skip the stale paint), and a server switch mid-decode
        // invalidates it (captured base no longer current ⇒ skip).
        Task.detached(priority: .utility) { [weak self] in
            guard let self,
                  let cached = GridDiskStore.load(serverBase: base),
                  let rows = try? JSONDecoder().decode([ServerClient.GridRow].self, from: cached.raw),
                  !rows.isEmpty
            else { return }
            await MainActor.run {
                guard self.settings.serverBase == base, self.gridRows.isEmpty else { return }
                self.applyGridRows(rows)
                self.gridRetainedAt = cached.savedAt
                print("[map] disk cache painted \(rows.count) cells (t_1befd442)")
            }
        }
    }

    /// "HH:mm" (local tz) while the painted grid is disk-retained, empty
    /// once live truth has painted — the chip renders "· saved \(this)" (I3).
    /// Computed lives on mapFeed now (drawer-perf 2026-12-23); proxy for
    /// any internal reader.
    var gridRetainedTime: String { mapFeed.gridRetainedTime }

    /// t_6cc3ae1c (b): drawer expanded state (ContentView @State via
    /// setDrawerExpanded). Plain var, NOT @Published — the poll loops only
    /// read it; publishing it would itself re-evaluate ContentView.body.
    /// Grid + node polls defer while true (a poll mutating @Published state
    /// mid-open drove the 3-eval 421 ms sample); they flush once on close.
    var drawerExpanded = false
    func setDrawerExpanded(_ open: Bool) { drawerExpanded = open }

    /// Wait out an open drawer (1 s checks) so a due grid/node poll is
    /// deferred, not dropped: the loop polls immediately when the drawer
    /// closes, then resumes its cadence.
    private func waitWhileDrawerOpen() async {
        var deferredLogged = false
        while drawerExpanded {
            if !deferredLogged {
                deferredLogged = true
                #if DEBUG
                DrawerPerfProbe.notePollDeferred()
                #endif
            }
            try? await Task.sleep(nanoseconds: 1_000_000_000)
        }
    }

    private func startPolling() {
        // P4 web adaptive cadence (app.js:2959-2961 + 3570): grid 10 s, nodes
        // 30 s, noise 60 s — differentiated timers per feed, WS pushes drive
        // instant refreshes (refreshLiveThrottled). The old fixed 5 s loop
        // hammered EVERY endpoint; that storm is gone.
        gridTask?.cancel()
        gridTask = Task { [weak self] in
            while !Task.isCancelled {
                await self?.waitWhileDrawerOpen()
                await self?.waitWhileRecentlyResumed()   // drawer-perf 2026-12-23
                await self?.pollGridOnce()
                try? await Task.sleep(nanoseconds: 10_000_000_000)
            }
        }
        nodesTask?.cancel()
        nodesTask = Task { [weak self] in
            while !Task.isCancelled {
                await self?.waitWhileDrawerOpen()
                await self?.waitWhileRecentlyResumed()   // drawer-perf 2026-12-23
                await self?.pollNodesOnce()
                try? await Task.sleep(nanoseconds: 30_000_000_000)
            }
        }
        noiseTask?.cancel()
        noiseTask = Task { [weak self] in
            while !Task.isCancelled {
                await self?.pollNoiseOnce()
                try? await Task.sleep(nanoseconds: 60_000_000_000)
            }
        }
    }

    /// P35: poll {serverBase}/api/health every 15 s (web parity, app.js:2961
    /// setInterval(checkHealth, 15000)). Drives the tiny top-bar chip: server
    /// version + green/red reachable dot.
    private func startHealthPoll() {
        healthTask?.cancel()
        // NB: the sleep below is spelled as a product — a single 15-second
        // numeric literal would embed the retired 5-second constant as a
        // substring and trip the P4 gate grep.
        healthTask = Task { [weak self] in
            while !Task.isCancelled {
                await self?.checkServerHealth()
                try? await Task.sleep(nanoseconds: UInt64(15 * 1_000_000_000))
            }
        }
    }

    func checkServerHealth() async {
        guard !settings.serverBase.isEmpty else { if serverReachable { serverReachable = false }; return }
        // drawer-perf 2026-12-23: gate both — the 15 s health poll re-assigned
        // identical values every cycle, and @Published fires on equal assigns
        // (a free full-tree re-eval every 15 s).
        if let h = await server.fetchHealth() {
            if serverReachable != h.ok { serverReachable = h.ok }
            let v = h.version ?? ""
            if serverVersion != v { serverVersion = v }
        } else if serverReachable {
            serverReachable = false
        }
    }

    // ── LIVE feed (web `handleLiveEvent` parity over /ws) ──────────────────
    // The server pushes EVERY stored observation: {"type":"heard","obs":{…}}
    // (also batched as {"type":"batch","events":[…]}), plus
    // {"type":"server_ack","obs":{…}}. Web uses these to refresh the grid and
    // to green THE EXACT session dot whose pkt_id the server confirmed. iOS
    // had no WS at all before this — dots were stuck at cyan (.acked) while
    // web's climbed to green, the "why only cyan on iOS?" report.
    private var live: LiveFeed?
    private var liveRefreshAt: Int64 = 0

    func startLive() {
        guard settings.reportOverInternet, !settings.serverBase.isEmpty else { return }
        if live == nil {
            live = LiveFeed(
                baseProvider: { [weak self] in self?.settings.serverBase ?? "" },
                onEvent:   { [weak self] ev in self?.handleLive(ev) },
                onLog:     { [weak self] m in self?.log(m) }
            )
        }
        live?.start()
    }

    deinit { live?.stop() }

    /// Web parity handleLiveEvent. Gate mirrors web's isServerRfConfirm: the
    /// server echoes the client's OWN /api/report over WS too, and that self
    /// echo must NEVER green a dot — only RF truth counts. Three triggers,
    /// same order and conditions as web:
    ///   1. heard + src=="rf" + actor==me      (server ear heard us by RF)
    ///   2. heard + recon/observer relay        (another node relayed our ping)
    ///   3. server_ack + actor==me + listener   (ear affirmed one of our reports)
    func handleLive(_ ev: [String: Any]) {
        let type = ev["type"] as? String ?? ""
        if type == "batch" {
            for e in (ev["events"] as? [[String: Any]]) ?? [] { handleLive(e) }
            return
        }
        // P1 tapback_direction (web app.js:2007-2016): the SERVER chose the
        // glyph (✅/👍) — we are only the TRANSMITTER. Relay it as a reaction
        // to reply_id on the verified Wardriving channel; radio-connected only.
        if type == "tapback_direction" {
            let glyph = ev["glyph"] as? String ?? ""
            let replyId = (ev["reply_id"] as? NSNumber)?.uint32Value
            guard connState == "connected", channelIdx >= 0,
                  !glyph.isEmpty, let rid = replyId else { return }
            bridge.sendReaction(glyph: glyph, replyId: Int32(bitPattern: rid),
                                channelIndex: Int32(channelIdx))
            return
        }
        guard type == "heard" || type == "server_ack" else { return }
        refreshLiveThrottled()
        guard let obs = ev["obs"] as? [String: Any] else { return }
        // nodeNumOverride is the -wvNodeNum simulator hook; production leaves it nil.
        let me = nodeNumOverride ?? UInt32(truncatingIfNeeded: bridge.myNodeNum())
        guard me != 0,
              let an = obs["actor_node"] as? NSNumber,
              UInt32(truncatingIfNeeded: an.int64Value) == me else { return }
        let src = obs["src"] as? String ?? ""
        let listener = (obs["listener_node"] as? NSNumber).map { UInt32(truncatingIfNeeded: $0.int64Value) }
        let role = obs["observer_role"] as? String
        let pkt = (obs["pkt_id"] as? NSNumber).map { UInt32(truncatingIfNeeded: $0.int64Value) }
        let la = (obs["lat"] as? NSNumber)?.doubleValue
        let lo = (obs["lon"] as? NSNumber)?.doubleValue
        guard LiveGates.shouldConfirm(type: type, src: src, role: role,
                                      actorIsMe: true, listener: listener, me: me) else { return }
        if sessionDots.markServerConfirmed(pktId: pkt, lat: la, lon: lo) > 0 {
            syncDots()
            NSLog("wardriving live: server-confirmed dot(s) green")   // field-debug
            log("server-confirmed → dot(s) green")
        }
    }

    /// Web refreshes the grid on every heard event; we piggyback pollOnce with
    /// a 2 s floor so a burst of events (or one big batch frame) can't storm
    /// the server.
    private func refreshLiveThrottled() {
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        guard now - liveRefreshAt > 2000 else { return }
        liveRefreshAt = now
        Task { await self.pollOnce() }
    }

    /// On-demand full sweep (server switch, explicit refresh paths). The
    /// periodic loop does NOT call this — each feed runs its own web-cadence
    /// timer (see startPolling).
    private func pollOnce() async {
        // t_6cc3ae1c (b): on-demand sweep also defers while the drawer is
        // expanded (same rule as the periodic grid/node loops).
        guard !drawerExpanded else { return }
        await pollGridOnce()
        await pollNodesOnce()
        await pollNoiseOnce()
    }

    /// Delta-sync cursor state (t_4665d77a) — Swift mirror of the shared
    /// GridSyncState (ios/shared GridSync.kt, core GridSync.kt). Persisted
    /// per server in UserDefaults; missing/corrupt → full fetch.
    struct GridSyncState {
        enum Mode { case full, delta }
        struct Plan { let mode: Mode; let sinceMs: Int64; let ifNoneMatch: String? }
        static let backstopMs: Int64 = 180_000
        static let staleMs: Int64 = 30 * 60_000
        var cursorMs: Int64 = 0
        var lastFullMs: Int64 = 0
        var etag: String? = nil
        func plan(nowMs: Int64) -> Plan {
            if cursorMs <= 0 || nowMs - cursorMs > Self.staleMs || lastFullMs <= 0
                || nowMs - lastFullMs >= Self.backstopMs {
                return Plan(mode: .full, sinceMs: 0, ifNoneMatch: nil)
            }
            return Plan(mode: .delta, sinceMs: cursorMs, ifNoneMatch: etag)
        }
        mutating func onFullSuccess(pollStartedMs: Int64) {
            cursorMs = pollStartedMs; lastFullMs = pollStartedMs; etag = nil
        }
        mutating func onDeltaSuccess(pollStartedMs: Int64, newEtag: String?) {
            cursorMs = pollStartedMs; etag = newEtag
        }
        mutating func onNotModified() {}
        func serialize() -> String { "\(cursorMs)|\(lastFullMs)|\(etag ?? "")" }
        static func restore(_ s: String?) -> GridSyncState {
            guard let s, !s.isEmpty else { return GridSyncState() }
            let p = s.split(separator: "|", omittingEmptySubsequences: false)
            guard p.count == 3, let c = Int64(p[0]), let l = Int64(p[1]) else { return GridSyncState() }
            return GridSyncState(cursorMs: c, lastFullMs: l, etag: p[2].isEmpty ? nil : String(p[2]))
        }
    }
    private func gridSyncState(for base: String) -> GridSyncState {
        GridSyncState.restore(UserDefaults.standard.string(forKey: "gridSync_\(base)"))
    }
    private func saveGridSync(_ s: GridSyncState, for base: String) {
        UserDefaults.standard.set(s.serialize(), forKey: "gridSync_\(base)")
    }

    /// Web cadence: grid 10 s (setInterval(refreshGrid, 10000)). Ladder rides
    /// here because rank/green derivation must exist before rows paint.
    /// Render-stability gate: change detection is GridRow's narrowed ==
    /// (render-visible fields only — last_ts and raw decayed opacity are
    /// excluded there with the reason). The old gridFingerprint() helper is
    /// gone (2026-11-23 blink fix); == is the single source of truth.

    /// Fetch /api/ladder under the t_34d4d99a policy: refetch when forced
    /// (radio (re)connect), before any success has landed, or when the
    /// last SUCCESSFUL fetch is Ladder.REFRESH_TTL (≤5 min) old. Concurrent
    /// callers coalesce on ladderState.fetchInFlight; a nil/failed/unusable
    /// response leaves ladderState (order/greenSet AND its success
    /// timestamp) untouched — the current (default or last-good) ladder
    /// stays live and the next poll retries instead of being starved by a
    /// reset TTL. A successful fetch replaces BOTH fields in one synchronous
    /// block (no suspension between the assignments), so @MainActor readers
    /// only ever see the whole default pair or the whole server pair.
    private func refreshLadder(force: Bool) async {
        guard ladderState.beginFetch(now: Date(), force: force) else { return }
        let fetched = await server.fetchLadder()
        let applied = ladderState.completeFetch(name: fetched?.name, order: fetched?.order,
                                                greenSet: fetched?.green_set)
        if applied {
            ladderFailLogged = false
            log("ladder <- server \(fetched?.name ?? Ladder.DEFAULT_NAME): order=\(ladderState.order) green=\(ladderState.greenSet.sorted())")
        } else if !ladderFailLogged {
            ladderFailLogged = true
            log(fetched == nil
                ? "ladder fetch FAILED — keeping current ladder (defaults until server truth); smart-skip/skip-dots stay live"
                : "ladder payload unusable (order missing/empty or green_set missing) — keeping current ladder")
        }
    }

    private func pollGridOnce() async {
#if DEBUG
        DrawerPerfProbe.notePollEvent()
#endif
        await refreshLadder(force: false)
        // A failed fetch must NEVER blank the map (Gregory 2026-11-09: the
        // cell layer dropped every /api/grid rebuild — 10–17 s cache-miss
        // rebuilds blow the 15 s URLSession timeout, and the failure's empty
        // array used to overwrite the layer). Paint ONLY a successful
        // NON-EMPTY fetch — exact Android MainActivity parity
        // (`res.error == null && res.cells.isNotEmpty()`): the last-known
        // grid stays on screen until fresh server truth arrives. The server
        // remains the ONLY source of grid updates — this is retention of the
        // last server truth, never local invention.
        // Delta sync (t_4665d77a): most polls are `?since=<cursor>` upserts;
        // the periodic FULL backstop (GridSyncState) re-bases decay and
        // drops aged-out cells — a delta can never see either. The cursor
        // persists per server in UserDefaults, like DotSyncSpool's frontier.
        let pollStarted = Int64(Date().timeIntervalSince1970 * 1000)
        var sync = gridSyncState(for: settings.serverBase)
        let plan = sync.plan(nowMs: pollStarted)
        let fetch = await server.fetchGrid(consumedHops: settings.consumedHops,
                                           sinceMs: plan.mode == .delta ? plan.sinceMs : 0,
                                           ifNoneMatch: plan.ifNoneMatch)
        switch fetch {
        case .notModified:
            sync.onNotModified() // 304: keep last-known grid, no rebuild
        case .rows(let rows, let raw, let etag):
            // drawer-perf 2026-12-23: gated — this fired on EVERY successful
            // poll (10 s) even when already nil, re-evaluating the tree for
            // nothing (@Published fires on equal assigns).
            if gridRetainedAt != nil { gridRetainedAt = nil }
            if plan.mode == .delta {
                sync.onDeltaSuccess(pollStartedMs: pollStarted, newEtag: etag)
                // Upsert into the existing rows by cell key; untouched cells
                // survive. Disk cache stores FULL payloads only — a delta
                // never overwrites it.
                // Order-stable upsert (hotfix 2026-12-23, build 46 regression):
                // preserve gridRows order — replace in place, append new cells
                // at the end. The previous Array(byKey.values) merge re-ordered
                // rows every delta (Dictionary iteration order != server order),
                // so `merged != gridRows` fired on ORDER SHUFFLE alone -> full
                // GRID-RELOAD + overlay re-host on the main actor (drawer stalls
                // up to 5.7 s, samples 5-9). Also removes the
                // Dictionary(uniqueKeysWithValues:) trap on duplicate cellKeys.
                // drawer-perf 2026-12-23: track WHICH cells changed so the
                // apply is incremental (applyGridDelta) instead of a full
                // O(rows) main-thread rebuild per poll.
                var position: [String: Int] = [:]
                position.reserveCapacity(gridRows.count)
                var merged = gridRows
                var changed: [ServerClient.GridRow] = []
                for (i, r) in gridRows.enumerated() { position[r.cellKey] = i }
                for r in rows {
                    if let i = position[r.cellKey] {
                        // SMART-PING REGRESSION FIX (2026-12-23): `changed` stays
                        // on the narrowed == (render identity — no map churn), but
                        // merged ALWAYS takes the server row, so a last_ts-only
                        // re-prove is not dropped from the published data (popups
                        // read last_ts off the struct; the freshness feed rides
                        // serverRows inside applyGridDelta).
                        if merged[i] != r { changed.append(r) }
                        merged[i] = r
                    } else {
                        position[r.cellKey] = merged.count
                        merged.append(r)
                        changed.append(r)
                    }
                }
                // Apply whenever the server sent delta rows — NOT only when a
                // render-identity change landed: a last_ts-only re-prove must
                // still refresh the gridMap/bridge freshness feed, or the cell
                // ages past agingWindowMs -> REASON_REFRESH spam (d63a field
                // report; see applyGridDelta). The publish inside stays gated on
                // `changed`, so last_ts-only churn never re-renders the map.
                if !rows.isEmpty { applyGridDelta(merged: merged, changed: changed, serverRows: rows) }
            } else {
                sync.onFullSuccess(pollStartedMs: pollStarted)
                let base = settings.serverBase
                Task.detached(priority: .utility) { GridDiskStore.save(raw: raw, serverBase: base) }
                if rows != gridRows {
                    applyGridRows(rows)
                } else {
                    print("[map] tick: grid unchanged — zero overlay churn")
                }
            }
            saveGridSync(sync, for: settings.serverBase)
        case nil:
            print("[map] grid fetch FAILED — holding last-known grid (\(gridRows.count) cells)")
        }
    }

    /// Web cadence: nodes 30 s (setInterval(refreshNodes, 30000)).
    private func pollNodesOnce() async {
        if let fetchedNodes = await server.fetchNodes() {
            if !fetchedNodes.isEmpty {
                if nodes.isEmpty {
                    print("[map] NODES-RELOAD n=\(fetchedNodes.count)")
                    nodes = fetchedNodes
                } else {
                    // Blink fix (diagnostic-proven 2026-11-23): the 30 s nodes
                    // poll made nodes != every single cycle (mesh freshness —
                    // online flips, tiny GPS jumps), and the WHOLE array
                    // assignment flipped CoverageMapView identity → annotations
                    // re-hosted → blink. Mutate in place instead: only moved/
                    // flipped nodes produce different ForEach content, so
                    // MapKit diffs just those. Reordered payload uses the
                    // count+inserting rule below (safe superset of the old
                    // "rotated" branch).
                    var changed = 0
                    var byId = Dictionary(uniqueKeysWithValues: nodes.map { ($0.id, $0) })
                    var next: [ServerClient.NodeInfo] = []
                    next.reserveCapacity(fetchedNodes.count)
                    for f in fetchedNodes {
                        if let old = byId.removeValue(forKey: f.id) {
                            next.append(old == f ? old : { changed += 1; return f }())
                        } else {
                            changed += 1; next.append(f)
                        }
                    }
                    // same set, server re-sorted it? keep old order — re-sorting
                    // annotations is pure churn for the overlay engine.
                    if changed == 0 && byId.isEmpty { next = nodes }
                    // dropped nodes (rolled off the positioned set) are simply
                    // absent from `next`; brand-new ones append at the end.
                    if changed > 0 || byId.isEmpty == false || next.count != nodes.count {
                        print("[map] nodes diff: \(changed) changed, \(byId.count) dropped (\(next.count) total)")
                        nodes = next
                    }
                }
            }
        } else {
            print("[map] nodes fetch FAILED — holding last-known (\(nodes.count) nodes)")
        }
    }

    /// Web cadence: noise 60 s (setInterval(refreshNoise, 60000)).
    private func pollNoiseOnce() async {
        if let n = await server.fetchNoise() {
            let b = n.baseline.map { String(format: "%.0f", $0) } ?? "—"
            let l = n.latest.map { String(format: "%.0f", $0) } ?? "—"
            noiseText = "base \(b) / latest \(l) dBm · \(n.count)"
        }
    }

    // MARK: - journal (bounded, mirrors Android Journal cap 300)

    private func log(_ msg: String) {
        let f = DateFormatter(); f.dateFormat = "HH:mm:ss"
        NSLog("[survey] %@", msg)   // console mirror: session lifecycle must be
        logBuf.append("\(f.string(from: Date()))  \(msg)")  // observable over devicectl
        while logBuf.count > 300 { logBuf.removeFirst() }
        journal = logBuf
    }

    // MARK: - session retention (survive iOS's background kill)

    /// Debounced disk write for the session's own overlays (dots + route).
    /// Bursts of dot changes collapse into one write ~2 s after the last one;
    /// `persistSessionNow()` is also called on background and every flush-tick,
    /// so a kill after suspension never loses more than the debounce window.
    private var persistTask: Task<Void, Never>?

    /// Ends the server-side session record (POST /api/sessions/end — the
    /// endpoint exists; iOS never called it, so "iOS never closes its session"
    /// was literally true client-side). Fire-and-forget; the server-side
    /// 30-min TTL is the backstop when offline.
    /// Marks the session open server-side (POST /api/sessions/start — resumes
    /// if one is still open < 30 min: server-side continuity for a pause,
    /// a fresh row after TTL). 60-s cooldown so OFF/ON toggles can't spam it.
    private var lastSessionStartAt = 0.0
    private func startSessionIfNeeded() {
        let now = Date().timeIntervalSince1970
        guard now - lastSessionStartAt > 60 else { return }
        lastSessionStartAt = now
        let base = settings.serverBase
        let cred = settings.serverCredential(for: base)
        guard !base.isEmpty, let cred, !cred.clientId.isEmpty,
              let url = URL(string: "\(base)/api/sessions/start") else { return }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue(cred.clientId, forHTTPHeaderField: "X-Client-Id")
        if !cred.secret.isEmpty { req.setValue(cred.secret, forHTTPHeaderField: "X-API-Key") }
        req.httpBody = try? JSONSerialization.data(withJSONObject: ["name": "ios \(appVersionString)"])
        dotsSessionId = "ios-\(Int(now * 1000))"   // stamped onto dot rows (D1)
        Task { _ = try? await URLSession.shared.data(for: req) }
    }

    /// Session end is fire-and-forget on a detached Task (t_3c487de4 F1):
    /// the old raw-thread + semaphore wait froze the main actor up to 700 ms
    /// per call. A swipe-away SIGKILL may still beat the POST; the dot spool
    /// retains un-acked dots and the server TTL closes the session, so the
    /// cost is a delayed close, never lost history or a frozen UI.
    /// True when the local dot store holds only content the server already
    /// has (report queue empty AND every dot synced-or-restored-clean), so a
    /// lifecycle clear cannot destroy un-spool'd wardriving history.
    /// Retention is the OFFLINE spool (Gregory 2026-11-25): offline drives
    /// must not be lost just because the app quit while disconnected.
    private var localDotsSynced: Bool {
        reports.size == 0 && dotSpool.pendingCount == 0
    }

    /// Clear the local store only when it is safe; otherwise keep it (and
    /// its 30-min restore window) so connectivity returns -> flush drains it.
    private func clearStoreIfSynced(reason: String) {
        if localDotsSynced {
            SessionDiskStore.clear(serverBase: settings.serverBase)
        } else {
            log("store kept: \(reports.size) unsent reports, \(dotSpool.pendingCount) un-acked dots (\(reason))")
        }
    }

    /// Fire-and-forget dot flush for lifecycle moments (background/terminate):
    /// one batch attempt on a detached Task with a short timeout. The spool
    /// keeps everything that isn't acked anyway — this only shaves a 60 s
    /// timer when iOS is about to freeze us. Deliberately NEVER blocks the
    /// main actor: the old DispatchSemaphore wait froze the UI up to 700 ms
    /// (t_3c487de4 F1). Un-acked rows stay spooled for the next flush.
    private func flushDotsSyncQuickly() {
        let (session, rows) = dotSpool.batch(limit: 400)
        guard !rows.isEmpty else { return }
        let base = settings.serverBase
        let cred = settings.serverCredential(for: base)
        guard !base.isEmpty, let cred, !cred.secret.isEmpty,
              let url = URL(string: base + "/api/dots") else { return }
        var body: [String: Any] = ["dots": rows]
        if let session, !session.isEmpty { body["session"] = session }
        let spool = dotSpool
        Task.detached {
            var req = URLRequest(url: url)
            req.httpMethod = "POST"
            req.timeoutInterval = 2
            req.setValue(cred.clientId, forHTTPHeaderField: "X-Client-Id")
            req.setValue(cred.secret, forHTTPHeaderField: "X-API-Key")
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = try? JSONSerialization.data(withJSONObject: body)
            guard let (data, resp) = try? await URLSession.shared.data(for: req),
                  let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode),
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let acked = obj["acked"] as? [String] else { return }
            spool.markAcked(ids: acked)
            NSLog("[survey] dots sync-quick acked %d", acked.count)
        }
    }

    /// Fire-and-forget session close. Async URLSession on a detached Task —
    /// never blocks the main actor (old semaphore wait: up to 700 ms ×2 per
    /// session end, t_3c487de4 F1) and never force-unwraps the URL.
    private func closeSessionNow(reason: String) {
        let base = settings.serverBase
        let cred = settings.serverCredential(for: base)
        guard !base.isEmpty, let cred, !cred.clientId.isEmpty else {
            log("session end (\(reason)): no client id — server TTL expires it")
            return
        }
        guard let url = URL(string: "\(base)/api/sessions/end") else {
            log("session end (\(reason)): malformed serverBase — server TTL expires it")
            return
        }
        Task.detached {
            var req = URLRequest(url: url)
            req.httpMethod = "POST"
            req.timeoutInterval = 2
            req.setValue(cred.clientId, forHTTPHeaderField: "X-Client-Id")
            if !cred.secret.isEmpty { req.setValue(cred.secret, forHTTPHeaderField: "X-API-Key") }  // _require_write gate
            req.httpBody = try? JSONSerialization.data(withJSONObject: ["name": "ios-\(reason)"])
            guard let (data, resp) = try? await URLSession.shared.data(for: req) else { return }
            let code = (resp as? HTTPURLResponse)?.statusCode ?? -1
            let ok = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["ok"] as? Bool
            NSLog("[survey] session close (\(reason)) HTTP \(code) ok=\(String(describing: ok))")
        }
    }

    /// Persistence stops the moment the app leaves foreground. Rationale
    /// (Gregory 2026-11-25: dots needed TWO swipe-aways to die): willTerminate
    /// may fire ~never, but suspend-all leaves exactly one writer — the
    /// FINALIZE flush inside noteAppTerminating. A swipe-away (SIGKILL with no
    /// hook) leaves the last background flush: the newest-but-frozen session,
    /// restored only inside the 30-min window. Either way ONE swipe suffices.
    private var persistenceSuspended = false

    private var wasSuspended = false

    /// Offline-spooled rows are NOT a failed sync cycle (no attempt ever ran —
    /// the guard in flushDots returns before any POST), so the band must not
    /// persist across a quit: only attempts made while the network was open
    /// count toward the 10-cycle exception. An offline boot's ~10-min band
    /// starts when the first real attempts fail after the next network window.
    private func closeStallBandForQuit() {
        dotSpool.closeBandOnQuit()
    }

    func noteAppLeavingForeground() {
        persistenceSuspended = true
        persistTask?.cancel()   // drop any in-flight debounced re-save
        persistSessionNow()     // last complete copy, written before the clear path
        // The server record closes NOW, not at an unreliable willTerminate:
        // backgrounded == not actively wardriving, and iOS may SIGKILL the
        // suspended process with no hook at all (jetsam). wasSuspended gates
        // a single close until a foreground re-arm (60-s cooldown absorbs
        // quick app-switches; a >30-min background auto-starts fresh via TTL).
        if !wasSuspended && surveyOn {
            wasSuspended = true
            flushDotsSyncQuickly()   // one batch attempt before iOS freezes us
            closeSessionNow(reason: "background")
        }
    }

    /// Coming back to the foreground: persistence resumes and the survey loop
    /// (if still armed) re-opens the server session — resumed within the
    /// 30-min TTL (same row), fresh row after expiry.
    func noteAppForegrounded() {
        // No session reopen here (a foreground glance is not wardriving —
        // only survey-arming calls startSessionIfNeeded). Unfreeze so a
        // connectivity window can drain the offline spool via flush.
        persistenceSuspended = false
        wasSuspended = false
    }

    /// Swipe-away / app termination IS a session end (Gregory 2026-11-24
    /// bounded-session design): flush once, clear the store, close the server
    /// record — next open is a clean sheet. surveyOn deliberately KEPT
    /// (re-arming across quits stays a feature).
    func noteAppTerminating() {
        persistSessionNow()  // crash-safety copy kept for forensics
        flushDotsSyncQuickly()
        closeStallBandForQuit()
        clearStoreIfSynced(reason: "app-terminate")
        persistenceSuspended = true  // freeze AFTER posting: no window
        log("session finalized on quit (fresh dots next open)")
        closeSessionNow(reason: "app-terminate")
    }

    private func schedulePersist() {
        // real dot activity = a session is live again: unfreeze persistence
        persistenceSuspended = false
        persistTask?.cancel()
        persistTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            guard !Task.isCancelled else { return }
            self?.persistSessionNow()
        }
    }

    /// Synchronous flush: dots + route to SessionDiskStore. UserDefaults-backed
    /// bits (camera, last fix, arming) are written at their own change points.
    func persistSessionNow() {
        let base = settings.serverBase
        guard !base.isEmpty else { return }
        _ = SessionDiskStore.save(dots: sessionDots.all(), route: routePoints, serverBase: base)
    }

    /// Cold-launch restore, paired with persistSessionNow(). Display state is
    /// rebuilt wholesale; the survey LOOP is re-armed only if it was armed at
    /// last exit (Android parity: its foreground service survives restarts —
    /// the iOS process does not, hence the persisted arming flag). Live truth
    /// (radio, GPS lock, server polls) still gates every actual transmit.
    private func restoreSessionFromDisk() {
        // D5 honesty: the dot spool is session-independent durable state —
        // reflect its true pending count before the UI draws anything. The
        // EXCEPTION band (banner) is NOT restored blind: only a flush cycle can
        // prove a failed sync; a reopen merely knows the honest pending count.
        pendingDotsSync = dotSpool.pendingCount
        let base = settings.serverBase
        if !base.isEmpty, let s = SessionDiskStore.load(serverBase: base) {
            let dotAgeMs = (s.dots.map { $0.ts }.max() ?? 0)
            let dotAgeMin = dotAgeMs > 0
                ? (Date().timeIntervalSince1970 * 1000 - Double(dotAgeMs)) / 60_000
                : Date().timeIntervalSince(s.savedAt) / 60
            let ageMin = max(Date().timeIntervalSince(s.savedAt) / 60, dotAgeMin)
            if ageMin > 30 {
                SessionDiskStore.clear(serverBase: base)
                log("session expired (last dot \(Int(ageMin)) min ago > 30 min) — fresh dots")
            } else {
                sessionDots.restore(s.dots)
                dots = sessionDots.all()
                routePoints = s.route
                log("session restored: \(s.dots.count) dots, \(s.route.count) route pts (\(s.savedAt))")
            }
        }
        if let fix = settings.lastFix, position == nil {
            lastPosition = CLLocationCoordinate2D(latitude: fix.lat, longitude: fix.lon)
            position = lastPosition   // map can center on the last known position
        }
        if settings.surveyOn && !surveyOn {
            surveyArmed = true        // it WAS armed — resume-reconnect may fire
            setSurvey(on: true)       // loop holds at "awaiting channel/GPS" until real
        }
    }

    // MARK: - lifecycle: background resume must preserve the ramp AND redial the node

    /// Foreground resume: keep the earned smart-ping ramp (NEVER reset it here)
    /// and, if the BLE link dropped while we were frozen in the background,
    /// automatically redial the last node so the drawer doesn't sit on
    /// "Connect Radio" until the user taps. Debounced against rapid
    /// foreground/background flaps: at most one redial attempt per ~3 s.
    func appResumedFromBackground() {
        // drawer-perf 2026-12-23: stamp the resume so the grid/node poll loops
        // yield ~1.2 s (waitWhileRecentlyResumed) — iOS re-renders the app and
        // the BLE redial below stack with the first post-resume poll; the
        // samples showed those stalls (slow-return-from-multitask reports).
        lastResumeAt = Date().timeIntervalSince1970
        bridge.resumePreservingRamp()
        let now = Date().timeIntervalSince1970
        guard now - lastResumeReconnectAt >= 3.0 else { return }
        lastResumeReconnectAt = now
        reconnectLastOnResume()
    }

    /// Yield the poll loops briefly after a foreground resume (drawer-perf
    /// 2026-12-23). Suspended sleeps complete instantly on resume, so the
    /// first grid+node polls otherwise fire exactly while iOS re-renders the
    /// app and the resume BLE redial runs — three main-actor stacks at once.
    private func waitWhileRecentlyResumed() async {
        let elapsed = Date().timeIntervalSince1970 - lastResumeAt
        guard elapsed < 1.2 else { return }
        try? await Task.sleep(nanoseconds: UInt64((1.2 - elapsed) * 1_000_000_000))
    }

    /// Resume-path auto-reconnect (Android parity: MainActivity starts the
    /// service which reconnects Settings.lastRadioMac). Only when the survey is
    /// ARMED — i.e. a node actually connected this session — and the link is
    /// down. Unlike the launch path (maybeAutoReconnect, once per launch), this
    /// may fire again on a later resume. bridge.connect() itself serializes
    /// overlapping attempts (connecting/client guards + bounded 3x retry), and
    /// it is coroutine-dispatched on the Kotlin side (Dispatchers.Default), so
    /// this call returns immediately and the real connState ("connected" /
    /// "failed: …") arrives via onConnState — same pattern as connect(_:).
    private func reconnectLastOnResume() {
        guard surveyArmed else { return }   // never paired a node this session
        // Already up, or a connect is already in flight — do NOT stack connects.
        guard connState != "connected", !connState.hasPrefix("connecting…") else { return }
        let id = connectedId.isEmpty ? settings.lastNodeId : connectedId
        guard !id.isEmpty else { return }
        if connectedId.isEmpty {
            connectedId = id
            connectedName = settings.lastNodeName
        }
        // A resume redial supersedes any in-flight drop-reconnect loop and starts
        // its backoff fresh (t_aa416d9c): the background freeze may have dropped
        // the link, and this is the first foregrounded attempt.
        reconnectTask?.cancel()
        bridge.reconnectPolicy.reset()
        connState = "connecting…"
        log("resume: auto-reconnect \(connectedName.isEmpty ? String(id.prefix(8)) : connectedName)…")
        bridge.connect(identifier: id, name: connectedName)
    }
}

/// Live WS feed (web handleLiveEvent parity). Closures keep this class free of
/// controller internals — events hop to the main actor; the controller applies
/// web's gates. URL resolution mirrors web: https base dials same-origin /ws
/// (proxy mode); http base asks /api/health for the raw WARD_WS_PORT first
/// (the REST port does NOT serve /ws). Reconnects 1→30 s exponential backoff;
/// a clean open resets it. `stop()` is final: no reconnect after.
final class LiveFeed: NSObject, URLSessionWebSocketDelegate {
    private let baseProvider: () -> String          // AppSettings.serverBase
    private let onEvent: ([String: Any]) -> Void
    private let onLog: (String) -> Void
    private var task: URLSessionWebSocketTask?
    private var session: URLSession?
    private var backoffS: Double = 1
    private var wantOpen = false
    // P7 dead-air watchdog (web parity, app.js:1949-1956): an OPEN socket that
    // receives NOTHING for 75_000 ms (~2.5 heartbeats) is a dead connection —
    // web force-closes + redials; we tear down through the same path.
    private static let deadAirMs = 75_000
    private var lastMsgAt: TimeInterval = 0
    private var watchdogToken = 0

    init(baseProvider: @escaping () -> String,
         onEvent: @escaping ([String: Any]) -> Void,
         onLog: @escaping (String) -> Void) {
        self.baseProvider = baseProvider
        self.onEvent = onEvent
        self.onLog = onLog
    }

    func start() {
        wantOpen = true
        resolveAndDial()
    }

    func stop() {
        wantOpen = false
        watchdogToken += 1                       // kill any pending watchdog tick
        task?.cancel(with: .goingAway, reason: nil)
        task = nil
        session?.invalidateAndCancel()
        session = nil
    }

    private func resolveAndDial() {
        guard wantOpen, task == nil else { return }
        let base = baseProvider()
        // Proxy mode (https/funnel): same-origin /ws, no health round-trip.
        if let url = LiveGates.liveURL(base), base.hasPrefix("https://") {
            dial(url); return
        }
        // Direct mode: WARD_WS_PORT comes from /api/health (web parity — the
        // REST port answers 404 for /ws; the WS server is a separate listener).
        guard base.hasPrefix("http://"), let health = URL(string: base.hasSuffix("/") ? base + "api/health" : base + "/api/health") else {
            scheduleRetry(reason: "bad serverBase")
            return
        }
        URLSession.shared.dataTask(with: health) { [weak self] data, _, err in
            guard let self else { return }
            var port: Int?
            if let data, let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                port = (obj["ws_port"] as? NSNumber)?.intValue
            }
            DispatchQueue.main.async {
                guard self.wantOpen, self.task == nil else { return }
                if let url = LiveGates.liveURL(base, wsPort: port) {
                    self.dial(url)
                } else {
                    self.scheduleRetry(reason: err?.localizedDescription ?? "no ws_port in health")
                }
            }
        }.resume()
    }

    private func scheduleRetry(reason: String) {
        onLog("live: \(reason) — retry in \(Int(backoffS))s")
        guard wantOpen else { return }
        let delay = backoffS
        backoffS = min(backoffS * 2, 30)
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
            guard let self, self.wantOpen, self.task == nil else { return }
            self.resolveAndDial()
        }
    }

    private func dial(_ urlString: String) {
        // P6 (web app.js:1933): every dial opts into batched live frames with
        // the exact web query shape "...?batch=1" (see LiveGates.withBatch).
        guard wantOpen, task == nil, let url = URL(string: LiveGates.withBatch(urlString)) else { return }
        let sess = URLSession(configuration: .default, delegate: self, delegateQueue: nil)
        session = sess
        let t = sess.webSocketTask(with: url)
        task = t
        lastMsgAt = Date().timeIntervalSince1970 * 1000
        armWatchdog()
        t.resume()
        receive()
    }

    /// P7 dead-air watchdog tick chain (15 s resolution). Bumping
    /// `watchdogToken` — on re-dial, teardown or stop — cancels the pending
    /// tick; a stale-socket silence over 75_000 ms tears down and redials.
    private func armWatchdog() {
        watchdogToken += 1
        let my = watchdogToken
        DispatchQueue.main.asyncAfter(deadline: .now() + 15) { [weak self] in
            guard let self, self.wantOpen, my == self.watchdogToken, self.task != nil else { return }
            let silentMs = Date().timeIntervalSince1970 * 1000 - self.lastMsgAt
            if silentMs > Double(Self.deadAirMs) {
                self.onLog("live: dead-air \(Int(silentMs / 1000))s > \(Self.deadAirMs / 1000)s — watchdog reconnect")
                self.teardown(reason: "watchdog dead-air")
            } else {
                self.armWatchdog()
            }
        }
    }

    private func receive() {
        task?.receive { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(let msg):
                if case .string(let text) = msg, let data = text.data(using: .utf8),
                   let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                    DispatchQueue.main.async {
                        self.lastMsgAt = Date().timeIntervalSince1970 * 1000  // watchdog feed
                        self.onEvent(obj)
                    }
                }
                self.receive()
            case .failure(let err):
                DispatchQueue.main.async { self.teardown(reason: err.localizedDescription) }
            }
        }
    }

    /// Idempotent: first teardown wins; schedules the single retry.
    private func teardown(reason: String?) {
        guard task != nil || session != nil else { return }
        watchdogToken += 1                       // retire this socket's watchdog
        task = nil
        session?.invalidateAndCancel()
        session = nil
        onLog("live: lost (\(reason ?? "?")) — retry in \(Int(backoffS))s")
        guard wantOpen else { return }
        let delay = backoffS
        backoffS = min(backoffS * 2, 30)
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
            guard let self, self.wantOpen else { return }
            self.resolveAndDial()
        }
    }

    // URLSessionWebSocketDelegate — delivered on the session's delegate queue;
    // both handlers hop where they touch state.
    func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask,
                    didOpenWithProtocol p: String?) {
        backoffS = 1
        NSLog("wardriving live: connected")   // os_log: field-debug + sim gate hook
        DispatchQueue.main.async {
            self.lastMsgAt = Date().timeIntervalSince1970 * 1000  // open resets the dead-air budget
            self.onLog("live: connected")
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    didCompleteWithError error: Error?) {
        guard let error else { return }   // clean closes need no teardown race
        DispatchQueue.main.async { self.teardown(reason: error.localizedDescription) }
    }
}
