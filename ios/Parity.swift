// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import Foundation
import Security
import SwiftUI
import CoreLocation

// iOS analogs of the shared-Android modules, mirroring the core semantics:
//   Settings.kt         → AppSettings (UserDefaults prefs; credentials in Keychain via SecureStore, below)
//   PendingReports.kt   → ReportQueue (CAP 500, classify, 60s flush)
//   SessionDots.kt      → SessionDots (kind-colored breadcrumbs)

// MARK: - Grid compat (mirrors core GridMath.kt GRID_REF_LAT / DEFAULT_CELL_SIZE_M;
// contract v1 §8: refuse any server whose /api/hello disagrees)

enum GridParams {
    static let cellSizeM: Double = 300.0
    static let gridRefLat: Double = 43.0
}

// MARK: - SecureStore (Keychain for per-server credentials)
//
// NOTE ON FILE PLACEMENT: this enum is spec'd as ios/SecureStore.swift, but
// Wardriving.xcodeproj references sources EXPLICITLY (no filesystem-
// synchronized group) and editing project.pbxproj is forbidden for this
// change, so a new .swift file would never compile. The Keychain layer
// therefore lives here in Parity.swift, which IS in the target's Sources.
//
/// One generic-password item per server URL:
///   kSecClass       = kSecClassGenericPassword
///   kSecAttrService = "org.wardriving.ios.servers"
///   kSecAttrAccount = "<server base URL>"
///   kSecValueData   = JSON of AppSettings.ServerCred (clientId, secret, regionCode)
///   kSecAttrAccessible = kSecAttrAccessibleAfterFirstUnlock — the background
///     survey (location/bluetooth wakes) must read credentials after the first
///     unlock without a foreground unlock prompt.
///
/// Never throws and never crashes: every failure path logs the marker line
/// "securestore: fallback" and returns false/nil so AppSettings keeps the old
/// UserDefaults behavior on that device (Keychain hiccups must not brick
/// pairing).
enum SecureStore {
    static let service = "org.wardriving.ios.servers"

    private static func baseQuery(account: String? = nil) -> [String: Any] {
        var q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
        ]
        if let account { q[kSecAttrAccount as String] = account }
        return q
    }

    /// Raw JSON for one server URL; nil = absent or Keychain unavailable.
    static func read(account: String) -> Data? {
        var q = baseQuery(account: account)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &out)
        guard status == errSecSuccess else {
            if status != errSecItemNotFound { NSLog("securestore: fallback (read \(status))") }
            return nil
        }
        return out as? Data
    }

    /// Update-or-add for one server URL. Returns false on failure (caller
    /// falls back to the pre-Keychain UserDefaults map).
    @discardableResult
    static func write(_ data: Data, account: String) -> Bool {
        let attrs: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlock,
        ]
        var status = SecItemUpdate(baseQuery(account: account) as CFDictionary, attrs as CFDictionary)
        if status == errSecItemNotFound {
            var add = baseQuery(account: account)
            add[kSecValueData as String] = data
            add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
            status = SecItemAdd(add as CFDictionary, nil)
        }
        guard status == errSecSuccess else {
            NSLog("securestore: fallback (write \(status) for \(account))")
            return false
        }
        return true
    }

    /// Wipe every credential item for this app (TEST HOOK parity with
    /// AppSettings.wipeForTests — first-run state must include the Keychain).
    static func deleteAll() {
        let status = SecItemDelete(baseQuery() as CFDictionary)
        if status != errSecSuccess && status != errSecItemNotFound {
            NSLog("securestore: fallback (deleteAll \(status))")
        }
    }

    /// Delete the credential item for ONE server URL (custom-server removal:
    /// the entry and its stored credential go together — no orphans).
    static func delete(account: String) {
        let status = SecItemDelete(baseQuery(account: account) as CFDictionary)
        if status != errSecSuccess && status != errSecItemNotFound {
            NSLog("securestore: fallback (delete \(status) for \(account))")
        }
    }
}

// MARK: - Settings (mirrors android Settings.kt keys + defaults)

final class AppSettings {
    static let appId = "wardriving-ios"
    /// Contract v1 §8 bootstrap directory (settings-overridable via directoryUrl;
    /// replaces the old hardcoded SERVER default).
    static let defaultDirectoryUrl = "https://agent.tail9b7a54.ts.net/api/servers"
    private let d = UserDefaults.standard

    private enum K {
        static let reportNet = "reportOverInternet"   // default true (Android parity)
        static let recon = "reconEnabled"              // default true
        static let hops = "consumedHops"               // 8 sentinel = off (Android parity)
        static let follow = "followMe"                 // default true
        static let palette = "palette"                // colorblind palette name (Android 'palette' key parity); default "default"
        static let showNodes = "showNodes"            // node badges on the map; default true (t_19bde4e2)
        static let clientId = "clientId"         // LEGACY plaintext — migration source only, cleared on first launch
        static let secret = "clientSecret"       // LEGACY plaintext — migration source only, cleared on first launch
        static let surveyMode = "surveyMode"           // "active" | "passive" (web parity)
        static let smart = "smartEnabled"              // smart-ping toggle; default true (Android KEY_SMART parity)
        static let lastNodeId = "lastNodeId"           // CoreBluetooth UUID of last node
        static let lastNodeName = "lastNodeName"       // display name for the auto-reconnect prompt
        static let serverBase = "serverBase"           // active server URL; "" until picked (contract §8)
        static let directoryUrl = "directoryUrl"       // server-directory endpoint override
        static let serversJson = "serversJson"   // LEGACY plaintext cred map — migrated to Keychain, then removed
        static let customServers = "customServers"   // user-managed custom server list (url+label only, no secrets)
        // Session retention across process death (Gregory 2026-11-22: swap-away
        // wiped camera + dots because iOS is free to kill a backgrounded app —
        // unlike Android, where the foreground service keeps the process alive).
        static let camera = "cameraRegion"             // [lat, lon, latSpan, lonSpan]
        static let lastFix = "lastFix"                 // [lat, lon] (quantized 1e-5)
        static let surveyOn = "surveyOnArmed"          // survey switch state at last exit
        // BLE debug panel visibility (2026-12-13, Gregory: "keep ble debug on by
        // default until this issue is fully resolved"). Default TRUE so the on-device
        // connect-scan trace is always visible during the 🧪 bonding investigation;
        // persisted so it survives launches. Flip default back to false once resolved.
        static let bleDebug = "bleDebugOn"             // default true (investigation)
    }

    // ---- session retention (map camera / last fix / survey arming) ----

    /// Plain-socket camera record — deliberately NOT MKCoordinateRegion so this
    /// file keeps its CoreLocation-only import. ContentView bridges to MapKit.
    struct SavedCamera: Equatable {
        var lat: Double, lon: Double, latSpan: Double, lonSpan: Double
    }

    /// The user's camera from the last session, nil until they pan/zoom once.
    var cameraRegion: SavedCamera? {
        get {
            guard let a = d.array(forKey: K.camera) as? [Double], a.count == 4,
                  a.allSatisfy({ $0.isFinite }) else { return nil }
            return SavedCamera(lat: a[0], lon: a[1], latSpan: a[2], lonSpan: a[3])
        }
        set {
            guard let v = newValue else { d.removeObject(forKey: K.camera); return }
            d.set([v.lat, v.lon, v.latSpan, v.lonSpan], forKey: K.camera)
        }
    }

    /// Last published GPS fix (lat/lon quantized at 1e-5 like survey.position).
    /// Restored at launch so the map centers on the last known position even
    /// before a fresh fix arrives.
    var lastFix: (lat: Double, lon: Double)? {
        get {
            guard let a = d.array(forKey: K.lastFix) as? [Double], a.count == 2,
                  a.allSatisfy({ $0.isFinite }) else { return nil }
            return (a[0], a[1])
        }
        set {
            guard let v = newValue else { d.removeObject(forKey: K.lastFix); return }
            d.set([v.lat, v.lon], forKey: K.lastFix)
        }
    }

