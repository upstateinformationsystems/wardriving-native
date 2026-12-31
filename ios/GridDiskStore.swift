// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later

import Foundation
import CryptoKit
import CoreLocation

/// Disk cache for the last-known grid (t_1befd442).
///
/// Constraint (Gregory 2026-11-09): a pull from the server shouldn't be
/// strictly necessary to SHOW the last known grid state, but server truth
/// stays the only source of grid UPDATES. This store therefore only ever
/// holds a VERBATIM copy of a successful `/api/grid` response body — it never
/// synthesizes or edits rows, and every successful fetch replaces the file
/// whole.
///
/// File contract (shared with Android GridDiskStore.kt, GATES.grid-persistence.md):
///   <dir>/grid-cache-<sha256hex(serverBase)[0:16]>.json
///   {"savedTsMs": <Int64>, "serverUrl": "<base>", "grid": <verbatim array>}
///
/// Writes are atomic (tmp write + move; rename-style replace). Anything
/// missing, unreadable, unparseable or written for a different server reads
/// back as nil — a corrupt cache is treated as absent, never a crash.
///
/// ~350 KB payload => Application Support, NOT UserDefaults (iOS backups /
/// defaults are the wrong home for a rebuildable cache this large).
///
/// Pure statics taking a directory URL so unit tests can point at a temp dir;
/// production callers use `appSupportDir()`.
enum GridDiskStore {

    /// Application Support, created on demand (it may not exist on first run).
    static func appSupportDir() -> URL {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory,
                                           in: .userDomainMask).first!
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    /// Per-server cache file: grid-cache-<first 16 sha256 hex chars of the base>.json
    static func fileURL(dir: URL, serverBase: String) -> URL {
        let digest = SHA256.hash(data: Data(serverBase.utf8))
        let sha16 = digest.prefix(8).map { String(format: "%02x", $0) }.joined()
        return dir.appendingPathComponent("grid-cache-\(sha16).json")
    }

    /// Persist `raw` — the UNTOUCHED response bytes of a SUCCESSFUL
    /// `/api/grid?size=300` fetch. Returns false unless the body really is a
    /// JSON array (a bad body must never poison the cache) and the atomic
    /// write completed.
    @discardableResult
    static func save(raw: Data, serverBase: String,
                     dir: URL = appSupportDir(),
                     nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> Bool {
        guard !serverBase.isEmpty,
              let grid = try? JSONSerialization.jsonObject(with: raw),
              grid is [Any]
        else { return false }
        let wrapped: [String: Any] = ["savedTsMs": nowMs,
                                      "serverUrl": serverBase,
                                      "grid": grid]
        guard let data = try? JSONSerialization.data(withJSONObject: wrapped) else { return false }
        let target = fileURL(dir: dir, serverBase: serverBase)
        let tmp = target.appendingPathExtension("tmp")
        try? FileManager.default.removeItem(at: tmp)      // stale tmp from a killed process
        do {
            try data.write(to: tmp, options: .atomic)
            try? FileManager.default.removeItem(at: target)
            try FileManager.default.moveItem(at: tmp, to: target)  // atomic replace
            return true
        } catch {
            try? FileManager.default.removeItem(at: tmp)
            return false
        }
    }

    /// The cached verbatim array bytes + saved date for `serverBase`, or nil
    /// when the file is missing, corrupt, or belongs to a different server
    /// base (never paint another server's rows).
    static func load(serverBase: String,
                     dir: URL = appSupportDir()) -> (raw: Data, savedAt: Date)? {
        guard !serverBase.isEmpty,
              let data = try? Data(contentsOf: fileURL(dir: dir, serverBase: serverBase)),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (obj["serverUrl"] as? String) == serverBase,
              let grid = obj["grid"] as? [[String: Any]],
              let raw = try? JSONSerialization.data(withJSONObject: grid)
        else { return nil }
        let ms: Double
        if let n = obj["savedTsMs"] as? NSNumber { ms = n.doubleValue }
        else { ms = 0 }
        return (raw, Date(timeIntervalSince1970: ms / 1000.0))
    }
}

/// Disk cache for the live session's OWN overlays (Gregory 2026-11-22).
///
/// The grid cache above covers SERVER truth (rows). It does NOT cover what the
/// session itself produced — session dots and the route polyline — which lived
/// only in RAM. On Android that is safe (the foreground service keeps the
/// process alive across app switches); on iOS the system may kill the app at
/// any point while backgrounded, and every dot/route vanishes. Same contract
/// as GridDiskStore: per-server file in Application Support, atomic tmp+move
/// write, anything corrupt or from another server reads back as nil.
///
///   <dir>/session-cache-<sha256hex(serverBase)[0:16]>.json
///   { "savedTsMs": Int64, "serverUrl": "<base>",
///     "dots":  [{lat,lon,kind,ts,id,pktId?,obsActor?,obsRelay?,obsHops?}],
///     "route": [[lat,lon], ...] }
///
/// Dots restore as-is (all tiers, incl. ack state — kinds are strings).
/// Anything missing on read is skipped elementwise, never fatal.
enum SessionDiskStore {

