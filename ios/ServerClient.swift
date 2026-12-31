// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import Foundation

/// REST client for the wardriving server — URLSession analog of Android ServerApi.
/// Endpoints match the web client exactly. Contract v1 §8: the server URL is
/// USER-CHOSEN (AppSettings.serverBase, empty until the region picker runs) —
/// no hardcoded funnel; the X-API-Key always comes from the Keychain credential
/// for serverBase (SecureStore).
actor ServerClient {
    /// Active server URL with any trailing '/' trimmed so path joins stay exact.
    var base: String {
        let b = settings.serverBase
        return b.hasSuffix("/") ? String(b.dropLast()) : b
    }

    /// GET /api/hello reply (contract v1 §8, public/no-auth).
    struct Hello: Decodable {
        let ok: Bool
        let region_code: String?
        let region_name: String?
        let lat: Double?
        let lon: Double?
        let version: String?
        let cell_size: Double?
        let grid_ref_lat: Double?
        let registration: String?

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            ok = try c.decodeIfPresent(Bool.self, forKey: .ok) ?? false
            region_code = try c.decodeIfPresent(String.self, forKey: .region_code)
            region_name = try c.decodeIfPresent(String.self, forKey: .region_name)
            lat = try c.decodeIfPresent(Double.self, forKey: .lat)
            lon = try c.decodeIfPresent(Double.self, forKey: .lon)
            version = try c.decodeIfPresent(String.self, forKey: .version)
            cell_size = try c.decodeIfPresent(Double.self, forKey: .cell_size)
            grid_ref_lat = try c.decodeIfPresent(Double.self, forKey: .grid_ref_lat)
            registration = try c.decodeIfPresent(String.self, forKey: .registration)
        }
        private enum CodingKeys: String, CodingKey {
            case ok, region_code, region_name, lat, lon, version, cell_size, grid_ref_lat, registration
        }
    }

    /// One row of the published server directory (GET /api/servers, §8).
    struct DirectoryEntry: Decodable, Identifiable, Equatable {
        let iata: String
        var name: String?
        let url: String
        var lat: Double?
        var lon: Double?
        var radius_km: Double?
        var registration: String?
        var country: String?
        var note: String?
        var id: String { url }
    }

    struct Directory: Decodable {
        let ok: Bool
        let updated: String?
        let servers: [DirectoryEntry]?

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            ok = try c.decodeIfPresent(Bool.self, forKey: .ok) ?? false
            updated = try c.decodeIfPresent(String.self, forKey: .updated)
            servers = try c.decodeIfPresent([DirectoryEntry].self, forKey: .servers)
        }
        private enum CodingKeys: String, CodingKey { case ok, updated, servers }
    }

    /// Offline / fetch-failure fallback — deliberately EMPTY: the region list
    /// is a published directory (GET /api/servers), never hardcoded region
    /// data. No hardcoded regional fallback (Gregory: region lists are data, not
    /// code). If the directory is unreachable the picker says so and the
    /// manual https field is the path in.
    static let fallbackDirectory: [DirectoryEntry] = []

    struct ObsPromoRow: Decodable, Equatable {
        let pkt_id: Int?
        let actor_node: Int?
        let relay_node: Int?
        let hops: Int?
    }

    struct GridRow: Decodable, Equatable {
        var cellKey: String { "\(cell_x),\(cell_y)" }
        /// RENDER identity (blink fix, Gregory 2026-11-23): fields that change
        /// MapKit output. `last_ts` and the raw time-decayed `opacity` are
        /// DELIBERATELY excluded — the server re-stamps them every poll (even
        /// on passive/smart modes: rows churn server-side regardless), and any
        /// raw comparison made CoverageMapView != every ~20 s poll, which tore
        /// down and rebuilt every culled MapPolygon → visible full-map blink.
        /// `visibleOpacity` clamps through the same web-parity formula the
        /// painter uses, so real fades (>~1/8 alpha step, i.e. meaningful ones)
        /// still flip identity while the continuous ±0.001/min decay does not.
        /// Data consumers (dot promotion, popups) still read `last_ts`/`opacity`
        /// off the struct — only == is narrowed; Eq-ness no longer implies
        /// "repaint needed" is impossible here: body derives style ONLY from
        /// status, cellKey, clamped opacity, coTravelOnly, and geometry below.
        static func == (l: GridRow, r: GridRow) -> Bool {
            l.cell_x == r.cell_x && l.cell_y == r.cell_y
                && l.status == r.status
                && l.visibleOpacity == r.visibleOpacity
                && l.coTravelOnly == r.coTravelOnly
                && l.sw_lat == r.sw_lat && l.sw_lon == r.sw_lon
                && l.cell_size == r.cell_size
        }
        /// What the painter actually draws for alpha (web parity):
        /// min(0.8, max(0.10, opacity)), quantized to 1/128.
        var visibleOpacity: Double { (min(0.8, max(0.10, opacity)) * 128).rounded() / 128 }
        let cell_x: Int
        let cell_y: Int
        var status: Int = 0
        var last_ts: Double = 0
        var opacity: Double = 0.10
        var sw_lat: Double?
        var sw_lon: Double?
        var cell_size: Double?
        // Dot-promotion evidence (web parity): the server echoes our sent
        // pkt ids here when it grades them co-travel or observer-confirmed.
        var co_travel_dots: Int?
        var co_travel_pkts: [Int]?
        var obs_teal_pkts: [Int]?
        var obs_yellow_pkts: [Int]?
        var obs_promotions: [ObsPromoRow]?
        // P9 web parity: REAL sample count in the cell. Co-travel is DOT
        // evidence, not coverage — a row with co-travel but no real samples
        // is skipped by the fill layer (web isCoTravelOnly, app.js:1107).
        var sample_count: Int?

        enum CodingKeys: String, CodingKey {
            case cell_x, cell_y, status, last_ts, opacity, sw_lat, sw_lon, cell_size
            case co_travel_dots, co_travel_pkts, obs_teal_pkts, obs_yellow_pkts, obs_promotions
            case sample_count
        }

        /// Web `isCoTravelOnly` verbatim (app.js:1107): zero real samples but a
        /// co-travel count → dot evidence only; must NEVER get a pink fill.
        var coTravelOnly: Bool { (sample_count ?? 0) == 0 && (co_travel_dots ?? 0) > 0 }

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            cell_x = try c.decode(Int.self, forKey: .cell_x)
            cell_y = try c.decode(Int.self, forKey: .cell_y)
            status = try c.decodeIfPresent(Int.self, forKey: .status) ?? 0
            last_ts = try c.decodeIfPresent(Double.self, forKey: .last_ts) ?? 0
            opacity = try c.decodeIfPresent(Double.self, forKey: .opacity) ?? 0.10
            sw_lat = try c.decodeIfPresent(Double.self, forKey: .sw_lat)
            sw_lon = try c.decodeIfPresent(Double.self, forKey: .sw_lon)
            cell_size = try c.decodeIfPresent(Double.self, forKey: .cell_size)
            co_travel_dots = try c.decodeIfPresent(Int.self, forKey: .co_travel_dots)
            co_travel_pkts = try c.decodeIfPresent([Int].self, forKey: .co_travel_pkts)
            obs_teal_pkts = try c.decodeIfPresent([Int].self, forKey: .obs_teal_pkts)
            obs_yellow_pkts = try c.decodeIfPresent([Int].self, forKey: .obs_yellow_pkts)
            obs_promotions = try c.decodeIfPresent([ObsPromoRow].self, forKey: .obs_promotions)
            sample_count = try c.decodeIfPresent(Int.self, forKey: .sample_count)
        }
    }

    struct Ladder: Decodable {
        let name: String?
        let order: [Int]?
        let green_set: [Int]?
    }

    struct NodeInfo: Decodable, Identifiable, Equatable {
        /// RENDER identity (blink fix, Gregory 2026-11-23): the server
        /// re-stamps `last_seen`/`age_s` on EVERY row on every fetch (they are
        /// computed from wall-clock at request time — live-proven: 225/225 rows
        /// "changed" in a 25 s A/B with zero real movement), so the derived
        /// == made pollNodesOnce assign `nodes` every 30 s, flipping
        /// CoverageMapView identity → annotation churn → blink. Compare only
        /// what the map actually draws: position, online, names.
        static func == (l: NodeInfo, r: NodeInfo) -> Bool {
            l.node_num == r.node_num && l.last_lat == r.last_lat
                && l.last_lon == r.last_lon && l.online == r.online
                && l.short_name == r.short_name && l.long_name == r.long_name
        }

        let node_num: Int64
        var short_name: String?
        var long_name: String?
        var last_lat: Double?
        var last_lon: Double?
        var online: Bool?
        var id: Int64 { node_num }
    }

    struct NoiseInfo: Decodable {
        var baseline: Double?
        var latest: Double?
        var count: Int = 0

        private enum TopKeys: String, CodingKey { case summary }
        private enum SumKeys: String, CodingKey { case baseline_dbm, latest_dbm, count }

        init(from decoder: Decoder) throws {
            let top = try decoder.container(keyedBy: TopKeys.self)
            if let s = try? top.nestedContainer(keyedBy: SumKeys.self, forKey: .summary) {
                baseline = try? s.decodeIfPresent(Double.self, forKey: .baseline_dbm)
                latest = try? s.decodeIfPresent(Double.self, forKey: .latest_dbm)
                count = (try? s.decodeIfPresent(Int.self, forKey: .count)) ?? 0
            }
        }
    }

    // ── Leaderboards (GET /api/leaderboards) ─────────────────────────────
    // The SERVER already encodes the display rule in `rows` (top-4 plus a
    // trailing 'You' row when you're outside the top 5, or top-5 with your
    // row flagged when inside). Render rows IN ORDER verbatim — never
    // re-rank, merge, or synthesize values client-side.

    struct LeaderRow: Decodable, Equatable {
        let rank: Int?          // null = unranked 'You' row
        let node: Int64?
        let name: String?
        let value: Int
        let you: Bool

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            rank = try c.decodeIfPresent(Int.self, forKey: .rank)
            node = try c.decodeIfPresent(Int64.self, forKey: .node)
            name = try c.decodeIfPresent(String.self, forKey: .name)
            value = try c.decodeIfPresent(Int.self, forKey: .value) ?? 0
            you = try c.decodeIfPresent(Bool.self, forKey: .you) ?? false
        }
        private enum CodingKeys: String, CodingKey { case rank, node, name, value, you }
    }

    struct LeaderBoard: Decodable, Equatable {
        let metric: String?
        let title: String?
        let unit: String?
        let totalParticipants: Int
        let rows: [LeaderRow]

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            metric = try c.decodeIfPresent(String.self, forKey: .metric)
            title = try c.decodeIfPresent(String.self, forKey: .title)
            unit = try c.decodeIfPresent(String.self, forKey: .unit)
            totalParticipants = try c.decodeIfPresent(Int.self, forKey: .total_participants) ?? 0
            rows = try c.decodeIfPresent([LeaderRow].self, forKey: .rows) ?? []
        }
        private enum CodingKeys: String, CodingKey { case metric, title, unit, rows, total_participants }
    }

    struct Leaderboards: Decodable, Equatable {
        let ok: Bool
        let cellSize: Int?
        let me: Int64?
        let explored: LeaderBoard?
        let confirmed: LeaderBoard?
        let recon: LeaderBoard?

        /// Fixed display order (explored → confirmed → recon); missing boards skip.
        var orderedBoards: [(key: String, board: LeaderBoard)] {
            [("explored", explored), ("confirmed", confirmed), ("recon", recon)]
                .compactMap { k, v in v.map { (k, $0) } }
        }

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            ok = try c.decodeIfPresent(Bool.self, forKey: .ok) ?? false
            cellSize = try c.decodeIfPresent(Int.self, forKey: .cell_size)
            me = try c.decodeIfPresent(Int64.self, forKey: .me)
            let b = try c.nestedContainer(keyedBy: BoardKeys.self, forKey: .boards)
            explored = try b.decodeIfPresent(LeaderBoard.self, forKey: .explored)
            confirmed = try b.decodeIfPresent(LeaderBoard.self, forKey: .confirmed)
            recon = try b.decodeIfPresent(LeaderBoard.self, forKey: .recon)
        }
        private enum CodingKeys: String, CodingKey { case ok, cell_size, me, boards }
        private enum BoardKeys: String, CodingKey { case explored, confirmed, recon }
    }

    private let settings: AppSettings
    /// Contract v1 §8: credentials are PER-SERVER — X-API-Key and client_id are
    /// always read from the Keychain entry for serverBase (computed, so a server switch
    /// takes effect on the very next request, no re-init).
    private var apiKey: String { settings.serverCredential(for: base)?.secret ?? "" }
    var clientId: String { settings.serverCredential(for: base)?.clientId ?? "" }
    private let session: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 15
        return URLSession(configuration: cfg)
    }()

    init(settings: AppSettings = AppSettings()) {
        self.settings = settings
        gridFailAfterFirst = CommandLine.arguments.contains("-wvGridFailAfterFirst")
        gridFailAll = CommandLine.arguments.contains("-wvGridFailAll")
    }

    // TEST HOOK (-wvGridFailAfterFirst): after the first successful /api/grid
    // fetch, every later fetch fails (nil) — the deterministic stand-in for
    // the 10–17 s rebuild stalls that dropped the cell layer (Gregory
    // 2026-11-09). Inert without the launch arg.
    private var gridFailAfterFirst = false
    private var gridFetchedOnceOK = false

    // TEST HOOK (-wvGridFailAll, t_1befd442): EVERY /api/grid fetch fails from
    // process start — stands in for the >15 s rebuild timeouts on a cold app.
    // Lets the XCUITest prove the cells paint from the DISK cache alone.
    private var gridFailAll = false

    var hasKey: Bool { !apiKey.isEmpty }

    /// Self-serve key for the ACTIVE server (same flow as Android: POST
    /// /api/register); the minted bundle persists in the Keychain for serverBase.
    @discardableResult
    func ensureKey() async -> Bool {
        if hasKey { return true }
        let url = base
        guard !url.isEmpty,
              let resp = try? await postRaw("/api/register", body: ["name": AppSettings.appId]),
              let obj = try? JSONSerialization.jsonObject(with: resp.0) as? [String: Any],
              let secret = obj["secret"] as? String, !secret.isEmpty else { return false }
        var cred = settings.serverCredential(for: url) ?? AppSettings.ServerCred()
        cred.clientId = obj["client_id"] as? String ?? ""
        cred.secret = secret
        settings.setServerCredential(cred, for: url)
        return true
    }

    /// GET {url}/api/hello — public handshake against an EXPLICIT url (the
    /// connect flow runs while serverBase may still be empty). https-only.
    func hello(url: String) async -> Hello? {
        var u = url
        if u.hasSuffix("/") { u = String(u.dropLast()) }
        guard u.hasPrefix("https://"), let full = URL(string: u + "/api/hello") else { return nil }
        guard let (data, resp) = try? await session.data(from: full),
              let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode),
              let h = try? JSONDecoder().decode(Hello.self, from: data)
        else { return nil }
        return h
    }

    /// POST {url}/api/register on an EXPLICIT url (pre-activation connect flow).
    /// Returns the minted bundle; regionCode is left "" for the caller to stamp
    /// from the hello response.
    func register(url: String) async -> AppSettings.ServerCred? {
        var u = url
        if u.hasSuffix("/") { u = String(u.dropLast()) }
        guard u.hasPrefix("https://"), let full = URL(string: u + "/api/register") else { return nil }
        var req = URLRequest(url: full)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        req.httpBody = try? JSONSerialization.data(withJSONObject: ["name": AppSettings.appId])
        guard let (data, resp) = try? await session.data(for: req),
              let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let secret = obj["secret"] as? String, !secret.isEmpty
        else { return nil }
        var cred = AppSettings.ServerCred()
        cred.clientId = obj["client_id"] as? String ?? ""
        cred.secret = secret
        return cred
    }

    /// GET settings.directoryUrl (public server directory). nil = unreachable /
    /// bad payload — caller falls back to `ServerClient.fallbackDirectory`.
    func fetchDirectory() async -> [DirectoryEntry]? {
        guard let full = URL(string: settings.directoryUrl) else { return nil }
        guard let (data, resp) = try? await session.data(from: full),
              let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode),
              let dir = try? JSONDecoder().decode(Directory.self, from: data), dir.ok
        else { return nil }
        return dir.servers
    }

    /// Zero-side-effect key validation (GET /api/auth/check).
    func checkKey() async -> Bool {
        guard let data = try? await get("/api/auth/check"),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { return false }
        return obj["ok"] as? Bool ?? false
    }

    /// nil = fetch FAILED (timeout, non-2xx, decode error) — callers must keep
    /// the last-known grid, never blank the map. [] = server genuinely serves
    /// zero cells. 2026-11-09 cell-drop fix: /api/grid cache-miss rebuilds run
    /// 10–17 s and blow the 15 s URLSession timeout; the old `?? []` painted
    /// that failure as an empty coverage layer, and the next poll (cache HIT)
    /// restored it — the visible drop/return cycle.
    /// Param name is the server contract `consumed_hops` (the old camelCase
    /// was silently ignored by Flask — the iOS hops filter never filtered).
    /// `raw` = the UNTOUCHED response bytes of the successful fetch — the disk
    /// cache (GridDiskStore) persists exactly what the server sent, verbatim
    /// (t_1befd442); decoding separately means a storage round-trip can never
    /// alter a row.
    /// Grid fetch result (t_4665d77a): `.rows` on 200 (delta or full),
    /// `.notModified` on a 304 ETag hit, nil on failure — a failure must
    /// never blank the map, exactly as before.
    enum GridFetch {
        case rows(rows: [GridRow], raw: Data, etag: String?)
        case notModified
    }

    /// Fetch the grid, optionally as a `?since=` delta with ETag
    /// revalidation. `sinceMs <= 0` = full poll (the periodic backstop:
    /// no since, no If-None-Match — it must re-base decay + aged-out cells).
    func fetchGrid(size: Int = 300, consumedHops: Int? = nil,
                   sinceMs: Int64 = 0, ifNoneMatch: String? = nil) async -> GridFetch? {
        if gridFailAll { return nil }
        if gridFailAfterFirst && gridFetchedOnceOK { return nil }
        let hopsQ = consumedHops.map { "&consumed_hops=\($0)" } ?? ""
        let sinceQ = sinceMs > 0 ? "&since=\(sinceMs)" : ""
        var headers: [String: String] = [:]
        if let inm = ifNoneMatch, !inm.isEmpty { headers["If-None-Match"] = inm }
        guard let (data, http) = try? await getRaw("/api/grid?size=\(size)\(hopsQ)\(sinceQ)", headers: headers) else {
            return nil
        }
        if http.statusCode == 304 { return .notModified }
        guard (200...299).contains(http.statusCode),
              let rows = try? JSONDecoder().decode([GridRow].self, from: data) else { return nil }
        gridFetchedOnceOK = true
        return .rows(rows: rows, raw: data, etag: http.value(forHTTPHeaderField: "ETag"))
    }

    func fetchLadder() async -> Ladder? {
        guard let d: Data = try? await get("/api/ladder") else { return nil }
        return try? JSONDecoder().decode(Ladder.self, from: d)
    }

    /// nil = fetch FAILED (keep the last-known nodes); [] = server has none yet.
    func fetchNodes() async -> [NodeInfo]? {
        await getArray("/api/nodes")
    }

    func fetchNoise() async -> NoiseInfo? {
        guard let d: Data = try? await get("/api/noise") else { return nil }
        return try? JSONDecoder().decode(NoiseInfo.self, from: d)
    }

    /// P35 server health pill (web parity: setInterval(checkHealth, 15000),
    /// app.js:2961 — GET /api/health; response carries ok + version + uptime_s).
    struct Health: Decodable {
        let ok: Bool
        let version: String?
        let uptime_s: Double?

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            ok = try c.decodeIfPresent(Bool.self, forKey: .ok) ?? false
            version = try c.decodeIfPresent(String.self, forKey: .version)
            uptime_s = try c.decodeIfPresent(Double.self, forKey: .uptime_s)
        }
        private enum CodingKeys: String, CodingKey { case ok, version, uptime_s }
    }

    /// GET /api/health — liveness + version for the top-bar pill. nil = unreachable.
    func fetchHealth() async -> Health? {
        guard let d: Data = try? await get("/api/health") else { return nil }
        return try? JSONDecoder().decode(Health.self, from: d)
    }

    /// GET /api/leaderboards — fetch on first drawer open + explicit Reload
    /// only (NOT on the 5 s poll loop — no hammering). `me` is the connected
    /// node num when known, else the registered client_id; nil omits it.
    func fetchLeaderboards(me: String? = nil, size: Int = 300) async -> Leaderboards? {
        var path = "/api/leaderboards?size=\(size)"
        if let me, !me.isEmpty,
           let enc = me.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) {
            path += "&me=\(enc)"
        }
        guard let d: Data = try? await get(path),
              let lb = try? JSONDecoder().decode(Leaderboards.self, from: d), lb.ok
        else { return nil }
        return lb
    }

    /// POST /api/report with queue-classification semantics (401/429/5xx retry,
    /// 400 permanent; 2xx ok=false also permanent — Android/web parity).
    func postReport(_ payload: [String: Any]) async -> (ReportSendResult, Int) {
        do {
            let (data, http) = try await postRaw("/api/report", body: payload)
            let okFlag = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["ok"] as? Bool ?? true
            if (200...299).contains(http.statusCode) && !okFlag { return (.permanent, http.statusCode) }
            return (ReportQueue.classify(status: http.statusCode, networkFailed: false), http.statusCode)
        } catch {
            return (.retry, 0)
        }
    }

    /// POST /api/dots batch ingest (dot-sync design D1). Returns the server's
    /// per-dot ack list on success (the trim frontier), nil on retryable
    /// failure (401/429/5xx/network — the spool keeps the rows untouched).
    /// Acks arrive even for 2xx ok=false? No — ok=false is permanent for
    /// reports but dots have no such flag; any 2xx with an acked list is a win.
    func postDots(session: String?, rows: [[String: Any]]) async -> [String]? {
        var body: [String: Any] = ["dots": rows]
        if let session, !session.isEmpty { body["session"] = session }
        do {
            let (data, http) = try await postRaw("/api/dots", body: body)
            guard (200...299).contains(http.statusCode),
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let acked = obj["acked"] as? [String] else { return nil }
            return acked
        } catch {
            return nil
        }
    }

    /// GUID v2 (2026-11-28, board t_db1a19b3): register guid->coords over the
    /// INTERNET path before the radio send. The mesh only ever carries
    /// `2|<guid>`; a failed registration merely leaves the guid unresolvable
    /// server-side (privacy holds regardless — no coordinate is on the RF path).
    func registerSurveyGuid(guid: String, lat: Double, lon: Double) async -> Bool {
        let acked = await postDots(session: "guid-v2", rows: [[
            "dot_id": "guid:\(guid)", "kind": "guid",
            "ts": Int(Date().timeIntervalSince1970 * 1000),
            "lat": lat, "lon": lon, "guid": guid,
        ]])
        return acked?.contains("guid:\(guid)") ?? false
    }

    // ---- transport ----

    /// Raw GET returning the response too (status / ETag inspection, t_4665d77a).
    private func getRaw(_ path: String, headers: [String: String] = [:]) async throws -> (Data, HTTPURLResponse) {
        guard let url = URL(string: base + path) else { throw URLError(.badURL) }
        var req = URLRequest(url: url)
        if !apiKey.isEmpty { req.setValue(apiKey, forHTTPHeaderField: "X-API-Key") }
        for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw URLError(.badServerResponse) }
        return (data, http)
    }

    private func get(_ path: String) async throws -> Data {
        guard let url = URL(string: base + path) else { throw URLError(.badURL) }
        var req = URLRequest(url: url)
        if !apiKey.isEmpty { req.setValue(apiKey, forHTTPHeaderField: "X-API-Key") }
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            throw URLError(.badServerResponse)
        }
        return data
    }

    private func getArray<T: Decodable>(_ path: String) async -> [T]? {
        guard let data = try? await get(path) else { return nil }
        return try? JSONDecoder().decode([T].self, from: data)
    }

    /// Status-aware POST: returns body + response so callers can classify.
    private func postRaw(_ path: String, body: [String: Any]) async throws -> (Data, HTTPURLResponse) {
        guard let url = URL(string: base + path) else { throw URLError(.badURL) }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        if !apiKey.isEmpty { req.setValue(apiKey, forHTTPHeaderField: "X-API-Key") }
        // Dots must key on OUR client id: the server stores by X-Client-Id, and
        // without the header everything lands under "anonymous" (15 Pro Max
        // first flush proved it). Other POSTs ignore this field.
        let cid = clientId
        if !cid.isEmpty { req.setValue(cid, forHTTPHeaderField: "X-Client-Id") }
        req.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw URLError(.badServerResponse) }
        return (data, http)
    }

    /// Fire-and-forget client diagnostic to /api/client-debug (2026-12-13, mirrors
    /// the PWA radio.js clientLog). The PWA already reports its BLE connect events
    /// here so a headless operator can read them from the server log; the iOS app
    /// had NO equivalent, so every native connect failure was invisible. This lets a
    /// 🧪/radio connect failure (or success) surface in the server log automatically —
    /// no on-screen reading, no console capture. Never blocks the radio path; errors
    /// are swallowed. Unauthenticated dev endpoint (rate-limited server-side).
    ///
    /// `nonisolated` so the @MainActor UI callbacks (SurveyController.onBleDebug /
    /// onConnState) can call it synchronously; the actual POST hops into the actor
    /// via the detached task's `await self.postRaw`.
    nonisolated func clientDebug(_ event: String, _ msg: String = "") {
        Task.detached(priority: .utility) { [weak self] in
            guard let self else { return }
            _ = try? await self.postRaw("/api/client-debug", body: ["event": event, "msg": msg])
        }
    }
}