    /// Survey arming at last exit (Android parity: the foreground service
    /// survives restarts, so the loop is still armed after a relaunch — the
    /// iOS process does NOT survive, hence explicit persistence).
    var surveyOn: Bool {
        get { d.bool(forKey: K.surveyOn) }
        set { d.set(newValue, forKey: K.surveyOn) }
    }

    /// TEST HOOK: restore first-run server state (used with the -wipeServer
    /// launch arg by ServerPickerUITests). Removes only server identity/pair
    /// keys (UserDefaults AND Keychain); radio + survey prefs stay.
    func wipeForTests() {
        [K.serverBase, K.clientId, K.secret, K.serversJson, K.directoryUrl, K.customServers].forEach { d.removeObject(forKey: $0) }
        SecureStore.deleteAll()
        d.synchronize()
    }

    /// One entry of the per-server credential map (contract v1 §8):
    /// stored as ONE Keychain item per server URL (SecureStore); the value is
    /// this struct's JSON. The legacy UserDefaults plaintext map
    /// (serversJson) is only a migration source + Keychain-failure fallback.
    struct ServerCred: Codable, Equatable {
        var clientId: String = ""
        var secret: String = ""
        var regionCode: String = ""
    }

    init() {
        // One-shot Keychain migration (2026-11): a plaintext serversJson map left
        // by a pre-Keychain build moves to one Keychain item per server; the
        // plaintext is removed ONLY when every write succeeded, so a partial
        // failure re-fires on next launch and the read path keeps serving.
        migratePlaintextServersToKeychain()
        // Legacy migration (contract §8): pre-§8 builds kept one clientId/secret +
        // serverBase in plaintext — move into the per-server Keychain entry and
        // clear the plaintext fields. Idempotent: the legacy keys are removed
        // once moved, so this can never re-fire.
        let legacyClient = d.string(forKey: K.clientId) ?? ""
        let legacySecret = d.string(forKey: K.secret) ?? ""
        let base = d.string(forKey: K.serverBase) ?? ""
        if !base.isEmpty, !legacySecret.isEmpty, serverCredential(for: base) == nil {
            var cred = ServerCred()
            cred.clientId = legacyClient
            cred.secret = legacySecret
            setServerCredential(cred, for: base)
            d.removeObject(forKey: K.clientId)
            d.removeObject(forKey: K.secret)
        }
    }

    var reportOverInternet: Bool {
        get { d.object(forKey: K.reportNet) as? Bool ?? true }
        set { d.set(newValue, forKey: K.reportNet) }
    }
    var reconEnabled: Bool {
        get { d.object(forKey: K.recon) as? Bool ?? true }
        set { d.set(newValue, forKey: K.recon) }
    }
    /// Smart ping enabled — persisted (Android Settings.smartEnabled / web
    /// 'wardriving-smartcfg' parity; default ON, Gregory 2026-10-31). iOS kept
    /// this in memory only until 2026-12-12: a background kill silently
    /// restored Smart ON with ladder backoff ("smart ping off doesn't work as
    /// expected on iOS" — the OFF must survive relaunch like every other
    /// toggle here).
    var smartEnabled: Bool {
        get { d.object(forKey: K.smart) as? Bool ?? true }
        set { d.set(newValue, forKey: K.smart) }
    }
    /// nil = filter off. Stored with 8 as the "off" sentinel like Android.
    var consumedHops: Int? {
        get { (d.object(forKey: K.hops) as? Int).flatMap { $0 ... 7 ~= $0 ? $0 : nil } }
        set { d.set(newValue ?? 8, forKey: K.hops) }
    }
    var followMe: Bool {
        get { d.object(forKey: K.follow) as? Bool ?? true }
        set { d.set(newValue, forKey: K.follow) }
    }
    /// BLE debug panel visibility. Default OFF (Gregory 2026-12-13: "I don't think
    /// it needs to be visible right now but want it easy to bring back in the code as
    /// needed"). The UI toggle is currently hidden (ContentView.swift `if false &&`);
    /// to restore: flip that back to `if survey.showBleDebug` and change this default
    /// to `true`.
    var bleDebugOn: Bool {
        get { d.object(forKey: K.bleDebug) as? Bool ?? false }
        set { d.set(newValue, forKey: K.bleDebug) }
    }
    /// Node badges on the map (t_19bde4e2). Default VISIBLE (current
    /// behavior); hiding is a pure render gate — the server node poll keeps
    /// running and re-show is instant.
    var showNodes: Bool {
        get { d.object(forKey: K.showNodes) as? Bool ?? true }
        set { d.set(newValue, forKey: K.showNodes) }
    }
    /// Colorblind palette name (t_738baf47; Android Settings.palette key parity).
    /// Default "default". Validated against StatusPaletteMirror.names so a bad
    /// stored value can never crash the map paint — falls back to "default".
    var paletteName: String {
        get {
            let v = d.string(forKey: K.palette) ?? "default"
            return StatusPaletteMirror.names.contains(v) ? v : "default"
        }
        set {
            let v = StatusPaletteMirror.names.contains(newValue) ? newValue : "default"
            d.set(v, forKey: K.palette)
        }
    }
    /// Persisted transmit mode (web SURVEY_KEY parity): "active" (default) | "passive".
    var surveyMode: String {
        get { d.string(forKey: K.surveyMode) == "passive" ? "passive" : "active" }
        set { d.set(newValue == "passive" ? "passive" : "active", forKey: K.surveyMode) }
    }
    /// Last connected node's CoreBluetooth identifier — used for auto-reconnect on launch.
    var lastNodeId: String {
        get { d.string(forKey: K.lastNodeId) ?? "" }
        set { d.set(newValue, forKey: K.lastNodeId) }
    }
    var lastNodeName: String {
        get { d.string(forKey: K.lastNodeName) ?? "" }
        set { d.set(newValue, forKey: K.lastNodeName) }
    }

    // ---- multi-region server store (contract v1 §8) ----

    /// Active server URL. Defaults EMPTY — no hardcoded funnel anywhere; an empty
    /// value means the first-run region picker must run before any request flies.
    var serverBase: String {
        get { d.string(forKey: K.serverBase) ?? "" }
        set { d.set(newValue, forKey: K.serverBase) }
    }
    /// Where the IATA-keyed server directory is fetched (env/settings-overridable).
    var directoryUrl: String {
        get { d.string(forKey: K.directoryUrl) ?? Self.defaultDirectoryUrl }
        set { d.set(newValue, forKey: K.directoryUrl) }
    }
    // Credentials: Keychain (SecureStore) is primary; the legacy UserDefaults
    // plaintext map is migration source + fallback when a Keychain write fails.

    /// Legacy plaintext map (pre-Keychain builds), decoded. Empty when absent/corrupt.
    private func plaintextMap() -> [String: ServerCred] {
        guard let raw = d.string(forKey: K.serversJson),
              let data = raw.data(using: .utf8),
              let map = try? JSONDecoder().decode([String: ServerCred].self, from: data)
        else { return [:] }
        return map
    }

    /// One-shot migration: every entry of the plaintext map becomes one Keychain
    /// item; the plaintext key is removed only when ALL writes succeeded (the
    /// migration re-fires next launch otherwise, and reads fall back to it).
    private func migratePlaintextServersToKeychain() {
        let map = plaintextMap()
        guard !map.isEmpty else { return }
        var allOK = true
        for (url, cred) in map {
            guard let data = try? JSONEncoder().encode(cred) else { allOK = false; continue }
            if !SecureStore.write(data, account: url) { allOK = false }
        }
        if allOK { d.removeObject(forKey: K.serversJson) }
    }

    func serverCredential(for url: String) -> ServerCred? {
        if let data = SecureStore.read(account: url),
           let cred = try? JSONDecoder().decode(ServerCred.self, from: data) {
            return cred
        }
        return plaintextMap()[url]   // pre-migration / Keychain-unavailable fallback
    }