    static func fileURL(dir: URL, serverBase: String) -> URL {
        let digest = SHA256.hash(data: Data(serverBase.utf8))
        let sha16 = digest.prefix(8).map { String(format: "%02x", $0) }.joined()
        return dir.appendingPathComponent("session-cache-\(sha16).json")
    }

    @discardableResult
    static func save(dots: [SessionDot], route: [CLLocationCoordinate2D], serverBase: String,
                     dir: URL = GridDiskStore.appSupportDir(),
                     nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> Bool {
        guard !serverBase.isEmpty else { return false }
        var dotArr: [[String: Any]] = []
        dotArr.reserveCapacity(dots.count)
        for d in dots {
            var o: [String: Any] = ["lat": d.lat, "lon": d.lon, "kind": d.kind.rawValue,
                                    "ts": d.ts, "id": d.id]
            if let p = d.pktId { o["pktId"] = p }
            if let a = d.obsActor { o["obsActor"] = a }
            if let r = d.obsRelay { o["obsRelay"] = r }
            if let h = d.obsHops { o["obsHops"] = h }
            dotArr.append(o)
        }
        let routeArr = route.map { [$0.latitude, $0.longitude] as [Double] }
        let wrapped: [String: Any] = ["savedTsMs": nowMs, "serverUrl": serverBase,
                                      "dots": dotArr, "route": routeArr]
        guard let data = try? JSONSerialization.data(withJSONObject: wrapped) else { return false }
        let target = fileURL(dir: dir, serverBase: serverBase)
        let tmp = target.appendingPathExtension("tmp")
        try? FileManager.default.removeItem(at: tmp)
        do {
            try data.write(to: tmp, options: .atomic)
            try? FileManager.default.removeItem(at: target)
            try FileManager.default.moveItem(at: tmp, to: target)
            return true
        } catch {
            try? FileManager.default.removeItem(at: tmp)
            return false
        }
    }

    static func load(serverBase: String,
                     dir: URL = GridDiskStore.appSupportDir()) -> (dots: [SessionDot], route: [CLLocationCoordinate2D], savedAt: Date)? {
        guard !serverBase.isEmpty,
              let data = try? Data(contentsOf: fileURL(dir: dir, serverBase: serverBase)),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (obj["serverUrl"] as? String) == serverBase,
              let dotArr = obj["dots"] as? [[String: Any]],
              let routeArr = obj["route"] as? [[Double]]
        else { return nil }
        var dots: [SessionDot] = []
        for o in dotArr {
            guard let lat = o["lat"] as? Double, let lon = o["lon"] as? Double,
                  let kindRaw = o["kind"] as? String, let kind = DotKind(rawValue: kindRaw),
                  let ts = (o["ts"] as? NSNumber)?.int64Value,
                  let id = (o["id"] as? NSNumber)?.intValue
            else { continue }   // one bad element never sinks the session
            dots.append(SessionDot(
                lat: lat, lon: lon, kind: kind, ts: ts, id: id,
                pktId: (o["pktId"] as? NSNumber)?.intValue,
                obsActor: (o["obsActor"] as? NSNumber).map { $0.uint32Value },
                obsRelay: (o["obsRelay"] as? NSNumber).map { $0.uint32Value },
                obsHops: (o["obsHops"] as? NSNumber)?.intValue))
        }
        let route = routeArr.filter { $0.count == 2 && $0.allSatisfy(\.isFinite) }
            .map { CLLocationCoordinate2D(latitude: $0[0], longitude: $0[1]) }
        let ms = (obj["savedTsMs"] as? NSNumber)?.doubleValue ?? 0
        return (dots, route, Date(timeIntervalSince1970: ms / 1000.0))
    }

    /// Drops the stored snapshot — the session is over (survey-off, quit, or
    /// aged past the restore window). The next open starts with fresh dots.
    static func clear(serverBase: String, dir: URL = GridDiskStore.appSupportDir()) {
        guard !serverBase.isEmpty else { return }
        try? FileManager.default.removeItem(at: fileURL(dir: dir, serverBase: serverBase))
    }
}