    func setServerCredential(_ cred: ServerCred, for url: String) {
        if let data = try? JSONEncoder().encode(cred), SecureStore.write(data, account: url) {
            return
        }
        // Keychain unavailable (SecureStore already logged "securestore:
        // fallback"): keep the OLD behavior — plaintext map in UserDefaults —
        // so pairing never breaks on Keychain hiccups. Never crashes.
        var map = plaintextMap()
        map[url] = cred
        if let out = try? JSONEncoder().encode(map), let s = String(data: out, encoding: .utf8) {
            d.set(s, forKey: K.serversJson)
        }
    }

    /// Credential of the ACTIVE server (X-API-Key + client_id always come from here).
    var activeCredential: ServerCred? { serverCredential(for: serverBase) }
    var activeClientId: String { activeCredential?.clientId ?? "" }
    var activeSecret: String { activeCredential?.secret ?? "" }
    var activeRegionCode: String { activeCredential?.regionCode ?? "" }

    // ---- user-managed custom servers (t_9176b618) ----
    /// A server the user added by hand (e.g. the DEV testbed, no longer in the
    /// published directory). Persisted as JSON in UserDefaults — the app
    /// container, so it survives app UPGRADES; a delete+reinstall wipes it
    /// (Keychain credentials may survive reinstall, which is harmless:
    /// connect() reuses stored creds by URL). Labels are user-editable; the
    /// URL is the identity (normalized: trimmed, no trailing slash).
    struct CustomServer: Codable, Equatable, Identifiable {
        var url: String
        var label: String
        var id: String { url }
    }

    private func normalizedCustomUrl(_ raw: String) -> String {
        raw.trimmingCharacters(in: .whitespaces).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    var customServers: [CustomServer] {
        get {
            guard let raw = d.string(forKey: K.customServers),
                  let data = raw.data(using: .utf8),
                  let list = try? JSONDecoder().decode([CustomServer].self, from: data)
            else { return [] }
            return list
        }
        set {
            if let out = try? JSONEncoder().encode(newValue),
               let s = String(data: out, encoding: .utf8) {
                d.set(s, forKey: K.customServers)
            }
        }
    }

    /// Save (or re-label, if the URL is already listed). Returns false when the
    /// URL is not a valid https address.
    @discardableResult
    func addCustomServer(url raw: String, label: String) -> Bool {
        let url = normalizedCustomUrl(raw)
        guard url.hasPrefix("https://") else { return false }
        var list = customServers
        if let i = list.firstIndex(where: { $0.url == url }) {
            list[i].label = label
        } else {
            list.append(CustomServer(url: url, label: label))
        }
        customServers = list
        return true
    }

    /// Relabel an existing custom server; no-op when the URL is not listed.
    func renameCustomServer(url raw: String, newLabel: String) {
        let url = normalizedCustomUrl(raw)
        guard let i = customServers.firstIndex(where: { $0.url == url }) else { return }
        var list = customServers
        list[i].label = newLabel
        customServers = list
    }

    /// Delete a custom-server entry AND its stored credential (Keychain item +
    /// plaintext-map row). The caller must refuse removal of the ACTIVE server.
    func removeCustomServer(url raw: String) {
        let url = normalizedCustomUrl(raw)
        customServers = customServers.filter { $0.url != url }
        removeServerCredential(for: url)
    }

    /// Forget the credential for one server URL (Keychain + plaintext map).
    func removeServerCredential(for url: String) {
        SecureStore.delete(account: url)
        var map = plaintextMap()
        if map.removeValue(forKey: url) != nil {
            if let out = try? JSONEncoder().encode(map), let s = String(data: out, encoding: .utf8) {
                d.set(s, forKey: K.serversJson)
            }
        }
    }
}

// MARK: - PendingReports (mirrors core/net/PendingReports.kt)

enum ReportSendResult { case ok, permanent, retry }

final class ReportQueue {
    static let cap = 500
    static let flushIntervalMs = 60_000

    private let d = UserDefaults.standard
    private let key = "reportQueue"
    /// Contract v1 §8: entries are partitioned per server — every enqueue stamps
    /// "srv" with the ACTIVE server URL, and flush only drains entries whose srv
    /// matches the current serverBase (roaming: foreign entries stay queued until
    /// the user switches back; cap 500 still applies to the combined backlog).
    private let settings = AppSettings()

    func all() -> [[String: Any]] {
        guard let raw = d.string(forKey: key),
              let arr = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [[String: Any]]
        else { return [] }
        return arr
    }
    var size: Int { all().count }

    func enqueue(_ payload: [String: Any], nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) {
        var q = all()
        var item = payload
        item["srv"] = settings.serverBase   // origin server at enqueue time
        q.append(item)
        while q.count > Self.cap { q.removeFirst() }
        save(q)
    }

    func flush(send: ([String: Any]) async -> (ReportSendResult, Int)) async -> (kept: Int, sent: Int, dropped: Int) {
        let q = all()
        guard !q.isEmpty else { return (0, 0, 0) }
        let current = settings.serverBase
        var keep: [[String: Any]] = []
        var sent = 0, dropped = 0
        for item in q {
            // srv mismatch → belongs to another region; keep queued untouched.
            // Entries without "srv" predate partitioning: treat as the active
            // server so they drain once and age out (contract §8).
            if let srv = item["srv"] as? String, srv != current {
                keep.append(item)
                continue
            }
            // "srv" is queue-internal routing — never ship it on the wire.
            var out = item
            out["srv"] = nil
            // P5 web parity: the SERVER stamps the clock — live reports carry no
            // client timestamp. Items queued by an older build may still hold a
            // stored ts; strip it at FLUSH so the server's stamp always wins.
            out["ts"] = nil
            let (r, _) = await send(out)
            switch r {
            case .ok: sent += 1
            case .permanent:
                // Never silently lose a client-ACKED dot: a 400 here is almost
                // always a transient server contract drift, not a bad fix. Retain
                // acked reports until the server truly picks them up (ok), so the
                // cyan status survives; cap (500) bounds the backlog. Non-acked
                // permanent failures still drop as before.
                if (item["client_acked"] as? Bool ?? false) { keep.append(item) }
                else { dropped += 1 }
            case .retry: keep.append(item)
            }
        }
        save(keep)
        return (keep.count, sent, dropped)
    }

    /// Web-client semantics: 2xx ok, 400 permanent (drop), everything else retry.
    static func classify(status: Int, networkFailed: Bool) -> ReportSendResult {
        if networkFailed { return .retry }
        if (200...299).contains(status) { return .ok }
        if status == 400 { return .permanent }
        return .retry
    }

    private func save(_ q: [[String: Any]]) {
        if let data = try? JSONSerialization.data(withJSONObject: q) {
            d.set(String(data: data, encoding: .utf8), forKey: key)
        }
    }
}

// MARK: - DotSyncSpool (dot-sync design D1/D6, 2026-11-25)
//
// Every painted session dot must durably reach the server (/api/dots): foreign
// "Intercept" hears are the purple cells' ONLY source — the RF ear never sees
// them. Delivery proof = the server's per-dot acks (the acked list in each
// POST /api/dots response); the local store trims on that frontier ONLY.
// D6: past `coalesceAt` pending rows, redundant dots (same cell + same kind)
// fold into aggregate rows (count/first/last); a dot that RAISES its cell's
// ladder rung keeps its own identity (folding prefers the highest-rung row).
// Past `cap`, oldest un-acked evict — logged + surfaced, never silent.
struct DotSyncRow {
    var dotId: String
    var ts: Int64
    var lat: Double
    var lon: Double
    var kind: String
    var tier: Int?
    var cellX: Int?
    var cellY: Int?
    var count: Int
    var firstTs: Int64
    var lastTs: Int64
    var session: String?
    /// THE JOIN KEY (dot-only model, Gregory 2026-12-07): the mesh packet id
    /// this dot's survey ping carried (the dot's ackId). The server grades the
    /// dot via an exact `pkt_id` match against a retained hearing (server RF ear
    /// OR a recon client on the Wardriving channel) — without it the dot can
    /// never climb to green server-side. nil for dots that never had a packet
    /// (e.g. guid-registration rows). Carried on the wire as `pkt_id`.
    var pktId: Int?
}

final class DotSyncSpool {
    static let coalesceAt = 400   // pending rows -> start folding (D6)
    static let cap = 2_000        // rows after folding -> evict oldest (D6)
    /// Exception gate (Gregory 2026-11-27): the callout fires only after this
    /// many ATTEMPTED sync cycles with zero acks (~10 min at the 60 s cadence).
    /// Any pending backlog that syncs inside the window is normal, silent state.
    static let exceptionThreshold = 10

    private let d = UserDefaults.standard
    private let key = "dotSyncSpool"
    /// Exception band, durable in the same JSON as the rows (survives relaunch:
    /// a 3-day offline boot is still an exception, minutes honest from the
    /// anchor). syncOk = last successful ack; stall = first failed attempt of
    /// the current un-acked band.
    private let kSyncOk = "syncOk"     // epoch s of last acked batch (0 = never)
    private let kStall = "stall"       // epoch s band start (absent = not stalled)
    /// Per-server partition like ReportQueue (contract §8): dots belong to the
    /// server whose ladder painted them.
    private let settings = AppSettings()
    /// D6 latch: once the spool crossed coalesceAt, folding stays ON — the
    /// spool only shrinks via acks, and a folded spool must keep folding so
    /// the cell row count can't creep back up past the threshold again.
    private var dotsFoldLatch = false

    private func all() -> [[String: Any]] {
        guard let raw = d.string(forKey: key),
              let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
              let arr = obj["rows"] as? [[String: Any]]
        else { return [] }
        return arr
    }
    /// Rows queued for the CURRENT server (the honest pending count, D5).
    var pendingCount: Int {
        all().filter { ($0["srv"] as? String) == settings.serverBase }.count
    }
    /// Latch recovery after relaunch: content decides (folded rows exist OR
    /// the spool is over threshold).
    private func ensureLatch(_ q: [[String: Any]]) {
        if dotsFoldLatch { return }
        if q.count > Self.coalesceAt { dotsFoldLatch = true; return }
        if q.contains(where: { (($0["ackedIds"] as? [String])?.count ?? 0) > 1 }) { dotsFoldLatch = true }
    }

    func enqueue(_ rows: [DotSyncRow]) {
        var q = all()
        ensureLatch(q)
        let srv = settings.serverBase
        for r in rows {
            var item: [String: Any] = ["dotId": r.dotId, "ts": r.ts, "lat": r.lat,
                                       "lon": r.lon, "kind": r.kind, "count": r.count,
                                       "firstTs": r.firstTs, "lastTs": r.lastTs, "srv": srv]
            if let t = r.tier { item["tier"] = t }
            if let cx = r.cellX { item["cellX"] = cx }
            if let cy = r.cellY { item["cellY"] = cy }
            if let s = r.session { item["session"] = s }
            // THE JOIN KEY (dot-only, 2026-12-07): carried so the wire batch can
            // emit `pkt_id` for the server's grade-by-pkt-id match.
            if let p = r.pktId { item["pktId"] = p }
            q.append(item)
        }
        // once the spool has EVER crossed the threshold, every enqueue folds
        // (D6: a 30-min drive past 400 pending keeps folding as new dots add)
        if q.count > Self.coalesceAt { dotsFoldLatch = true }
        save(dotsFoldLatch ? enforceCap(coalesceIfNeeded(q)) : q)   // save carries the band
    }

    /// Fold key: the CELL alone — true D6 redundancy is "dots inside a single
    /// cell boundary" regardless of rung (the same place re-visited shows up
    /// as pending→acked→… kinds; those ARE the redundant rows). Rows without
    /// a cell (raw position dots) never fold.
    private func foldKey(_ item: [String: Any]) -> String? {
        guard let cx = (item["cellX"] as? NSNumber)?.intValue,
              let cy = (item["cellY"] as? NSNumber)?.intValue else { return nil }
        return "\(cx)_\(cy)"
    }
    /// The folded row's rung = the HIGHEST rank folded in (that's what makes
    /// a cell's dots meaningful to the server; kind carries the head's kind).
    private func effRank(_ item: [String: Any]) -> Int {
        if let t = (item["tier"] as? NSNumber)?.intValue { return t }
        return rank(item)
    }
    private func num(_ item: [String: Any], _ k: String) -> Int64? {
        (item[k] as? NSNumber)?.int64Value     // JSON round-trips numbers as NSNumber
    }
    private func idsOf(_ item: [String: Any]) -> [String] { (item["ackedIds"] as? [String]) ?? [] }
    private func cnt(_ item: [String: Any]) -> Int {
        Int((item["count"] as? NSNumber)?.int64Value ?? 1)
    }
    private func rank(_ item: [String: Any]) -> Int {
        DotKind(rawValue: (item["kind"] as? String) ?? "")?.rank ?? -1
    }

    /// D6: only once the spool grows past coalesceAt do redundant rows fold.
    /// The fold keeps the HIGHEST-rung row's identity (a rung-raiser is never
    /// folded away); equals/lower merge into it with summed counts + time range.
        private func coalesceIfNeeded(_ q: [[String: Any]]) -> [[String: Any]] {
        // deterministic single pass: first registration wins position and head
        // identity; higher rungs fold INTO the cell's head (max tier wins — the
        // rung RAISER is never lost, its rank rides the head's tier), counts and
        // time spans merge, every dot id is kept in ackedIds for the ack frontier.
        var out: [[String: Any]] = []
        var slotOf: [String: Int] = [:]   // foldKey -> index in out (stable: out only appends)
        for item in q {
            guard let k = foldKey(item) else { out.append(item); continue }
            let itemId = (item["dotId"] as? String) ?? ""
            // head ids ride ACROSS folds: registration must not discard a
            // previously-folded head's ackedIds (dot_ids would stop acking).
            if let slot = slotOf[k] {
                var carried = idsOf(out[slot])
                var m = out[slot]
                m["count"] = cnt(m) + cnt(item)
                if let ft = num(item, "firstTs"), let mft = num(m, "firstTs"), mft > ft { m["firstTs"] = ft }
                if let lt = num(item, "lastTs"), let mlt = num(m, "lastTs"), mlt < lt { m["lastTs"] = lt }
                if let t = (m["tier"] as? NSNumber)?.intValue, effRank(item) > t { m["tier"] = effRank(item) }
                if !carried.contains(itemId) { carried.append(itemId) }
                m["ackedIds"] = carried
                out[slot] = m
                continue
            }
            var head = item
            head["tier"] = effRank(item)
            var headIds = idsOf(item)
            if !headIds.contains(itemId) { headIds.append(itemId) }
            head["ackedIds"] = headIds
            slotOf[k] = out.count
            out.append(head)
        }
        return out
    }

    private func enforceCap(_ q: [[String: Any]]) -> [[String: Any]] {
        guard q.count > Self.cap else { return q }
        let drop = q.count - Self.cap
        NSLog("[dots] spool cap %d: evicted %d oldest un-acked rows", Self.cap, drop)
        return Array(q.dropFirst(drop))
    }

    /// Next flush batch for the current server (wire payload, no routing key).
    func batch(limit: Int = 200) -> (session: String?, rows: [[String: Any]]) {
        let srv = settings.serverBase
        var rows: [[String: Any]] = []
        var session: String?
        for item in all() where (item["srv"] as? String) == srv {
            if rows.count >= limit { break }
            if session == nil { session = item["session"] as? String }
            var out: [String: Any] = ["dot_id": item["dotId"] ?? "", "ts": item["ts"] ?? 0,
                                      "lat": item["lat"] ?? 0.0, "lon": item["lon"] ?? 0.0,
                                      "kind": item["kind"] ?? "", "count": cnt(item)]
            // WIRE BOUNDARY (dot-only model, Gregory 2026-12-07): the spool item
            // carries the DotKind NAME internally (rank/fold logic resolves
            // DotKind(rawValue:) off it), but the SERVER maps the wire `kind` by
            // COLOR HEX. Convert name -> hex here so the server can read the rung
            // (a name fell through to DROP -> red cell). Unknown/already-hex kinds
            // pass through untouched.
            if let name = item["kind"] as? String,
               let dk = DotKind(rawValue: name) {
                out["kind"] = dk.hex
            }
            for (wire, local) in [("tier", "tier"), ("cell_x", "cellX"), ("cell_y", "cellY"),
                                  ("first_ts", "firstTs"), ("last_ts", "lastTs")] {
                if let v = item[local] { out[wire] = v }
            }
            // THE JOIN KEY (dot-only model, Gregory 2026-12-07): the mesh packet
            // id this dot's survey ping carried. The server grades the dot via an
            // exact pkt_id match against a retained hearing (server RF ear OR a
            // recon client on the Wardriving channel) — without it the dot can
            // never climb to green server-side. The fold head carries it (children
            // fold into ackedIds); guid-registration rows have none.
            if let p = item["pktId"] { out["pkt_id"] = p }
            if let folded = item["ackedIds"] as? [String], !folded.isEmpty {
                out["dot_ids"] = folded    // server stores one row, acks every id
            }
            rows.append(out)
        }
        return (session, rows)
    }

    /// Drop rows whose dots the server acked (trim frontier). A folded row
    /// goes only when EVERY dot id it carries is acked — partial acks keep it.
    func markAcked(ids: [String]) {
        let gone = Set(ids)
        let keep = all().filter {
            if ($0["srv"] as? String) != settings.serverBase { return true }
            let list = idsOf($0)
            if list.isEmpty { return !gone.contains(($0["dotId"] as? String) ?? "") }
            return !list.allSatisfy { gone.contains($0) }
        }
        save(keep)
    }

    // MARK: sync-exception band (Gregory 2026-11-27: callouts are exceptions)
    //
    // A pending backlog that syncs within 10 cycles is NORMAL, silent state —
    // the drawer row carries it. The callout surface (banner) opens only when
    // ATTEMPTED cycles keep returning zero acks: band anchored at the last
    // successful ack (or the first failure when no ack has ever landed),
    // minutes derived from band age so a background freeze can't lose counted
    // cycles, durable in UserDefaults so a relaunch keeps the honest age.

    private var syncOkAt: TimeInterval {
        get { (d.object(forKey: kSyncOk) as? NSNumber)?.doubleValue ?? 0 }
        set { d.set(newValue, forKey: kSyncOk) }
    }
    private var stallAt: TimeInterval? {
        get { (d.object(forKey: kStall) as? NSNumber)?.doubleValue }
        set { if let v = newValue { d.set(v, forKey: kStall) } else { d.removeObject(forKey: kStall) } }
    }
    /// Anchor for the current/next band: last ack, or the first failure when
    /// the client has never been acked (minutes then read from first stall).
    private func lastSyncOkAt() -> TimeInterval { max(syncOkAt, stallAt ?? 0) }

    /// Successful ack batch: closes the exception, band and all.
    func markSyncOk(now: TimeInterval = Date().timeIntervalSince1970) {
        syncOkAt = now
        stallAt = nil
        saveBandOnly()
    }
    /// One flush cycle's outcome. rows>0 with zero acks = failed cycle
    /// (escalate); acks = close; a rows==0 probe (no backlog / route not open
    /// yet) is NOT a cycle and never escalates.
    func noteSyncAttempt(rows: Int, acked: Int, now: TimeInterval = Date().timeIntervalSince1970) {
        if acked > 0 { markSyncOk(now: now); return }
        guard rows > 0 else { return }
        let anchored = max(stallAt ?? now, lastSyncOkAt())
        guard anchored != stallAt else { return }   // band unchanged — no write churn
        stallAt = anchored
        saveBandOnly()
    }
    /// Backlog fully drained with no ack since the band opened (or ever): end
    /// the band, so a fresh backlog after a clean slate starts its own
    /// ~10-min band instead of inheriting stale age.
    func resetIfDrained(now: TimeInterval = Date().timeIntervalSince1970) {
        guard stallAt != nil, syncOkAt < stallAt! else { return }
        stallAt = nil
        saveBandOnly()
    }
    /// Quit rule (paired with the sync-quick flush): offline-spooled rows are
    /// NOT failed cycles — no attempt ran while the network was closed — so a
    /// counted band must never inherit across a quit. syncOk stays (honest
    /// last-ack fact); the stall re-opens fresh on the first failed attempt
    /// after the next network window.
    func closeBandOnQuit() {
        guard stallAt != nil else { return }
        stallAt = nil
        saveBandOnly()
    }
    /// Banner truth: (pending count, whole minutes since the anchor) only while
    /// STALLED, dots are actually pending for the current server, and the band
    /// has run its full threshold of cycles. nil = stay silent.
    func bannerInfo(now: TimeInterval = Date().timeIntervalSince1970) -> (count: Int, minutes: Int)? {
        guard stallAt != nil else { return nil }
        let n = pendingCount
        guard n > 0, now - lastSyncOkAt() >= Double(Self.exceptionThreshold * 60) else { return nil }
        return (n, max(1, Int((now - lastSyncOkAt()) / 60)))
    }

    private func save(_ q: [[String: Any]]) {
        // no window for band writes: markSyncOk/noteSyncAttempt could evict
        // keys a sibling enqueue save still holds — read, mutate, write atomically
        var obj: [String: Any] = ["rows": q]
        if syncOkAt > 0 { obj[kSyncOk] = syncOkAt }
        if let s = stallAt { obj[kStall] = s }
        if let data = try? JSONSerialization.data(withJSONObject: obj) {
            d.set(String(data: data, encoding: .utf8), forKey: key)
        }
    }
    /// Non-row mutation (the exception band): read the current rows, write
    /// them back with the freshly-set band keys. One object, one save — the
    /// band can never be lost to an interleaved enqueue (markSyncOk fires
    /// only inside markAcked, which already saves rows itself).
    private func saveBandOnly() { save(all()) }
}

// MARK: - SessionDots (mirrors core/net/SessionDots.kt; colors = StatusPalette.Dots)

enum DotKind: String {
    case pending, acked, heard, drop, covered, congested, cotravel, obsTeal, obsYellow, confirmed, skipOther

    var hex: String {
        switch self {
        case .pending:    return "#9aa0a6"
        case .acked:      return "#17a2b8"
        case .heard:      return "#b388ff"
        case .drop:       return "#bd2130"
        case .covered:    return "#000000"
        case .congested:  return "#ffffff"
        case .cotravel:   return "#ff69b4"
        case .skipOther:  return "#ff69b4"   // web DOT_SKIP_OTHER: one pink bucket
        case .obsTeal:    return "#0d9488"
        case .obsYellow:  return "#fadb14"
        case .confirmed:  return "#1e7e34"   // StatusPalette.Dots.GREEN — server-confirmed
        }
    }
    var label: String {
        switch self {
        case .pending:    return "sent — no response yet"
        case .acked:      return "acked"
        case .heard:      return "heard by third party"
        case .drop:       return "no relay / timeout"
        case .covered:    return "skip: already covered"
        case .congested:  return "skip: channel congested"
        case .cotravel:   return "co-travel promotion"
        case .skipOther:  return "skip: pacing/waiting"
        case .obsTeal:    return "observer: stationary/independent hop"
        case .obsYellow:  return "observer: both moving"
        case .confirmed:  return "server-confirmed — the server's ear heard it by RF"
        }
    }
    var color: Color { Color(hex: hex) }
}

extension DotKind {
    /// Ladder rank (same order as the web DOT_* lifecycle + server grades).
    var rank: Int {
        switch self {
        case .drop:      return 0
        case .pending:   return 1
        case .heard:     return 2
        case .covered:   return 3
        case .congested: return 4
        case .obsYellow: return 5
        case .obsTeal:   return 6
        case .cotravel:  return 7
        case .skipOther: return 8
        case .acked:     return 9
        case .confirmed: return 10
        }
    }
    /// Rungs a coalesce-claim writes (.heard re-hears; .drop timeouts). They may
    /// NEVER demote a dot that already earned a higher rung — see move().
    static let fadingKinds: Set<DotKind> = [.heard, .drop]

    /// The three skip styles the oldest-collapse rule governs (web
    /// DOT_SKIPPED / DOT_CONGESTED / DOT_SKIP_OTHER).
    var isSkipStyle: Bool { self == .covered || self == .congested || self == .skipOther }
    /// Fading rungs also first out on cap overflow (server holds the facts).
    static let promotableKinds: Set<DotKind> = [.pending, .acked]
}

struct SessionDot: Identifiable, Equatable {
    /// ForEach key that survives lifecycle transitions (pending→acked→
    /// confirmed, moved): pktId when known, else quantized cell+kind. This
    /// makes a rung change a content diff on ONE annotation instead of
    /// remove-all/add-all — the "dots+" blink (diagnostic 2026-11-23).
    /// NOTE: uses the struct's own lat/lon fields, 1e-4° ≈ 11 m buckets.
    var dotId: String {
        pktId.map { "p\($0)" } ?? "c\(Int(lat * 1e4))_x\(Int(lon * 1e4))_\(kind.hex)"
    }
    let lat: Double
    let lon: Double
    var kind: DotKind
    let ts: Int64
    let id: Int
    var pktId: Int?
    /// Observer-tier popup detail (web parity): WHO the recon node observed,
    /// WHICH node relayed the ping, and hops — attached from grid
    /// obs_promotions by pkt id; rendered by the dot popup.
    var obsActor: UInt32?
    var obsRelay: UInt32?
    var obsHops: Int?

    /// How many skip decisions this dot stands for (Gregory's oldest-collapse
    /// rule, 2026-11-25 — core SessionDot.skipCount parity): the survivor of a
    /// cell+kind collapse carries the folded claims. Popup/label only.
    var skipCount: Int = 1

    var coordinate: CLLocationCoordinate2D { .init(latitude: lat, longitude: lon) }
}

/// Popup detail for observer-tier promotion (core ObsPromotion parity).
struct ObsPromotion {
    let actor: UInt32?
    let relay: UInt32?
    let hops: Int?
}

final class SessionDots {
    private var dots: [SessionDot] = []
    private var nextId = 1
    private let cap: Int

    init(cap: Int = 5000) { self.cap = cap }

    /// Session retention: load dots persisted by a previous process. nextId
    /// continues past the highest restored id so fresh ids never collide.
    func restore(_ items: [SessionDot]) {
        dots = Array(items.suffix(cap))
        nextId = (dots.map(\.id).max() ?? 0) + 1
    }

    @discardableResult
    /// Blink fix (diagnostic 2026-11-23): the map's repaint cost scales with
    /// ON-SCREEN dots; ~600 restored purple/drop crumbs made every annotation
    /// diff heavy, and a quiet-but-hearing home re-heard a few times a minute.
    /// Age out transient rungs (purple Intercept, red Drop) past the window —
    /// .heard/.drop wire reports are already POSTED at creation time, so the
    /// SERVER never loses a fact; this trims the local map only. Every dot that
    /// earned a HIGHER rung (acked/confirmed/obs/co-travel) is permanent.
    /// Returns count removed.
    func trimOldFading(maxAgeMs: Int64, nowMs: Int64) -> Int {
        let before = dots.count
        dots.removeAll { ($0.kind == .heard || $0.kind == .drop) && nowMs - $0.ts >= maxAgeMs }
        return before - dots.count
    }

    func add(_ lat: Double, _ lon: Double, kind: DotKind, pktId: Int? = nil) -> SessionDot {
        let d = SessionDot(lat: lat, lon: lon, kind: kind,
                           ts: Int64(Date().timeIntervalSince1970 * 1000), id: nextId, pktId: pktId)
        nextId += 1
        dots.append(d)
        // Overflow: evict fading rungs first (heard/drop — their reports are
        // already uploaded; FIFO-only eviction deleted good evidence), then FIFO.
        if dots.count > cap {
            var over = dots.count - cap
            dots.removeAll { (DotKind.fadingKinds.contains($0.kind) || DotKind.promotableKinds.contains($0.kind)) && over > 0 && { over -= 1; return true }() }
            while dots.count > cap { dots.removeFirst() }
        }
        return d
    }

    /// Gregory's oldest-collapse skip rule (2026-11-25, core addSkip parity):
    /// paint at the skip spot, then OLDER same-kind dots in the same grid cell
    /// collapse into the new one — exactly ONE survivor per cell+kind, at the
    /// NEWEST position, skipCount folded. Replaces the 30 s move-coalesce that
    /// made one pink dot trail the blue pin. cellKey = parityCell string.
    @discardableResult
    func addSkip(_ lat: Double, _ lon: Double, kind: DotKind, cellKey: String) -> SessionDot {
        let d = add(lat, lon, kind: kind)
        let doomed = dots.filter { $0.id != d.id && $0.kind == kind
            && SessionDots.cellKey($0.lat, $0.lon) == cellKey }
        if !doomed.isEmpty {
            let claims = doomed.reduce(0) { $0 + $1.skipCount }
            let ids = Set(doomed.map { $0.id })
            dots.removeAll { ids.contains($0.id) }
            if let idx = dots.firstIndex(where: { $0.id == d.id }) {
                dots[idx].skipCount += claims
            }
        }
        return d
    }

    /// Grid cell key for skip collapse — the same 300 m GridMath cell the
    /// Android core uses (x,y form; NOT the 1e-4 bucket of dotId).
    static func cellKey(_ lat: Double, _ lon: Double) -> String {
        let c = SessionDots.parityCell(lat, lon, size: 300)
        return "\(c.x),\(c.y)"
    }

    func markAcked(pktId: Int, kind: DotKind = .acked) -> SessionDot? {
        guard let idx = dots.lastIndex(where: { $0.pktId == pktId }) else { return nil }
        dots[idx].kind = kind
        return dots[idx]
    }

    /// Promote the newest pending dot (used where the SDK ack has no pkt id handy).
    func promoteLatestPending(kind: DotKind) -> SessionDot? {
        guard let idx = dots.lastIndex(where: { $0.kind == .pending }) else { return nil }
        dots[idx].kind = kind
        return dots[idx]
    }

    /// Web parity `markDotAcked`: match the ack to the SENDING dot by its ackId
    /// (our sent packet id) — first match in order, any status short of
    /// confirmed; only when the id matches nothing falls back to the most
    /// recent PENDING dot (web: "if the id didn't stick"). Never promotes past
    /// confirmed. Returns the promoted dot so the caller can file the acked
    /// flag at the dot's OWN cell (web 2026-11-01 lesson: never the live pos).
    @discardableResult
    func ack(requestId: UInt32?) -> SessionDot? {
        if let rid = requestId,
           let idx = dots.lastIndex(where: { d in
               guard let pid = d.pktId else { return false }
               return UInt32(bitPattern: Int32(pid)) == rid && d.kind != .confirmed
           }) {
            dots[idx].kind = .acked
            return dots[idx]
        }
        if let idx = dots.lastIndex(where: { $0.kind == .pending }) {
            dots[idx].kind = .acked
            return dots[idx]
        }
        return nil
    }

    /// Backfill the just-sent ping's packet id onto the newest unstamped
    /// PENDING dot (bridge.onSurveyPacketId fires right after the send; web
    /// stamps ackId at send time — same effect regardless of callback order).
    func stampLatestPending(pktId: Int) {
        if let idx = dots.lastIndex(where: { $0.kind == .pending && $0.pktId == nil }) {
            dots[idx].pktId = pktId
        }
    }

    /// Web parity `reapPendingDots`: PENDING dots older than maxAgeMs become
    /// .drop (red, "no relay") and are RETURNED so the caller can file the
    /// poll-timeout report (web postTimeoutReport). Core returns the same list
    /// shape (2026-11-12 parity). Web ties the age to ONE poll cycle + 8 s
    /// grace; stock interval 20 s → 28 s = Kotlin DEFAULT_TIMEOUT_MS; iOS's
    /// ping cadence floors at the same 20 s SmartBackoff base.
    func expirePending(nowMs: Int64, maxAgeMs: Int64 = 28_000) -> [SessionDot] {
        var expired: [SessionDot] = []
        for i in dots.indices where dots[i].kind == .pending && nowMs - dots[i].ts >= maxAgeMs {
            dots[i].kind = .drop
            expired.append(dots[i])
        }
        return expired
    }

    /// Web burst coalescence MOVES the existing dot (addAckDot/addRxDot/
    /// addSkipDot "same burst: move + bump stamp") instead of stacking.
    /// `rekindleIfNotConfirmed` re-applies a kind unless the dot already
    /// reached confirmed (web never overwrites the green).
    @discardableResult
    func move(id: Int, lat: Double, lon: Double, nowMs: Int64, rekindleIfNotConfirmed: DotKind? = nil) -> SessionDot? {
        guard let i = dots.firstIndex(where: { $0.id == id }) else { return nil }
        let d = dots[i]
        var k = (rekindleIfNotConfirmed != nil && d.kind != .confirmed) ? rekindleIfNotConfirmed! : d.kind
        // Coalesce promotion guard (blink fix 2026-11-23): a .heard/.drop claim
        // never DEMOTES a dot that already earned a higher rung.
        if DotKind.fadingKinds.contains(k), k.rank < d.kind.rank { k = d.kind }
        // 2026-11-22 (blackout hunt): a stationary GPS re-emits the SAME dot
        // every 1 s tick; re-stamping ts made the dots array != every second,
        // which re-rendered the whole map overlay. The dot's MAP position is
        // quantized to 1e-5 deg (~1.1 yd) for dedupe anyway (moveTo burst
        // guard) — keep the old value (and its ts) unless that cell or the
        // kind actually changed. 1e-5 is far finer than the 100 m tile the
        // dot paints, so this is invisible in rendering.
        let qLat = (lat * 100_000).rounded()
        let qLon = (lon * 100_000).rounded()
        if d.kind == k, abs(d.lat * 100_000 - qLat) < 0.5, abs(d.lon * 100_000 - qLon) < 0.5 {
            return d
        }
        let m = SessionDot(lat: qLat / 100_000, lon: qLon / 100_000, kind: k, ts: nowMs, id: d.id,
                           pktId: d.pktId, obsActor: d.obsActor, obsRelay: d.obsRelay, obsHops: d.obsHops)
        dots[i] = m
        return m
    }

    /// True when a coalesce `move` for this id would leave the dots array
    /// bit-identical (same quantized position + same kind) — lets callers skip
    /// publishing a no-op tick without touching the private array.
    func isImmutableMove(id: Int, lat: Double, lon: Double, rekindleIfNotConfirmed: DotKind? = nil) -> Bool {
        guard let d = dots.first(where: { $0.id == id }) else { return false }
        var k = (rekindleIfNotConfirmed != nil && d.kind != .confirmed) ? rekindleIfNotConfirmed! : d.kind
        // Coalesce promotion guard (blink fix 2026-11-23): a .heard/.drop claim
        // never DEMOTES a dot that already earned a higher rung.
        if DotKind.fadingKinds.contains(k), k.rank < d.kind.rank { k = d.kind }
        return d.kind == k && abs(d.lat * 100_000 - (lat * 100_000).rounded()) < 0.5
                          && abs(d.lon * 100_000 - (lon * 100_000).rounded()) < 0.5
    }

    /// Web addAckDot: tag the dot with its packet id ONLY when it carries none
    /// (`if (prev.properties.ackId == null) …`), so a later server_ack greens
    /// the ack-received dot too.
    @discardableResult
    func stamp(id: Int, pktId: Int) -> SessionDot? {
        guard let i = dots.firstIndex(where: { $0.id == id }) else { return nil }
        if dots[i].pktId != nil { return dots[i] }
        dots[i].pktId = pktId
        return dots[i]
    }

    /// Web parity `markDotCoTravel` (pkt-id flavor): our own dots whose packet
    /// the server flagged co-travel go pink; confirmed and already-pink dots
    /// (co-travel OR skipOther — web's one pink bucket) stay as they are.
    @discardableResult
    func promoteToCoTravel(pkts: Set<UInt32>) -> Int {
        guard !pkts.isEmpty else { return 0 }
        var n = 0
        for i in dots.indices {
            let d = dots[i]
            if d.kind == .confirmed || d.kind == .cotravel || d.kind == .skipOther { continue }
            if let pid = d.pktId, pkts.contains(UInt32(bitPattern: Int32(pid))) {
                dots[i].kind = .cotravel
                n += 1
            }
        }
        return n
    }

    /// Cell-based co-travel (web `promoteCoTravelDots`, user 2026-10-25):
    /// a co-traveling pair shares the whole route, so EVERY dot we placed
    /// inside a server-flagged co-travel cell goes pink — not just the
    /// pkt-matched one. Cells arrive pre-filtered (co_travel_dots > 0).
    @discardableResult
    func promoteToCoTravelInCells(coTravelCells cells: [(swLat: Double, swLon: Double, size: Double)]) -> Int {
        guard !cells.isEmpty else { return 0 }
        let mLat = Double.pi * 6371000.0 / 180.0
        let cosRef = cos(43.0 * Double.pi / 180.0)
        var n = 0
        for i in dots.indices {
            let d = dots[i]
            if d.kind == .confirmed || d.kind == .cotravel || d.kind == .skipOther { continue }
            let hit = cells.contains { c in
                let dLat = c.size / mLat
                let dLon = c.size / (mLat * cosRef)
                return c.swLat <= d.lat && d.lat < c.swLat + dLat &&
                       c.swLon <= d.lon && d.lon < c.swLon + dLon
            }
            if hit { dots[i].kind = .cotravel; n += 1 }
        }
        return n
    }

    /// Web parity `promoteObservedDots`: teal/yellow observer tiers by pkt
    /// sets (confirmed and already-obs dots keep their rung), then popup
    /// detail (actor/relay/hops) attached by pkt id — detail is filed even
    /// for dots that did not promote, exactly like web.
    @discardableResult
    func promoteToObserved(teal: Set<UInt32>, yellow: Set<UInt32>,
                           promotions: [UInt32: ObsPromotion]) -> Int {
        var n = 0
        for i in dots.indices {
            guard let pid = dots[i].pktId else { continue }
            let u = UInt32(bitPattern: Int32(pid))
            switch dots[i].kind {
            case .confirmed, .obsTeal, .obsYellow:
                break
            default:
                let kind: DotKind? = teal.contains(u) ? .obsTeal
                    : (yellow.contains(u) ? .obsYellow : nil)
                if let k = kind { dots[i].kind = k; n += 1 }
            }
            if let pr = promotions[u] {
                dots[i].obsActor = pr.actor ?? dots[i].obsActor
                dots[i].obsRelay = pr.relay ?? dots[i].obsRelay
                dots[i].obsHops = pr.hops ?? dots[i].obsHops
            }
        }
        return n
    }

    /// Web parity `markDotServerConfirmed` (app.js v109+): green the EXACT dot
    /// that produced a server-confirmed packet. With a pkt id we match ONLY that
    /// dot (a late confirm must never green a newer in-flight dot); with no pkt
    /// id we fall back to same-cell matching (legacy events). Already-confirmed
    /// dots are never touched. Divergence from web, deliberate: when the event
    /// carries neither pkt id nor coords web greens EVERY dot — a footgun; we
    /// do nothing instead. Never repaints a cell; dots are client truth only.
    @discardableResult
    func markServerConfirmed(pktId: UInt32?, lat: Double? = nil, lon: Double? = nil,
                             cellSize: Double = 300) -> Int {
        var n = 0
        var cell: (x: Int, y: Int)?
        if pktId == nil {
            guard let la = lat, let lo = lon else { return 0 }   // see divergence note
            cell = Self.parityCell(la, lo, size: cellSize)
        }
        for i in dots.indices {
            let d = dots[i]
            if d.kind == .confirmed { continue }
            if let pid = pktId {
                // Dot pktIds are signed Int32 (KMP); events carry unsigned — compare as u32.
                guard let dp = d.pktId, UInt32(bitPattern: Int32(dp)) == pid else { continue }
            } else if let c = cell {
                let mine = Self.parityCell(d.lat, d.lon, size: cellSize)
                guard mine.x == c.x && mine.y == c.y else { continue }
            }
            dots[i].kind = .confirmed
            n += 1
        }
        return n
    }

    /// core GridMath.latLonToCell parity — floor keys, EARTH_R 6371000, fixed ref
    /// lat 43 — client keys must equal server keys.
    static func parityCell(_ lat: Double, _ lon: Double, size: Double) -> (x: Int, y: Int) {
        let mLat = Double.pi * 6371000.0 / 180.0
        let mLon = mLat * cos(43.0 * Double.pi / 180.0)
        return (Int((lon * mLon / size).rounded(.down)), Int((lat * mLat / size).rounded(.down)))
    }

    func all() -> [SessionDot] { dots }
}

// MARK: - Live feed gates (pure web handleLiveEvent parity; unit-testable)

enum LiveGates {

    /// Web WS_URL parity (app.js config block):
    ///  - proxied (https base, e.g. funnel): same-origin path — wss://host[/base]/ws
    ///  - direct (http base): raw WS port from /api/health (WARD_WS_PORT).
    ///    No wsPort => nil; LiveFeed resolves health before dialing, so we
    ///    never hardcode a port that can collide.
    static func liveURL(_ base: String, wsPort: Int? = nil) -> String? {
        let b = base.hasSuffix("/") ? String(base.dropLast()) : base
        if b.hasPrefix("https://") { return "wss://" + b.dropFirst(8) + "/ws" }
        if b.hasPrefix("http://"), let p = wsPort, p > 0 {
            let hostPort = b.dropFirst(7).split(separator: "/").first.map(String.init) ?? ""
            let host = hostPort.split(separator: ":").first.map(String.init) ?? ""
            guard !host.isEmpty else { return nil }
            return "ws://" + host + ":" + String(p) + "/ws"
        }
        return nil
    }

    /// P6 web parity (app.js:1933): every WS dial opts into batched live-event
    /// frames with EXACTLY the web's query shape
    /// `WS_URL + (WS_URL.includes("?") ? "&" : "?") + "batch=1"`. Kept separate
    /// from liveURL so the URL-shape harness checks stay pure.
    static func withBatch(_ url: String) -> String {
        url + (url.contains("?") ? "&" : "?") + "batch=1"
    }

    /// Web's confirmation gate (see SurveyController.handleLive for the three
    /// triggers). The self-echo rule lives HERE: web's isServerRfConfirm means
    /// an app's own report echo (src=="app") never counts as trigger 1; only
    /// recon relay (trigger 2) or server_ack (trigger 3) may green a dot from
    /// non-RF events. Pure so the gating is unit-provable without the SDK.
    static func shouldConfirm(type: String, src: String, role: String?,
                              actorIsMe: Bool, listener: UInt32?, me: UInt32) -> Bool {
        guard actorIsMe, type == "heard" || type == "server_ack" else { return false }
        if src == "rf" { return true }
        if (src == "obs" || role == "recon" || role == "observer"),
           let l = listener, l != me { return true }
        return type == "server_ack" && listener != nil
    }
}

extension Color {
    init(hex: String) {
        var s = hex
        if s.hasPrefix("#") { s.removeFirst() }
        var v: UInt64 = 0
        Scanner(string: s).scanHexInt64(&v)
        let r = Double((v >> 16) & 0xFF) / 255.0
        let g = Double((v >> 8) & 0xFF) / 255.0
        let b = Double(v & 0xFF) / 255.0
        self.init(red: r, green: g, blue: b)
    }
}

// MARK: - FollowGate (mirrors core/net/FollowGate.kt; web FOLLOW_MIN_MOVE_M)
// The camera follows the phone ONLY when the fix actually moved — the 10 m
// floor is the same jitter rule as web app.js shouldEaseToMap and Android
// MapController.followTick. Haversine viaCLLocation for exactness.
enum FollowGate {
    /// Metres of real movement required to re-centre the camera (web FOLLOW_MIN_MOVE_M).
    static let MIN_MOVE_M: Double = 10.0

    /// Great-circle distance in metres (haversine, web distanceM).
    static func distanceM(camLat: Double, camLon: Double, lat: Double, lon: Double) -> Double {
        let a = CLLocation(latitude: camLat, longitude: camLon)
        let b = CLLocation(latitude: lat, longitude: lon)
        return a.distance(from: b)
    }
}

// MARK: - StatusPaletteMirror (mirrors core/net/StatusPalette.kt PALETTES)
// t_738baf47: iOS was the only platform without a colorblind palette picker.
// Web (app.js PALETTES) and Android (StatusPalette.PALETTE_NAMES) both ship the
// five sets; iOS CellPalette was a hardcoded default-only map. This mirrors the
// core maps EXACTLY (same status->hex) so all three surfaces paint identically.
// Swift-mirror convention (like FollowGate/AppSettings) rather than KMP import:
// the ios/shared framework does not wire :core, and the maps are static data.
enum StatusPaletteMirror {
    /// Ordered palette names (Android PALETTE_NAMES parity: insertion order).
    static let names: [String] = ["default", "deuteranopia", "protanopia", "tritanopia", "mono"]

    /// status -> hex (no '#'), per palette. Keys match core StatusPalette
    /// DEFAULT + the four colorblind sets. Status 4 is unused; 8/9 appear
    /// only in "default" (as in core) — a colorblind-set lookup for those
    /// falls through to the default map, then the neutral grey like core.
    /// Status 11 (STD, t_1ea568ab) is "#9db4c0" in ALL five sets (PWA
    /// PALETTES parity: STD is not palette-varying).
    static let palettes: [String: [Int: String]] = [
        "default": [
            0: "bd2130", 1: "1e7e34", 2: "fd7e14", 3: "6c757d", 5: "17a2b8",
            6: "6f42c1", 7: "20c997", 8: "0d9488", 9: "fadb14", 10: "ff69b4", 11: "9db4c0",
        ],
        "deuteranopia": [
            1: "0072b2", 5: "56b4e9", 2: "e69f00", 3: "999999",
            6: "cc79a7", 7: "009e73", 10: "ff69b4", 0: "d55e00", 11: "9db4c0",
        ],
        "protanopia": [
            1: "0072b2", 5: "56b4e9", 2: "e69f00", 3: "999999",
            6: "aa4499", 7: "44aa99", 10: "ff69b4", 0: "882255", 11: "9db4c0",
        ],
        "tritanopia": [
            1: "0072b2", 5: "66ccee", 2: "ee6677", 3: "999999",
            6: "aa3377", 7: "228833", 10: "ff69b4", 0: "ccbb44", 11: "9db4c0",
        ],
        "mono": [
            1: "111111", 5: "555555", 2: "888888", 3: "bbbbbb",
            6: "333333", 7: "666666", 10: "ff69b4", 0: "dd0000", 11: "9db4c0",
        ],
    ]

    /// Neutral fallback for an unknown status (core FALLBACK / web #6c757d).
    static let fallbackHex = "6c757d"

    static func hex(status: Int, palette: String) -> String {
        palettes[palette]?[status] ?? palettes["default"]?[status] ?? fallbackHex
    }
}
