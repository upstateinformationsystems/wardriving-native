// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import SwiftUI
import MapKit
import os
import UIKit
import QuartzCore

/// Golden-angle node badge color — verbatim parity with the web client's
/// nodeBadgeColor() (app.js, user 2026-10-25): hue = n*137.508 mod 360,
/// online sat 60/light 42, offline sat 25/light 38. HSL→RGB (not HSB!).
enum NodeBadge {
    static func color(nodeNum: UInt32, online: Bool) -> Color {
        let hue = (Double(nodeNum) * 137.508).truncatingRemainder(dividingBy: 360)
        let sat = (online ? 60.0 : 25.0) / 100.0
        let lig = (online ? 42.0 : 38.0) / 100.0
        let c = (1 - abs(2 * lig - 1)) * sat
        let x = c * (1 - abs(((hue / 60).truncatingRemainder(dividingBy: 2)) - 1))
        let m = lig - c / 2
        var r = 0.0, g = 0.0, b = 0.0
        let h = hue / 60
        if h < 1 { (r, g, b) = (c, x, 0) }
        else if h < 2 { (r, g, b) = (x, c, 0) }
        else if h < 3 { (r, g, b) = (0, c, x) }
        else if h < 4 { (r, g, b) = (0, x, c) }
        else if h < 5 { (r, g, b) = (x, 0, c) }
        else { (r, g, b) = (c, 0, x) }
        return Color(red: r + m, green: g + m, blue: b + m)
    }
}

func hexColor(_ hex: String) -> Color {
    var h = hex
    if h.hasPrefix("#") { h.removeFirst() }
    let v = UInt64(h, radix: 16) ?? 0
    return Color(red: Double((v >> 16) & 0xFF) / 255.0,
                 green: Double((v >> 8) & 0xFF) / 255.0,
                 blue: Double(v & 0xFF) / 255.0)
}

/// Friendly palette labels for the iOS picker (t_738baf47). Android shows the
/// raw StatusPalette names; iOS gets human-readable ones. Unknown → the raw name.
func paletteLabel(_ name: String) -> String {
    switch name {
    case "default": return "Default"
    case "deuteranopia": return "Deuteranopia (green-blind)"
    case "protanopia": return "Protanopia (red-blind)"
    case "tritanopia": return "Tritanopia (blue-blind)"
    case "mono": return "Mono (grayscale)"
    default: return name
    }
}

/// App build version (CFBundleShortVersionString = MARKETING_VERSION). Empty
/// string when Info.plist is unavailable (unit-test hosts).
let appVersionString: String =
    (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? ""

#if DEBUG
/// t_bc772dc3: DrawerPerfProbe — DEBUG-only instrumentation for drawer-open
/// latency. No behavior change: it only observes. The open window runs from
/// the gesture commit in `endDrag` (begin) to the first CADisplayLink tick
/// observed AFTER the expanded branch has been evaluated (first rendered
/// frame — an observed vsync, not a main-queue proxy). One grep-able line
/// per open, e.g.:
///
///   DRAWER_PERF firstFrameMs=123.4 parentBodyEvals=3 drawerBodyEvals=1
///           leaderboardMs=pending build=1.6.30 timedOut=0
///
/// `parentBodyEvals` counts ContentView.body evaluations during the window;
/// `drawerBodyEvals` counts body evaluations while `expanded == true` (the
/// expanded branch executes on each such evaluation). The matching
/// os_signpost interval ("DrawerOpen") is the Instruments view of the same
/// span. Samples are also appended to Documents/drawer-open-samples.jsonl so
/// they survive the phone locking (pull with `devicectl device copy from`).
/// Disable with the `-drawerPerfProbeOff` launch argument (or
/// `DrawerPerfProbe.enabled = false`); release builds compile this out.
enum DrawerPerfProbe {
    static var enabled: Bool = !ProcessInfo.processInfo.arguments
        .contains("-drawerPerfProbeOff")

    private static let lock = NSLock()
    private static let signpostLog = OSLog(subsystem: "org.wardriving.ios",
                                           category: "drawerOpen")
    private static var pending = false
    private static var startTime: CFAbsoluteTime = 0
    private static var expandedSeen = false
    private static var parentBodyEvals = 0
    private static var drawerBodyEvals = 0
    private static var leaderboardStart: CFAbsoluteTime?
    private static var leaderboardMs: Double?
    private static var leaderboardState = "none"   // none | fetch | cached | skip-uncached
    private static var windowSurveyOn = false
    private static var windowReduceTransparency: Bool?
    private static var pollEvents = 0
    private static var pollDeferredEvents = 0
    // t_235e4641: session-lifetime deferral counter. Unlike pollDeferredEvents
    // (reset per open window in beginOpen), this is monotonic for the whole
    // process — a poll deferred during a drawer HOLD (after the window closed)
    // is invisible to the window counter, so every sample also reports the
    // cumulative count; deltas between consecutive samples = deferrals since
    // the last open.
    private static var sessionPollDeferred = 0
    // t_6cc3ae1c (a): sub-phase timestamps inside the open window. The
    // 943 ms cold-open sample had clean single-eval tags, so the cost was
    // outside drawer-body evals — these split the opaque total into
    // commit->first-expanded-eval, eval->first-frame, Map body builds, and
    // the idle gap since the previous open (the ~50 s idle signature).
    private static var firstExpandedEvalAt: CFAbsoluteTime?
    private static var firstDisplayLinkAt: CFAbsoluteTime?
    private static var mapBuildCount = 0
    private static var mapBuildFirstMs: Double?
    private static var mapBuildMaxMs: Double?
    private static var lastBeginTime: CFAbsoluteTime?
    private static var windowIdleGapMs: Double?
    private static var driver: DrawerPerfProbeDriver?
    private static var displayLink: CADisplayLink?
    private static var timeoutWork: DispatchWorkItem?

    /// Gesture commit that will open the drawer. Arms the display link and
    /// opens the signpost interval; the window closes on the first observed
    /// frame after the expanded branch evaluates (see displayLinkTick).
    static func beginOpen(surveyOn: Bool) {
        guard enabled else { return }
        lock.lock()
        guard !pending else { lock.unlock(); return }
        pending = true
        startTime = CFAbsoluteTimeGetCurrent()
        expandedSeen = false
        parentBodyEvals = 0
        drawerBodyEvals = 0
        leaderboardStart = nil
        leaderboardMs = nil
        leaderboardState = "none"
        windowSurveyOn = surveyOn
        windowReduceTransparency = nil
        pollEvents = 0
        pollDeferredEvents = 0
        firstExpandedEvalAt = nil
        firstDisplayLinkAt = nil
        mapBuildCount = 0
        mapBuildFirstMs = nil
        mapBuildMaxMs = nil
        windowIdleGapMs = lastBeginTime.map { (startTime - $0) * 1000 }
        lastBeginTime = startTime
        lock.unlock()
        os_signpost(.begin, log: signpostLog, name: "DrawerOpen", "drawer-open-begin")
        let d = DrawerPerfProbeDriver()
        driver = d
        let link = CADisplayLink(target: d, selector: #selector(DrawerPerfProbeDriver.tick))
        link.add(to: .main, forMode: .common)
        displayLink = link
        let work = DispatchWorkItem {
            // Never hang: if no frame is observed (e.g. the app was
            // backgrounded mid-open), emit what we have, flagged.
            DrawerPerfProbe.finish(timedOut: true)
        }
        timeoutWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.0, execute: work)
    }

    /// Called from the top of ContentView.body on every evaluation while
    /// DEBUG. `expanded` is the state as evaluated in that pass.
    static func noteContentViewBodyEval(expanded: Bool, reduceTransparency: Bool) {
        guard enabled else { return }
        lock.lock()
        guard pending else { lock.unlock(); return }
        parentBodyEvals += 1
        if windowReduceTransparency == nil { windowReduceTransparency = reduceTransparency }
        if expanded {
            drawerBodyEvals += 1
            expandedSeen = true
            if firstExpandedEvalAt == nil { firstExpandedEvalAt = CFAbsoluteTimeGetCurrent() }
        }
        lock.unlock()
    }

    /// t_6ef7b2ed: a tickOnce / pollGridOnce call landed inside the open
    /// window — the polling-overlap signal (counted, not timed).
    static func notePollEvent() {
        guard enabled else { return }
        lock.lock()
        if pending { pollEvents += 1 }
        lock.unlock()
    }

    /// t_6cc3ae1c (b): a grid/node poll attempt was deferred because the
    /// drawer was expanded. Counted during the open window so a sample can
    /// show "polls were held" vs "polls ran mid-open" (pollEvents).
    /// t_235e4641: the session counter increments regardless of `pending` —
    /// deferrals during a hold happen after the window closed and were
    /// structurally invisible to the window-only counter.
    static func notePollDeferred() {
        guard enabled else { return }
        lock.lock()
        sessionPollDeferred += 1
        if pending { pollDeferredEvents += 1 }
        lock.unlock()
    }

    /// t_6cc3ae1c (a): one CoverageMapView body construction inside the open
    /// window — the map re-composition candidate for the cold-open cost.
    static func noteMapBuild(ms: Double) {
        guard enabled else { return }
        lock.lock()
        if pending {
            mapBuildCount += 1
            if mapBuildFirstMs == nil { mapBuildFirstMs = ms }
            mapBuildMaxMs = max(mapBuildMaxMs ?? 0, ms)
        }
        lock.unlock()
    }
    /// Called from maybeLoadLeaderboard (drawer-open path only). Records the
    /// fetch start; the matching end is logged by refreshLeaderboard.
    static func noteLeaderboardStart() {
        guard enabled else { return }
        lock.lock()
        leaderboardStart = CFAbsoluteTimeGetCurrent()
        leaderboardState = "fetch"
        lock.unlock()
        NSLog("DRAWER_LEADERBOARD_START")
    }

    /// maybeLoadLeaderboard returned early (already loaded / in flight).
    static func noteLeaderboardSkipped(cached: Bool) {
        guard enabled else { return }
        lock.lock()
        if pending { leaderboardState = cached ? "cached" : "skip-uncached" }
        lock.unlock()
        NSLog("DRAWER_LEADERBOARD_SKIP cached=%@", cached ? "1" : "0")
    }

    /// Called by refreshLeaderboard after the fetch await. Ignored when no
    /// start was recorded (e.g. a Reload-button fetch, not a drawer open).
    static func noteLeaderboardEnd(fetchMs: Double) {
        guard enabled else { return }
        lock.lock()
        guard leaderboardStart != nil else { lock.unlock(); return }
        leaderboardMs = fetchMs
        lock.unlock()
        NSLog("DRAWER_LEADERBOARD_END ms=%.1f", fetchMs)
    }

    fileprivate static func displayLinkTick() {
        lock.lock()
        if firstDisplayLinkAt == nil { firstDisplayLinkAt = CFAbsoluteTimeGetCurrent() }
        let ready = pending && expandedSeen
        lock.unlock()
        if ready { finish(timedOut: false) }
    }

    private static func finish(timedOut: Bool) {
        lock.lock()
        guard pending else { lock.unlock(); return }
        pending = false
        let ms = (CFAbsoluteTimeGetCurrent() - startTime) * 1000
        let p = parentBodyEvals
        let d = drawerBodyEvals
        let lbStart = leaderboardStart
        let lb = leaderboardMs
        let lbState = leaderboardState
        let surveyOn = windowSurveyOn
        let rt = windowReduceTransparency
        let polls = pollEvents
        let deferred = pollDeferredEvents
        let sessionDeferred = sessionPollDeferred
        let firstExpanded = firstExpandedEvalAt
        let firstLink = firstDisplayLinkAt
        let mapCount = mapBuildCount
        let mapFirst = mapBuildFirstMs
        let mapMax = mapBuildMaxMs
        let idleGap = windowIdleGapMs
        lock.unlock()
        displayLink?.invalidate()
        displayLink = nil
        driver = nil
        timeoutWork?.cancel()
        timeoutWork = nil
        os_signpost(.end, log: signpostLog, name: "DrawerOpen", "drawer-open-end")
        let lbText: String
        if let lb { lbText = String(format: "%.1f", lb) }
        else if lbStart != nil { lbText = "pending" }
        else { lbText = "none" }
        NSLog("DRAWER_PERF firstFrameMs=%.1f parentBodyEvals=%d drawerBodyEvals=%d leaderboardMs=%@ build=%@ timedOut=%d",
              ms, p, d, lbText, appVersionString, timedOut ? 1 : 0)
        // t_6cc3ae1c (a): sub-phase split of the opaque total. preExpanded =
        // commit -> first expanded-branch body eval (main-thread / wake cost
        // before the drawer content exists); evalToFrame = that eval ->
        // first observed vsync frame (layout + MapKit re-composition +
        // spring first frame); mapBuild* = CoverageMapView body builds
        // inside the window. -1 = not observed (e.g. timed out).
        let preExpandedMs: Double = firstExpanded.map { ($0 - startTime) * 1000 } ?? -1
        let evalToFrameMs: Double = firstExpanded.map {
            (CFAbsoluteTimeGetCurrent() - $0) * 1000
        } ?? -1
        let firstLinkMs: Double = firstLink.map { ($0 - startTime) * 1000 } ?? -1
        var sample: [String: Any] = [
            "ms": ms, "build": appVersionString,
            "parentBodyEvals": p, "drawerBodyEvals": d,
            "surveyOn": surveyOn,
            "reduceTransparency": rt ?? false,
            "pollEvents": polls,
            "pollDeferredEvents": deferred,
            "sessionPollDeferred": sessionDeferred,
            "preExpandedMs": preExpandedMs,
            "evalToFrameMs": evalToFrameMs,
            "firstDisplayLinkMs": firstLinkMs,
            "mapBuildCount": mapCount,
            "mapBuildMaxMs": mapMax ?? -1,
            "idleGapMs": idleGap ?? -1,
            "leaderboardState": (lbState == "fetch" && lb == nil) ? "pending" : lbState,
            "timedOut": timedOut,
            "ts": ISO8601DateFormatter().string(from: Date()),
        ]
        if let mapFirst { sample["mapBuildFirstMs"] = mapFirst }
        if let lb { sample["leaderboardMs"] = lb }
        if let data = try? JSONSerialization.data(withJSONObject: sample),
           let line = String(data: data, encoding: .utf8),
           let url = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)
               .first?.appendingPathComponent("drawer-open-samples.jsonl") {
            let existing = (try? String(contentsOf: url)) ?? ""
            try? (existing + line + "\n").write(to: url, atomically: true, encoding: .utf8)
        }
    }
}

private final class DrawerPerfProbeDriver: NSObject {
    @objc func tick() { DrawerPerfProbe.displayLinkTick() }
}
#endif // DEBUG


/// Web-client defaultPalette verbatim (app.js line ~3131) — status -> color.
/// ONE source of truth per pixel: paint EXACTLY the served status.
/// P10: an UNKNOWN status falls back to the core/web neutral GREY #6c757d
/// (StatusPalette's "unknown" tint) — never red: a decoder/ladder drift must
/// not masquerade as DROP facts the web never paints.
/// t_738baf47: palette-aware — resolves through StatusPaletteMirror so the
/// colorblind picker (default/deuteranopia/protanopia/tritanopia/mono) paints
/// identically to web + Android. `palette` defaults to "default" so existing
/// call sites are unchanged; the map body passes the user's saved choice.
enum CellPalette {
    static let hex: [Int: String] = [
        0: "bd2130", 1: "1e7e34", 2: "fd7e14", 3: "6c757d", 5: "17a2b8",
        6: "6f42c1", 7: "20c997", 8: "0d9488", 9: "fadb14", 10: "ff69b4",
    ]
    static func color(status: Int, palette: String = "default") -> Color {
        hexColor("#" + StatusPaletteMirror.hex(status: status, palette: palette))
    }
}

/// Quantized coordinate (~1 m grid) so a still phone never re-renders the map:
/// GPS jitter below the quantum produces an equal value → SwiftUI skips the child.
struct EquatCoord: Equatable {
    let lat: Double
    let lon: Double
    init?(_ c: CLLocationCoordinate2D?) {
        guard let c else { return nil }
        lat = (c.latitude * 100000).rounded() / 100000
        lon = (c.longitude * 100000).rounded() / 100000
    }
}

/// The full-bleed map (user 2026-10-31: "make the bulk of the app the map").
/// Input is pure value types: while rows/nodes/dots/me are unchanged, SwiftUI
/// does not re-run this body at all — the basemap never reloads and overlays
/// never rebuild. Overlays use stable identity so MapKit diffs, not tears down.
struct CoverageMapView: View {
    let rows: [ServerClient.GridRow]
    let nodes: [ServerClient.NodeInfo]
    let dots: [SessionDot]
    /// P34 web-parity session route positions (SurveyController.routePoints).
    let route: [CLLocationCoordinate2D]
    let me: EquatCoord?
    /// t_738baf47: active colorblind palette name (default/deuteranopia/…).
    /// Included in Equatable == so switching the palette re-renders the cells.
    var paletteName: String = "default"
    /// Node-badge visibility (t_19bde4e2). Included in Equatable == so the
    /// drawer toggle re-renders the map content (annotations torn down, not
    /// merely faded).
    var showNodes: Bool = true
    @Binding var camera: MapCameraPosition
    /// Parent's live camera region (for viewport culling). Defaulted so the
    /// memberwise init stays valid; ContentView always supplies it. Used ONLY to
    /// skip MapPolygons/Annotations whose coordinate is off-screen — the A14
    /// felt the ~1,000-cell full overlay as pan/zoom lag (2026-11-23 report).
    var liveCamera: MKCoordinateRegion? = nil
    /// Live camera report (retention): fires when camera changes settle —
    /// user pan/zoom AND programmatic moves. Closure identity is excluded from
    /// Equatable == on purpose (same rule as the camera binding / onDotTap).
    var onCameraChange: (MKCoordinateRegion) -> Void = { _ in }
    /// P8: tapping a session dot opens its popup detail (observer tier etc.).
    var onDotTap: (SessionDot) -> Void = { _ in }
    /// t_cfc9547e: tapping a count-badge cluster that cannot split (exact-
    /// coordinate stack, or at max zoom) opens the member list. Splittable
    /// clusters zoom in instead (handleClusterTap). Excluded from Equatable
    /// ==, same rule as onDotTap.
    var onClusterTap: ([NodeClusterPoint]) -> Void = { _ in }

    /// Visible viewport in MKMapRect space for culling. Manual SW/NE conversion
    /// (no MKMapRect(MKCoordinateRegion) initializer exists). nil → world (no cull).
    private var cullRect: MKMapRect {
        guard let cam = liveCamera else { return .world }
        let sw = MKMapPoint(CLLocationCoordinate2D(
            latitude: cam.center.latitude - cam.span.latitudeDelta / 2,
            longitude: cam.center.longitude - cam.span.longitudeDelta / 2))
        let ne = MKMapPoint(CLLocationCoordinate2D(
            latitude: cam.center.latitude + cam.span.latitudeDelta / 2,
            longitude: cam.center.longitude + cam.span.longitudeDelta / 2))
        let r = MKMapRect(x: min(sw.x, ne.x), y: min(sw.y, ne.y),
                          width: abs(ne.x - sw.x), height: abs(ne.y - sw.y))
        return r.insetBy(dx: -r.width * 0.1, dy: -r.height * 0.1)  // 10% margin
    }
    private func inView(_ c: CLLocationCoordinate2D) -> Bool { cullRect.contains(MKMapPoint(c)) }

    var body: some View {
        // t_19bde4e2 measurement: time the Map content-builder construction
        // (all Annotation/MapPolygon views are built eagerly here). Logged
        // only when showNodes flips, so an on/off A/B pair can be compared
        // without poll-churn spam. Body-construction cost, not GPU raster.
        // t_cfc9547e node summarization (count): cluster the visible,
        // positioned nodes client-side (NodeClustering: 50 px radius,
        // minPoints 10, maxZoom 20, exact-coordinate stacking always) BEFORE
        // the ForEach — one Annotation per group instead of one per node.
        // Recomputed on every body evaluation, so a camera settle (liveCamera
        // → Equatable flip) re-clusters at the new zoom; showNodes off → none.
        let nodeGroups: [NodeClusterGroup] = {
            guard showNodes else { return [] }
            let positioned: [NodeClusterPoint] = nodes.compactMap { n in
                guard let la = n.last_lat, let lo = n.last_lon else { return nil }
                let c = CLLocationCoordinate2D(latitude: la, longitude: lo)
                return inView(c) ? NodeClusterPoint(id: n.id, latitude: la, longitude: lo) : nil
            }
            let zoom = liveCamera.map { NodeClustering.zoom(forLatitudeDelta: $0.span.latitudeDelta, viewportWidth: UIScreen.main.bounds.width) }
                ?? NodeClustering.clusterMaxZoom
            return NodeClustering.clusters(points: positioned, zoom: zoom)
        }()
        let nodeById: [Int64: ServerClient.NodeInfo] =
            Dictionary(uniqueKeysWithValues: nodes.map { ($0.id, $0) })
        let t0 = DispatchTime.now()
        let mapView = Map(position: $camera, interactionModes: [.pan, .zoom]) {
            ForEach(rows, id: \.cellKey) { r in
                if r.coTravelOnly {
                    // P9 web parity (isCoTravelOnly, app.js:1107-1137): a
                    // co-travel-only row is DOT evidence, not coverage — the
                    // fill layer SKIPS it; only a small pink marker paints.
                    if let center = cellCenter(r), inView(center) {
                        Annotation("", coordinate: center) {
                            Circle()
                                .fill(hexColor("#ff69b4"))
                                .frame(width: 8, height: 8)
                                .overlay(Circle().stroke(.white.opacity(0.7), lineWidth: 1))
                        }
                    }
                } else if let coords = polygonCoords(r), inView(coords[0]) {
                    // Viewport culling (iPhone 12 perf): only cells whose SW
                    // corner is inside the current view build a MapPolygon.
                    // MapKit keeps a render host per overlay, so ~1,000 cells
                    // each frame saturated the A14; culling to the visible
                    // subset (dozens–hundreds) removes that. A pan settles via
                    // onMapCameraChange → liveCamera updates → this view's
                    // Equatable flips → the culled set rebuilds (MapKit diffs
                    // stable cellKey ids, doesn't tear down the map).
                    let c = CellPalette.color(status: r.status, palette: paletteName)
                    MapPolygon(coordinates: coords)
                        .foregroundStyle(c.opacity(min(0.8, max(0.10, r.opacity))))  // web parity: min(0.8, coalesce(opacity, 0.10))
                        .stroke(c.opacity(min(max(r.opacity + 0.2, 0.3), 0.8)), lineWidth: 0.5)
                }
            }
            // P34 web parity (app.js refreshSessionPath, client-path line-color
            // #3b82f6): the session's driven track as a polyline UNDER the dots,
            // built from the session's OWN GPS-locked positions only.
            if route.count >= 2 {
                MapPolyline(coordinates: route)
                    .stroke(Color(hex: "#3b82f6"), style: StrokeStyle(lineWidth: 3, dash: [8, 5]))
            }
            // Node badges (t_19bde4e2): CONTENT-level gate — when hidden, no
            // node Annotation is emitted at all (real MapKit overlay teardown;
            // not opacity). if/if-else is legal in MapContentBuilder; the
            // server poll keeps updating `nodes` regardless.
            if showNodes {
            ForEach(nodeGroups, id: \.members.first!.id) { group in
                if group.isSingle, let n = nodeById[group.members[0].id] {
                    let coord = CLLocationCoordinate2D(latitude: group.centerLatitude,
                                                       longitude: group.centerLongitude)
                    let online = n.online ?? false
                    // P12 web parity (app.js:1827): short_name → first word of
                    // long_name → last-4 lowercase hex of the node number. NEVER
                    // a bare "?" badge. (Chain now lives in
                    // NodeClustering.displayLabel, shared with the cluster
                    // member list so both renderings agree.)
                    let label = NodeClustering.displayLabel(shortName: n.short_name,
                                                            longName: n.long_name,
                                                            nodeNum: n.id)
                    // title MUST stay empty: MapKit renders a non-empty Annotation title
                    // as its own system-font label in ADDITION to the custom content —
                    // Gregory 2026-11-12: short names showed 2x (system label + size-9
                    // text). The dots loop below already proves `Annotation("")` draws once.
                    Annotation("", coordinate: coord) {
                        VStack(spacing: 1) {
                            // Node marker: upward triangle (Gregory 2026-12-01) —
                            // apex at top-center, no rotation applied (SwiftUI
                            // Shape is always upright; orientation worries belong
                            // to compass-arrow SF Symbols, which this is NOT).
                            // Fill/online-dim logic unchanged; side 10.4 pt keeps
                            // the visual weight of the old 9 pt square (~45 sq pt).
                            Triangle()
                                .fill(NodeBadge.color(nodeNum: UInt32(truncatingIfNeeded: n.id),
                                                     online: online))
                                .frame(width: 10.4, height: 9)
                            Text(label)
                                .font(.system(size: 9, weight: .semibold))
                                .foregroundStyle(Color(red: 0.886, green: 0.910, blue: 0.878))
                                .shadow(color: Color(red: 0.043, green: 0.059, blue: 0.051), radius: 1.5)
                        }
                        // P11 web parity (app.js:1830 `online ? 1 : 0.6`): offline
                        // node badges dim to 60% — stale nodes must recede visually.
                        .opacity(online ? 1 : 0.6)
                    }
                } else {
                    // Count badge (Meshtastic-Apple ClusterBadge look): white
                    // bold count on a 34 pt accent circle, white 2 pt stroke,
                    // subtle shadow. Tap → zoom to the expansion zoom, or the
                    // member list when the group cannot split (exact stack /
                    // max zoom). 34 pt visual, 44 pt hit shape (dot tap-target
                    // precedent, line ~514).
                    Annotation("", coordinate: CLLocationCoordinate2D(
                        latitude: group.centerLatitude, longitude: group.centerLongitude)) {
                        Circle()
                            .fill(Color.accentColor)
                            .frame(width: 34, height: 34)
                            .overlay(Text(NodeClustering.abbreviatedCount(group.count))
                                .font(.system(size: 15, weight: .bold))
                                .foregroundStyle(.white))
                            .overlay(Circle().stroke(.white, lineWidth: 2))
                            .shadow(color: .black.opacity(0.25), radius: 2, x: 0, y: 1)
                            .contentShape(Circle().inset(by: -5))
                            .onTapGesture { handleClusterTap(group) }
                    }
                }
            }   // ForEach(nodeGroups…)
            }   // if showNodes (t_19bde4e2 content gate)
            ForEach(dots, id: \.dotId) { d in
                // Stable per-dot id (blink fix 2026-11-23): SessionDot.id is a
                // fresh UUID per instance and the pending-acked-confirmed ladder
                // RE-creates the dot object — with the UUID key every lifecycle
                // or expiry pass re-hosted ALL annotations (the "dots+" blink).
                // dotId is the lifecycle-stable identity the model maintains.
                Annotation("", coordinate: d.coordinate) {
                    Circle()
                        .fill(hexColor(d.kind.hex))
                        .frame(width: 8, height: 8)
                        .overlay(Circle().stroke(.white.opacity(0.7), lineWidth: 1))
                        // P8 tap target (Gregory 2026-11-12: dot taps never landed):
                        // an 8 pt circle is 1/5 of Apple's 44 pt minimum finger target.
                        // Grow the HIT SHAPE to 44 pt centered on the dot; visuals
                        // unchanged. Sim harnesses never exercise real taps.
                        .contentShape(Circle().inset(by: -18))
                        .onTapGesture { onDotTap(d) }   // P8: popup detail on tap
                }
            }
            if let me {
                Marker("me", coordinate: CLLocationCoordinate2D(latitude: me.lat, longitude: me.lon))
                    .tint(.blue)
            }
        }
        // Retention (2026-11-22): report the settled camera up (user pan/zoom
        // AND programmatic moves) — MapCameraPosition is a struct, NOT an
        // enum: it cannot be pattern-matched, this is the supported reader.
        .onMapCameraChange(frequency: .onEnd) { ctx in
            onCameraChange(ctx.region)
        }
        logMapBuild(start: t0, clusters: nodeGroups.count)
        return mapView
    }

    /// t_cfc9547e: count-badge tap — zoom toward the group's expansion zoom
    /// (the first zoom at which the members split), or fall back to the
    /// member list when they cannot split (exact-coordinate stack, or the
    /// camera is already at clusterMaxZoom).
    private func handleClusterTap(_ group: NodeClusterGroup) {
        let zoom = liveCamera.map { NodeClustering.zoom(forLatitudeDelta: $0.span.latitudeDelta, viewportWidth: UIScreen.main.bounds.width) }
            ?? NodeClustering.clusterMaxZoom
        if let target = NodeClustering.expansionZoom(members: group.members, currentZoom: zoom),
           let cam = liveCamera {
            let factor = pow(2.0, -(target - zoom))
            camera = .region(MKCoordinateRegion(
                center: CLLocationCoordinate2D(latitude: group.centerLatitude,
                                               longitude: group.centerLongitude),
                span: MKCoordinateSpan(latitudeDelta: cam.span.latitudeDelta * factor,
                                       longitudeDelta: cam.span.longitudeDelta * factor)))
        } else {
            onClusterTap(group.members)
        }
    }

    /// t_19bde4e2: report Map body-construction cost only on a showNodes
    /// flip (first build included), so on/off pairs are comparable.
    private static var lastLoggedShowNodes: Bool? = nil
    private func logMapBuild(start: DispatchTime, clusters: Int) {
        let ms = Double(DispatchTime.now().uptimeNanoseconds - start.uptimeNanoseconds) / 1e6
        #if DEBUG
        DrawerPerfProbe.noteMapBuild(ms: ms)
        #endif
        guard Self.lastLoggedShowNodes != showNodes else { return }
        Self.lastLoggedShowNodes = showNodes
        print("[map] MAP-BUILD-MS=\(String(format: "%.1f", ms)) showNodes=\(showNodes) nodes=\(nodes.count) clusters=\(clusters) rows=\(rows.count) dots=\(dots.count)")
    }

    /// Center of a cell (SW corner + half extent) — the co-travel-only dot
    /// anchor (P9; web paints coTravelFeatures dots at the cell centre too).
    private func cellCenter(_ r: ServerClient.GridRow) -> CLLocationCoordinate2D? {
        guard let corners = polygonCoords(r) else { return nil }
        let lat = corners.map(\.latitude).reduce(0, +) / Double(corners.count)
        let lon = corners.map(\.longitude).reduce(0, +) / Double(corners.count)
        return CLLocationCoordinate2D(latitude: lat, longitude: lon)
    }

    /// Cell polygon: server-provided SW corner + size; else derive from cell keys
    /// (server-parity inverse of GridMath).
    private func polygonCoords(_ r: ServerClient.GridRow) -> [CLLocationCoordinate2D]? {
        let size = r.cell_size ?? 300
        guard let swLat = r.sw_lat, let swLon = r.sw_lon else {
            let mLat = Double.pi * 6371000.0 / 180.0
            let mLon = mLat * cos(43.0 * .pi / 180.0)
            let lat0 = Double(r.cell_y) * size / mLat
            let lon0 = Double(r.cell_x) * size / mLon
            let dLat = size / mLat
            let dLon = size / mLon
            return [
                CLLocationCoordinate2D(latitude: lat0, longitude: lon0),
                CLLocationCoordinate2D(latitude: lat0, longitude: lon0 + dLon),
                CLLocationCoordinate2D(latitude: lat0 + dLat, longitude: lon0 + dLon),
                CLLocationCoordinate2D(latitude: lat0 + dLat, longitude: lon0),
            ]
        }
        let dLat = size / (Double.pi * 6371000.0 / 180.0)
        let dLon = size / (Double.pi * 6371000.0 / 180.0 * cos(43.0 * .pi / 180.0))
        return [
            CLLocationCoordinate2D(latitude: swLat, longitude: swLon),
            CLLocationCoordinate2D(latitude: swLat, longitude: swLon + dLon),
            CLLocationCoordinate2D(latitude: swLat + dLat, longitude: swLon + dLon),
            CLLocationCoordinate2D(latitude: swLat + dLat, longitude: swLon),
        ]
    }
}

/// Render-stability identity for CoverageMapView: SwiftUI skips re-evaluating
/// the body (and re-syncing MapKit's overlay engine) when the map's own value
/// inputs are equal. Binding & tap-callback are deliberately excluded — a view
/// holding a Binding is otherwise ALWAYS re-evaluated on every parent render
/// (drawer drag frames included). CLLocationCoordinate2D is not Equatable here,
/// so the route compares elementwise at 1e-9 (≈0.1 mm).
extension CoverageMapView: Equatable {
    static func == (lhs: CoverageMapView, rhs: CoverageMapView) -> Bool {
        // liveCamera is included (quantized ~1 km / 10% zoom) so a real pan/zoom
        // flips identity and the culled overlay set rebuilds for the new viewport,
        // while sub-km jitter and tiny zoom drift do NOT churn the overlay engine.
        let camEq: Bool = {
            guard let l = lhs.liveCamera, let r = rhs.liveCamera else { return lhs.liveCamera == nil && rhs.liveCamera == nil }
            let ql = (l.center.latitude * 100).rounded(), ol = (l.center.longitude * 100).rounded()
            let qr = (r.center.latitude * 100).rounded(), or_ = (r.center.longitude * 100).rounded()
            let sl = (l.span.latitudeDelta * 10).rounded(), sl2 = (l.span.longitudeDelta * 10).rounded()
            let sr = (r.span.latitudeDelta * 10).rounded(), sr2 = (r.span.longitudeDelta * 10).rounded()
            return ql == qr && ol == or_ && sl == sr && sl2 == sr2
        }()
        // Blink driver (diagnostic-proven 2026-11-23): GPS jitter flips `me`,
        // and a quiet phone still appends ~1 route pt / 15 s (a ~15 m GPS walk)
        // — full-array identity flips on every one → the "me+/dots+" blink.
        // Compare painted content instead.
        let dotsEq = (lhs.dots.count == rhs.dots.count) && zip(lhs.dots, rhs.dots).allSatisfy { a, b in
            a.dotId == b.dotId && a.lat == b.lat && a.lon == b.lon && a.kind == b.kind
        }
        let meEq: Bool = {
            guard let l = lhs.me, let r = rhs.me else { return lhs.me == nil && rhs.me == nil }
            return abs(l.lat - r.lat) < 1e-5 && abs(l.lon - r.lon) < 1e-5   // ~1 m
        }()
        let routeEq: Bool = {
            guard lhs.route.count == rhs.route.count, !lhs.route.isEmpty else { return lhs.route.count == rhs.route.count }
            let a = lhs.route[0], b = rhs.route[0]
            let z = lhs.route.last!, y = rhs.route.last!
            return abs(a.latitude - b.latitude) < 1e-4 && abs(a.longitude - b.longitude) < 1e-4
                && abs(z.latitude - y.latitude) < 1e-4 && abs(z.longitude - y.longitude) < 1e-4
        }()
        let eq = lhs.rows == rhs.rows
            && lhs.nodes == rhs.nodes
            && dotsEq
            && meEq
            && routeEq
            && camEq
            && lhs.paletteName == rhs.paletteName   // t_738baf47: palette switch re-renders
            && lhs.showNodes == rhs.showNodes       // t_19bde4e2: hide/show re-renders
        // Blink drivers found & fixed by this trace (2026-11-23): wall-clock
        // churn (rows/nodes), WS re-sync (dots), GPS jitter (me), GPS-walk
        // route growth, and per-packet dot pile-up. Trace retired.
        return eq
    }
}

/// Map pane (drawer-perf 2026-12-23): observes MapFeed ONLY, so grid/node/dot
/// /GPS publishes re-evaluate the map subtree — never ContentView.body + the
/// drawer tree. The .equatable() guard on CoverageMapView still skips MapKit
/// overlay re-syncs while the painted inputs are unchanged. The position-fix
/// handler (auto-fit + follow-me) is hosted here as an onChange on
/// feed.position and forwarded to ContentView.applyPositionFix — body itself
/// no longer reads survey.position.
private struct MapPane: View {
    @ObservedObject var feed: MapFeed
    @Binding var camera: MapCameraPosition
    var liveCamera: MKCoordinateRegion?
    var onCameraChange: (MKCoordinateRegion) -> Void
    var onDotTap: (SessionDot) -> Void
    var onClusterTap: ([NodeClusterPoint]) -> Void
    var paletteName: String
    var showNodes: Bool
    var onPositionFix: (EquatCoord?) -> Void

    var body: some View {
        CoverageMapView(rows: feed.rows, nodes: feed.nodes, dots: feed.dots,
                        route: feed.route,
                        me: EquatCoord(feed.position),
                        paletteName: paletteName,
                        showNodes: showNodes,
                        camera: $camera,
                        liveCamera: liveCamera,
                        onCameraChange: onCameraChange,
                        onDotTap: onDotTap,
                        onClusterTap: onClusterTap)
            .equatable()
            .ignoresSafeArea(edges: .all)
            .onChange(of: EquatCoord(feed.position)) { _, new in onPositionFix(new) }
    }
}

/// "N cells" + disk-retained annotation (drawer-perf 2026-12-23): observes
/// MapFeed so the grid count refreshes without the chip's parent tree
/// re-evaluating per poll. The Texts stay standalone staticTexts (XCUITest
/// matchers: label ENDSWITH ' cells'). Inner HStack(spacing: 8) matches the
/// chip's own spacing, so the visual layout is unchanged.
private struct GridStatsChip: View {
    @ObservedObject var feed: MapFeed
    var body: some View {
        HStack(spacing: 8) {
            Text("\(feed.rows.count) cells").font(.footnote).foregroundStyle(.secondary)
            if !feed.gridRetainedTime.isEmpty {
                Text("· saved \(feed.gridRetainedTime)").font(.footnote).foregroundStyle(.tertiary)
            }
        }
    }
}

/// Chip countdown slot (drawer-perf 2026-12-23): observes PingClock — the 1 Hz
/// tick re-evaluates THIS slot, not the chip's parent tree. Conditions and
/// copy identical to the old inline slot.
private struct ChipCountdown: View {
    @ObservedObject var clock: PingClock
    @EnvironmentObject var survey: SurveyController
    var body: some View {
        if survey.surveyOn && survey.modeActive && clock.seconds > 0 {
            Text("next \(clock.seconds)s").font(.footnote.monospacedDigit())
        } else if survey.surveyOn && !survey.modeActive {
            Text("(no auto ping)").font(.footnote).foregroundStyle(.secondary)
        } else if let pause = survey.smartPauseNotice(countdownSeconds: clock.seconds) {
            Text(pause).font(.footnote).foregroundStyle(.secondary)
        }
    }
}

/// Drawer "Next in" value (drawer-perf 2026-12-23): observes PingClock so the
/// 1 Hz tick re-evaluates this row only — the drawer tree never reads the
/// countdown. Copy identical to the old inline ternary.
private struct NextPingValue: View {
    @ObservedObject var clock: PingClock
    @EnvironmentObject var survey: SurveyController
    var body: some View {
        Text(survey.modeActive
             ? (clock.seconds > 0 ? "\(clock.seconds)s"
                : (survey.smartPauseNotice(countdownSeconds: clock.seconds) ?? "—"))
             : "no auto ping")
            .monospacedDigit()
    }
}

/// Drawer "Last fix" value (drawer-perf 2026-12-23): isolates the GPS-driven
/// @Published lastFix read to this row — the drawer tree no longer re-evaluates
/// on every move (lastFix publishes only on real movement / lock flips now).
private struct LastFixValue: View {
    @EnvironmentObject var survey: SurveyController
    var body: some View { Text(survey.lastFix) }
}

struct ContentView: View {
    @EnvironmentObject var survey: SurveyController
    @Environment(\.scenePhase) private var phase
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    private let uiSettings = AppSettings()
    @State private var showPicker = false
    @State private var showServerPicker = false
    @State private var showCoverageSheet = false
    @State private var showLegend = false
    @State private var expanded = false
    /// Live finger offset while dragging the drawer (0 at rest).
    @State private var dragY: CGFloat = 0
    // Follow-my-location (Gregory 2026-11-30): when the survey's followOn
    // preference is on, precise GPS fixes ease the camera to the phone. Armed
    // → the next fix frames it (web setFollowMe(true, cells) / Android
    // armFollow parity). 10 m jitter floor mirrors web FOLLOW_MIN_MOVE_M and
    // the shared core FollowGate.
    @State private var followArmed = false
    @State private var camera: MapCameraPosition = .region(
        MKCoordinateRegion(center: CLLocationCoordinate2D(latitude: 42.886, longitude: -78.878),
                           span: MKCoordinateSpan(latitudeDelta: 0.08, longitudeDelta: 0.08)))
    /// Auto-frame once on the first real fix (Android didAutoFit parity) — then
    /// the camera is the user's alone; polls never move it.
    @State private var didAutoFit = false
    /// Latest camera seen on the binding (user pan/zoom or programmatic move);
    /// flushed to UserDefaults when the app leaves the foreground.
    @State private var liveCamera: MKCoordinateRegion? = nil
    /// t_cfc9547e: members of a count-badge cluster tapped when it cannot
    /// split (exact-coordinate stack / max zoom) — shown in a member sheet.
    @State private var clusterMembers: [ServerClient.NodeInfo]? = nil

    var body: some View {
#if DEBUG
        // t_bc772dc3: count ContentView.body evaluations during a drawer-open
        // window (DrawerPerfProbe); no-op outside an open.
        DrawerPerfProbe.noteContentViewBodyEval(expanded: expanded, reduceTransparency: reduceTransparency)
#endif
        return ZStack(alignment: .bottom) {
            // drawer-perf 2026-12-23: the map lives in MapPane, which observes
            // MapFeed ONLY — grid/node/dot/GPS publishes re-evaluate the map
            // subtree, never this body + the drawer tree. Render stability
            // (Gregory flash + drawer-lag report 2026-11-12) is preserved:
            // CoverageMapView keeps its custom == + .equatable() inside MapPane,
            // so MapKit's overlay engine is untouched until map data actually
            // changes. The position-fix onChange moved into MapPane (on
            // feed.position) → applyPositionFix; body no longer reads
            // survey.position, so GPS publishes don't re-evaluate this tree.
            MapPane(feed: survey.mapFeed,
                    camera: $camera,
                    liveCamera: liveCamera,
                    onCameraChange: { r in liveCamera = r },
                    onDotTap: { d in survey.selectedDot = d },
                    onClusterTap: { pts in
                        clusterMembers = survey.mapFeed.nodes.filter { n in
                            pts.contains { $0.id == n.id } }
                    },
                    paletteName: survey.paletteName,
                    showNodes: survey.showNodes,
                    onPositionFix: applyPositionFix)
                // TEST HOOK (-centerOn=lat,lon): ease the camera to the requested
                // coordinate so an XCUITest can frame a specific coverage cell.
                // Runs once per change; does not fight the user's pan afterwards.
                // EquatCoord wraps the non-Equatable CLLocationCoordinate2D (same
                // reason feed.position is wrapped for the map's equatable()).
                .onChange(of: EquatCoord(survey.testCameraCenter)) { _, new in
                    guard let new else { return }
                    let center = CLLocationCoordinate2D(latitude: new.lat, longitude: new.lon)
                    withAnimation(.easeInOut(duration: 0.4)) {
                        camera = .region(MKCoordinateRegion(
                            center: center,
                            span: MKCoordinateSpan(latitudeDelta: 0.01, longitudeDelta: 0.01)))
                    }
                }
                .onChange(of: survey.followOn) { _, on in
                    // Arming happens on explicit toggle-ON (web/Android parity):
                    // the next fix frames the view instead of waiting for the
                    // 10 m jitter gate to elapse.
                    if on { followArmed = true }
                }

            VStack(spacing: 0) {
                statusChip
                // Exception-only callout (Gregory 2026-11-27): NOT a resume
                // notice, NOT a pending-count ticker — it appears only when
                // sync is genuinely stalled (≥10 attempted cycles with zero
                // acks) and closes at the first acked batch. A normal backlog
                // lives silently in the drawer's Pending-sync row.
                if let stall = survey.dotsStall {
                    HStack(spacing: 6) {
                        Image(systemName: "exclamationmark.arrow.circlepath").font(.footnote)
                        Text("Dots not syncing — \(stall.count) pending for ~\(stall.minutes) min")
                            .font(.footnote.weight(.medium))
                        Spacer(minLength: 0)
                    }
                    .padding(.horizontal, 10).padding(.vertical, 6)
                    .background(.thinMaterial, in: Capsule())
                    .padding(.top, 2)
                    .transition(.opacity)
                }
                Spacer()
                drawer
            }
        }
        .sheet(isPresented: $showPicker) { picker }
        // P8 dot popup (web clientDotPopupHTML parity): tier label + observer
        // detail — WHO was observed (obsActor), WHO relayed (obsRelay) and the
        // hops, shown for the teal/yellow observer tiers.
        .sheet(item: $survey.selectedDot) { d in dotPopup(d) }
        .sheet(isPresented: Binding(
            get: { clusterMembers != nil },
            set: { if !$0 { clusterMembers = nil } })) {
            if let members = clusterMembers { clusterList(members) }
        }
        .sheet(isPresented: Binding(get: { survey.showProvisioning },
                                     set: { survey.showProvisioning = $0 })) { provisioningScreen }
        // Contract v1 §8: first run (no server chosen yet) presents the region
        // picker full-screen ONCE via an explicit flag. It must be cancellable —
        // binding presentation to serverBase.isEmpty made the cover snap back
        // after any dismiss attempt, so the only escape was killing the app
        // (Gregory, 2026-11-07). Cancel leaves the app idle ("not set" in the
        // drawer); the drawer's "Change…" row re-opens the picker.
        .fullScreenCover(isPresented: $showServerPicker) {
            ServerPickerView(previousServerBase: survey.settings.serverBase, onConnected: { base in
                survey.serverChanged(previousServerBase: base)
                showServerPicker = false
            })
        }
        .onAppear {
            if survey.settings.serverBase.isEmpty { showServerPicker = true }
            // Session retention (Gregory 2026-11-22): reopen on the camera the
            // user left, not the default region. Fixes the swap-away "map
            // forgets where I was" — iOS may kill the process in background,
            // so the camera must come from disk, not RAM.
            restoreCameraFromDisk()
        }
        .onChange(of: phase) { _, p in
            // The moment before any possible kill: flush camera + session.
            // (jetsam only ever takes suspended apps — background is the
            // guaranteed last chance to write.)
            if p != .active { saveCameraToDisk(); survey.noteAppLeavingForeground() }
            else { survey.noteAppForegrounded() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willTerminateNotification)) { _ in
            // Swipe-away / termination = the session ENDS (bounded-session
            // design 2026-11-24: graceful quit → fresh dots on next open).
            survey.noteAppTerminating()
        }
        .onReceive(survey.$btPoweredOn) { on in
            if on && survey.devices.isEmpty && showPicker { survey.beginScan() }
        }
    }

    // MARK: - top chip: at-a-glance state without opening the drawer

    /// Reopen exactly where the user left the map (survives process death —
    /// @State camera dies with the process, disk copy does not).
    private func restoreCameraFromDisk() {
        guard !didAutoFit, let c = uiSettings.cameraRegion else { return }
        camera = .region(MKCoordinateRegion(
            center: CLLocationCoordinate2D(latitude: c.lat, longitude: c.lon),
            span: MKCoordinateSpan(latitudeDelta: c.latSpan, longitudeDelta: c.lonSpan)))
        didAutoFit = true   // restored view is the user's — first fix must not steal it
    }

    private func saveCameraToDisk() {
        guard let r = liveCamera else { return }
        uiSettings.cameraRegion = AppSettings.SavedCamera(
            lat: r.center.latitude, lon: r.center.longitude,
            latSpan: r.span.latitudeDelta, lonSpan: r.span.longitudeDelta)
    }

    // smartPauseNotice moved to SurveyController.smartPauseNotice(countdownSeconds:)
    // (drawer-perf 2026-12-23): the countdown lives on the isolated PingClock
    // now, so the notice is computed inside the small countdown views
    // (ChipCountdown / NextPingValue) — the drawer tree never reads the 1 Hz
    // value and never re-evaluates because of it.

    /// Position-fix handler (drawer-perf 2026-12-23): was an inline onChange on
    /// survey.position inside body — that made body depend on the GPS publish
    /// (~1 Hz while driving, re-evaluating the whole tree including the drawer).
    /// MapPane hosts the onChange on feed.position and forwards here; behavior
    /// is IDENTICAL (auto-fit once when no saved camera, then the follow-me
    /// tick with zoom-agency + 10 m jitter-floor rules).
    private func applyPositionFix(_ new: EquatCoord?) {
        guard let new else { return }
        if !didAutoFit {
            didAutoFit = true
            // A restored session camera beats the first-fix framing:
            // the user's view is their own; the fix only proves we can
            // center when there is no previous view to return to.
            if uiSettings.cameraRegion == nil {
                let c = CLLocationCoordinate2D(latitude: new.lat, longitude: new.lon)
                withAnimation(.easeInOut(duration: 0.4)) {
                    camera = .region(MKCoordinateRegion(
                        center: c,
                        span: MKCoordinateSpan(latitudeDelta: 0.04, longitudeDelta: 0.04)))
                }
            }
        }
        // Follow-my-location tick (Gregory 2026-11-30, PWA/Android
        // parity): ONLY on the persisted preference, ONLY on a
        // PRECISE fix (web isImpreciseFix warn / Android gpsLocked),
        // with the 10 m jitter floor so a stationary phone doesn't
        // make the map pulse. Explicit taps only (rule 2026-10-25).
        guard survey.followOn, survey.gpsLocked else { return }
        let fix = CLLocationCoordinate2D(latitude: new.lat, longitude: new.lon)
        if let cam = liveCamera {
            let moved = FollowGate.distanceM(camLat: cam.center.latitude,
                                             camLon: cam.center.longitude,
                                             lat: fix.latitude, lon: fix.longitude)
            if !followArmed && moved <= FollowGate.MIN_MOVE_M { return }
        }
        followArmed = false
        // ZOOM AGENCY (Gregory 2026-12-14): follow controls ONLY the
        // center, never the zoom. liveCamera is updated by
        // .onMapCameraChange(.onEnd) which fires after user pinch-zoom
        // settles, so it reflects the user's current zoom. The follow
        // tick reads this span and re-centers, preserving the zoom.
        let span = liveCamera?.span
            ?? MKCoordinateSpan(latitudeDelta: 0.04, longitudeDelta: 0.04)
        withAnimation(.easeInOut(duration: 0.4)) {
            camera = .region(MKCoordinateRegion(center: fix, span: span))
        }
    }

    private var statusChip: some View {
        HStack(spacing: 8) {
            Circle().fill(survey.radioPhase == .ready ? .green
                         : (survey.radioPhase == .needsProvision ? .yellow : .orange)).frame(width: 8, height: 8)
            // When connected, show the radio's short ID instead of the word
            // "connected" (Gregory 2026-11-09): 4 hex chars, or 📡 until the
            // node number arrives. The green dot carries the connection state.
            Group {
                if survey.connState == "connected" {
                    Text(survey.nodeShortId ?? "📡")
                        .font(.system(.footnote, design: .monospaced).weight(.semibold))
                        .accessibilityLabel("connected" + (survey.nodeShortId.map { ", node \($0)" } ?? ""))
                } else {
                    Text(survey.connState).font(.footnote.weight(.semibold))
                }
            }
            if survey.radioPhase == .needsProvision {
                Text("needs provisioning").font(.footnote).foregroundStyle(.orange)
            }
            if survey.channelIdx >= 0 {
                Text("slot \(survey.channelIdx) ✓").font(.footnote).foregroundStyle(.secondary)
            }
            // drawer-perf 2026-12-23: countdown slot + grid stats are isolated
            // subviews (PingClock / MapFeed observers) — the chip's parent tree
            // no longer re-evaluates on the 1 Hz tick or per grid poll.
            ChipCountdown(clock: survey.pingClock)
            Spacer()
            GridStatsChip(feed: survey.mapFeed)
            // P35 server health/version pill (web checkHealth /api/health 15 s
            // poll parity): tiny top-bar chip — reachable dot + server version.
            Circle().fill(survey.serverReachable ? Color.green : Color.red)
                .frame(width: 6, height: 6)
                .accessibilityLabel(survey.serverReachable ? "server reachable" : "server unreachable")
            if !survey.serverVersion.isEmpty {
                Text("srv \(survey.serverVersion)").font(.caption2).foregroundStyle(.secondary)
            }
            // App build chip (Gregory 2026-11-28): the field question "is my
            // phone on the old version?" must be answerable from the map
            // screen without opening the drawer — a stale personal-team
            // install previously looked like a live bug (pre-a5cc3db build
            // painted skip dots in passive).
            Text("v\(appVersionString)").font(.caption2).foregroundStyle(.tertiary)
                .accessibilityLabel("app version \(appVersionString)")
        }
        .padding(.horizontal, 12).padding(.vertical, 7)
        // t_e84b99a4: opaque backing instead of .regularMaterial — a blur/vibrancy
        // surface over the live MapKit map re-composites on every frame of the
        // open spring and on every poll-driven re-evaluation of this body.
        .background(Color(.secondarySystemBackground), in: Capsule())
        .padding(.top, 6)
    }

    // MARK: - bottom drawer: all the options
    //
    // iOS bottom-sheet customary (v1.5.4 — Gregory: "opens when clicked but
    // not when swiped up"): tap OR swipe up on the grip opens; swipe down
    // closes. The sheet follows the finger while dragging, then settles by
    // distance or flick velocity. The drag lives on the persistent chrome
    // (grip + summary row) only — the expanded ScrollView keeps its own
    // scroll and is never hijacked, and horizontal intent belongs to the map.

    private var drawer: some View {
        VStack(spacing: 10) {
            // Persistent chrome = the sheet's drag surface. The grip is NOT a
            // Button: a pressed Button swallows the follow-up drag (Gregory
            // 2026-11-01: swipes did nothing on device). Tap-vs-drag is
            // decided by movement distance inside the single DragGesture.
            VStack(spacing: 8) {
                Capsule().fill(.secondary.opacity(0.5))
                    .frame(width: 44, height: 5)
                    .padding(.vertical, 10)          // ≥44px grip hit strip
                    .frame(maxWidth: .infinity)      // whole strip is grabbable
                    .contentShape(Rectangle())
                    .accessibilityIdentifier("drawerGrip")   // XCUITest handle (G14)
                    .gesture(DragGesture(minimumDistance: 0)
                        .onChanged { trackDrag($0) }
                        .onEnded { endDrag($0) })

                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(survey.lastDecision).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                        Text(survey.modeActive
                            ? (survey.smartOn ? "smart ping · auto-TX" : "auto-TX · fixed cadence")
                            : "passive — listen + forward only")
                            .font(.caption2).foregroundStyle(.tertiary)
                    }
                    Spacer()
                    // Same space, similar capsule — action + label follow the radio
                    // phase: Connect Radio / Provision / Ping. Ping never appears
                    // until the radio is connected AND provisioned (user rule).
                    if survey.connState.hasPrefix("connecting…") || survey.connState.hasPrefix("reconnecting…") {
                        // in-flight connect (incl. retries) OR mid-session auto-reconnect
                        // (t_aa416d9c): non-tappable, so taps can't spawn rival engines
                        VStack(alignment: .trailing, spacing: 6) {
                            HStack(spacing: 6) {
                                ProgressView().controlSize(.small).tint(.white)
                                Text(survey.connState.hasPrefix("reconnecting…") ? "Reconnecting…" : "Connecting…")
                                    .font(.headline)
                            }
                            .padding(.horizontal, 18).padding(.vertical, 10)
                            .background(Color.gray.opacity(0.6), in: Capsule())
                            .foregroundStyle(.white)
                            // Gregory 2026-12-13: an in-flight connect/reconnect had no
                            // stop — the 3x-retry loop (up to ~40 s) could not be
                            // interrupted. Cancel returns to idle (Connect Radio).
                            Button {
                                survey.cancelConnect()
                            } label: {
                                Label("Cancel", systemImage: "xmark.circle.fill")
                                    .font(.subheadline.weight(.medium))
                                    .padding(.horizontal, 14).padding(.vertical, 6)
                                    .background(Color.red.opacity(0.3), in: Capsule())
                                    .foregroundStyle(.white)
                            }
                            .accessibilityIdentifier("cancelConnectButton")
                            if !survey.connectHint.isEmpty {
                                // Pairing UX (t_a8f3d240): nudge during the first-time
                                // pairing window so the blank-code iOS sheet isn't a stall.
                                Text(survey.connectHint)
                                    .font(.caption2).foregroundStyle(.white.opacity(0.85))
                                    .multilineTextAlignment(.trailing).padding(.horizontal, 4)
                            }
                        }
                    } else {
                    switch survey.radioPhase {
                    case .notConnected:
                        Button { survey.beginScan(); showPicker = true } label: {
                            Label("Connect Radio", systemImage: "antenna.radiowaves.left.and.right")
                                .font(.headline)
                                .padding(.horizontal, 18).padding(.vertical, 10)
                                .background(.tint, in: Capsule())
                                .foregroundStyle(.white)
                        }
                    case .needsProvision:
                        Button { survey.showProvisioning = true } label: {
                            Label("Provision", systemImage: "checkmark.seal.fill")
                                .font(.headline)
                                .padding(.horizontal, 18).padding(.vertical, 10)
                                .background(Color.orange, in: Capsule())
                                .foregroundStyle(.white)
                        }
                    case .ready:
                        Button { survey.pingNow() } label: {
                            Label("Ping", systemImage: "paperplane.fill")
                                .font(.headline)
                                .padding(.horizontal, 18).padding(.vertical, 10)
                                .background(.tint, in: Capsule())
                                .foregroundStyle(.white)
                        }
                    }
                    }
                }

                // TX-not-attempted error banner (Gregory 2026-12-13: "if the app
                // couldn't transmit we need to throw some on-screen error"). This is
                // DISTINCT from a red Drop dot: red = "ping sent, no relay", while
                // this = "ping could NOT be sent at all" (no radio / no verified
                // channel). Must be VISIBLE, not a thin caption — prominent callout.
                // Auto-clears after ~10s (SurveyController.showTxError). Web parity:
                // app.js setRadioStatus shows "⛔ Wardriving channel missing".
                if let txErr = survey.txError {
                    HStack(spacing: 8) {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .foregroundStyle(.white)
                        Text(txErr)
                            .font(.footnote.weight(.semibold))
                            .foregroundStyle(.white)
                            .fixedSize(horizontal: false, vertical: true)
                        Spacer(minLength: 0)
                    }
                    .padding(.horizontal, 12).padding(.vertical, 8)
                    .background(Color.red.opacity(0.85), in: RoundedRectangle(cornerRadius: 10))
                    .accessibilityIdentifier("txErrorBanner")
                }
            }
            .contentShape(Rectangle())
            .simultaneousGesture(sheetDrag)

            if expanded {
                Divider()
                ScrollView {
                    VStack(alignment: .leading, spacing: 12) {
                        // Radio
                        HStack {
                            Text("Radio").font(.subheadline.weight(.semibold))
                            Spacer()
                            if survey.connState == "connected" {
                                Button("Disconnect") { survey.disconnect() }
                            }
                            Button(survey.connState == "connected" || survey.connState.hasPrefix("connecting…") || survey.connState.hasPrefix("reconnecting…")
                                 ? "Rescan" : "Scan for radios…") {
                                survey.beginScan(); showPicker = true
                            }
                            .disabled(survey.connState == "connected" || survey.connState.hasPrefix("connecting…") || survey.connState.hasPrefix("reconnecting…"))
                        }

                        // BLE debug panel (2026-12-13): on-device ground truth for the
                        // connect scan + connect phase, so a field failure is readable
                        // without console capture. Toggle reveals the live trace.
                        // HIDDEN per Gregory 2026-12-13: "I don't think it needs to be
                        // visible right now but want it easy to bring back in the code as
                        // needed." To restore: change `if false` back to
                        // `if survey.showBleDebug` below, and flip the default back to
                        // true in AppSettings.bleDebugOn (Parity.swift).
                        if false && survey.showBleDebug {
                            VStack(alignment: .leading, spacing: 2) {
                                if survey.bleDebugLines.isEmpty {
                                    Text("no connect attempt yet — tap Connect Radio")
                                        .font(.system(.caption2, design: .monospaced))
                                        .foregroundStyle(.secondary)
                                } else {
                                    ScrollView {
                                        VStack(alignment: .leading, spacing: 1) {
                                            ForEach(Array(survey.bleDebugLines.enumerated()), id: \.offset) { _, line in
                                                Text(line)
                                                    .font(.system(.caption2, design: .monospaced))
                                                    .foregroundStyle(line.contains("CONNECTED") ? .green
                                                                    : (line.contains("TIMEOUT") || line.contains("GAVE UP") || line.contains("not advertising") ? .red : .primary))
                                                    .fixedSize(horizontal: false, vertical: true)
                                            }
                                        }
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                    }
                                    .frame(maxHeight: 160)
                                }
                            }
                            .padding(8)
                            .background(Color.gray.opacity(0.12), in: RoundedRectangle(cornerRadius: 8))
                            .accessibilityIdentifier("bleDebugPanel")
                        }

                        // Survey controls
                        // Survey ALWAYS runs while the app is open (web parity); this
                        // single switch only flips transmit mode: Auto-TX (active) vs
                        // Passive (listen + forward only). Close the app to stop.
                        Toggle(isOn: Binding(get: { survey.modeActive }, set: { survey.setMode(active: $0) })) {
                            VStack(alignment: .leading) {
                                Text(survey.modeActive ? "Auto-TX (active)" : "Passive (listen only)")
                                Text("ON auto-broadcasts your position every ~20 s · OFF = passive (listen + forward what you hear). Survey runs whenever the app is open — close it to stop.")
                                    .font(.caption2).foregroundStyle(.secondary)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }
                        Toggle(isOn: Binding(get: { survey.smartOn }, set: { survey.setSmart(on: $0) })) {
                            VStack(alignment: .leading) {
                                Text("Smart ping")
                                Text("ladder backoff — ping fresh cells more, space out proven ones")
                                    .font(.caption2).foregroundStyle(.secondary)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }
                        .disabled(!survey.modeActive)
                        Toggle(isOn: Binding(get: { survey.reconOn }, set: { survey.setRecon(on: $0) })) {
                            VStack(alignment: .leading) {
                                Text("Recon — share what I hear")
                                Text("forwards foreign positions I hear to the server (ON by default) to build coverage")
                                    .font(.caption2).foregroundStyle(.secondary)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }
                        // Follow-my-location (Gregory 2026-11-30): PERSISTED
                        // user preference (PWA behavior + retained across
                        // relaunches). Only PRECISE fixes move the camera;
                        // 10 m jitter floor; explicit taps only.
                        Toggle(isOn: Binding(get: { survey.followOn }, set: { survey.setFollow(on: $0) })) {
                            VStack(alignment: .leading) {
                                Text("Follow my location")
                                Text("map tracks your position as you move (persists across launches; only precise GPS moves the view)")
                                    .font(.caption2).foregroundStyle(.secondary)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }

                        // Colorblind palette picker (t_738baf47; Android Palette
                        // button parity). Persisted; drives CellPalette paint.
                        Picker("Palette", selection: Binding(get: { survey.paletteName },
                                                             set: { survey.setPalette($0) })) {
                            ForEach(StatusPaletteMirror.names, id: \.self) { name in
                                Text(paletteLabel(name)).tag(name)
                            }
                        }
                        .accessibilityIdentifier("palettePicker")

                        // Show nodes (t_19bde4e2): hide the node badges from the
                        // map. Persisted; hiding only gates the map content —
                        // the server node poll keeps running, re-show is instant.
                        Toggle(isOn: Binding(get: { survey.showNodes }, set: { survey.setShowNodes($0) })) {
                            VStack(alignment: .leading) {
                                Text("Show nodes")
                                Text("hide the node badges from the map (persists across launches; node data keeps updating)")
                                    .font(.caption2).foregroundStyle(.secondary)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }
                        .accessibilityIdentifier("showNodesToggle")

                        // Server (contract v1 §8): active region + re-open the picker
                        // (directory list + manual https entry) any time.
                        HStack {
                            Text("Server").font(.subheadline.weight(.semibold))
                            Spacer()
                            Text(survey.serverLabel).font(.footnote).foregroundStyle(.secondary).lineLimit(1)
                            Button("Change…") { showServerPicker = true }
                        }

                        // t_3b34333e: chosen server's coverage GeoJSON link +
                        // hand-off instructions (Meshtastic-Apple imports LOCAL
                        // files only — the sheet is honest about that).
                        HStack {
                            Text("Coverage GeoJSON").font(.subheadline.weight(.semibold))
                            Spacer()
                            Button("Show…") { showCoverageSheet = true }
                                .accessibilityIdentifier("coverageGeoJSON")   // XCUITest
                        }
                        .sheet(isPresented: $showCoverageSheet) {
                            CoverageGeoJSONSheet(survey: survey)
                        }

                        // P13 legend with the web's radio-procedure wording.
                        HStack {
                            Text("Legend").font(.subheadline.weight(.semibold))
                            Spacer()
                            Button("Show…") { showLegend = true }
                                .accessibilityIdentifier("legendButton")   // XCUITest
                        }
                        .sheet(isPresented: $showLegend) { LegendSheet() }

                        // Stats
                        Grid(alignment: .leading, horizontalSpacing: 18, verticalSpacing: 4) {
                            GridRow { Text("Next in").foregroundStyle(.secondary); NextPingValue(clock: survey.pingClock) }
                            GridRow { Text("Pings acked").foregroundStyle(.secondary); Text("\(survey.pingCount)").monospacedDigit() }
                            GridRow { Text("Recon fwd").foregroundStyle(.secondary); Text("\(survey.reconCount)").monospacedDigit() }
                            GridRow { Text("Heard").foregroundStyle(.secondary); Text("\(survey.heardCount)").monospacedDigit() }
                            GridRow { Text("Queue").foregroundStyle(.secondary); Text("\(survey.queueCount)").monospacedDigit() }
                            GridRow {
                                Text("Pending sync").foregroundStyle(.secondary)
                                HStack(spacing: 6) {
                                    Text("\(survey.pendingDotsSync) dots").monospacedDigit()
                                    if survey.pendingDotsSync > 0 {
                                        Button("Flush now") { Task { await survey.flushDots() } }
                                            .buttonStyle(.borderless).font(.footnote)
                                    }
                                }
                            }
                            GridRow { Text("Last fix").foregroundStyle(.secondary); LastFixValue() }
                        }
                        .font(.footnote)

                        // Leaderboard — rows arrive in DISPLAY ORDER from the
                        // server (top-4 + trailing You row, or top-5 with your
                        // row flagged). Render verbatim: no client-side ranking,
                        // no fabricated values.
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text("Leaderboard").font(.subheadline.weight(.semibold))
                                Spacer()
                                if survey.leaderboardLoading { ProgressView().controlSize(.small) }
                                Button("Reload") { Task { await survey.refreshLeaderboard() } }
                                    .disabled(survey.leaderboardLoading)
                            }
                            if survey.leaderboardLoading && survey.leaderboard == nil {
                                Text("Loading…").font(.footnote).foregroundStyle(.secondary)
                            } else if survey.leaderboardFailed && survey.leaderboard == nil {
                                Text("Leaderboard unavailable").font(.footnote).foregroundStyle(.secondary)
                            } else if let lb = survey.leaderboard {
                                ForEach(lb.orderedBoards, id: \.key) { item in
                                    leaderboardBoard(item.board)
                                }
                            }
                        }

                        // Journal
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Journal").font(.subheadline.weight(.semibold))
                            ForEach(survey.journal.suffix(30).reversed(), id: \.self) { line in
                                Text(line).font(.system(.caption, design: .monospaced))
                            }
                        }

                        // Source offer (GPLv3 §6d designated place; Gregory 2026-12-29).
                        // Complete corresponding source (incl. the patched
                        // meshtastic-sdk fork + build scripts) free at
                        // buffalora.org/opensource + the GitHub repos.
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Source code").font(.subheadline.weight(.semibold))
                            Text("Wardriving is free software (GPL-3.0-or-later). The complete corresponding source — including all dependencies and modifications — is available at no charge to anyone who has this app: https://buffalora.org/opensource/")
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 12).padding(.bottom, 8)
                }
                .frame(maxHeight: 320)
                .transition(.opacity)
            }
        }
        .padding(.horizontal, 18).padding(.vertical, 14)
        // t_e84b99a4: opaque backing instead of .regularMaterial. The drawer
        // covers a large area of the live MapKit map; material blur over it
        // re-composites during the 0.35 s open spring and on every poll-driven
        // re-evaluation (SurveyController @Published → parent body → drawer).
        // Opaque Color(.systemBackground) removes the blur pass entirely.
        .background(Color(.systemBackground), in: RoundedRectangle(cornerRadius: 22))
        .padding(.horizontal, 8)
        .padding(.bottom, 6)
        .offset(y: dragY)
        // First drawer open of the launch fetches the boards; Reload is the
        // only other path — we never hammer /api/leaderboards on renders.
        .onChange(of: expanded) { _, open in
            // t_6cc3ae1c (b): hold grid/node polls while the drawer is
            // expanded (a poll mutating @Published state mid-open drove the
            // 3-eval 421 ms sample); the poll loops resume on close.
            survey.setDrawerExpanded(open)
            if open {
                // t_bc772dc3: DrawerPerfProbe completes on the first observed
                // frame (CADisplayLink), not here — this only kicks the fetch.
                survey.maybeLoadLeaderboard()
            }
        }
    }

    /// One board: title + 'of N' participants, then rows in SERVER order.
    /// 'you' rows render as accent 'You' (or 'You — unranked' when rank is
    /// null); value + unit right-aligned. Values are exactly as served.
    private func leaderboardBoard(_ b: ServerClient.LeaderBoard) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            HStack {
                Text(b.title ?? b.metric ?? "Board").font(.caption.weight(.semibold))
                Spacer()
                Text("of \(b.totalParticipants)").font(.caption2).foregroundStyle(.secondary)
            }
            ForEach(Array(b.rows.enumerated()), id: \.offset) { _, row in
                HStack(spacing: 8) {
                    if row.you {
                        Text(row.rank == nil ? "You — unranked" : "\(row.rank!). You")
                            .font(.footnote.weight(.bold))
                            .foregroundStyle(Color.accentColor)
                    } else {
                        Text("\(row.rank.map { "\($0). " } ?? "")\(row.name ?? "?")")
                            .font(.footnote)
                    }
                    Spacer()
                    Text("\(row.value) \(b.unit ?? "")")
                        .font(.footnote.monospacedDigit())
                        .foregroundStyle(row.you ? Color.accentColor : Color.secondary)
                }
            }
        }
    }

    /// Vertical drag on the drawer chrome: up opens, down closes. The sheet
    /// follows the finger (clamped to its own direction) and commits on
    /// distance (≥44pt) or flick velocity; anything else springs back.
    private func trackDrag(_ v: DragGesture.Value) {
        guard abs(v.translation.height) > abs(v.translation.width) else { return }
        if expanded { dragY = max(0, v.translation.height) }   // down = close
        else { dragY = min(0, v.translation.height) }           // up = open
    }

    private func endDrag(_ v: DragGesture.Value) {
        let dy = v.translation.height
        // no movement = tap on the grip -> toggle (replaces the old Button)
        if abs(dy) < 8 && abs(v.startLocation.x - v.location.x) < 8 {
            dragY = 0
            // t_235e4641: flag the drawer at gesture commit, before the
            // spring/eval — a poll due in the commit->eval gap must already
            // see drawerExpanded (the .onChange below is only a backstop).
            survey.setDrawerExpanded(!expanded)
#if DEBUG
            if !expanded { DrawerPerfProbe.beginOpen(surveyOn: survey.surveyOn) }
#endif
            withAnimation(.spring(duration: 0.35)) { expanded.toggle() }
            return
        }
        let flick = v.predictedEndTranslation.height - dy
        let commitOpen = !expanded && (dy < -44 || flick < -120)
        let commitClose = expanded && (dy > 44 || flick > 120)
        if commitOpen || commitClose {
            // t_235e4641: flag at gesture commit (open and close), before the
            // spring/eval — same commit->eval gap as the tap path.
            survey.setDrawerExpanded(commitOpen)
#if DEBUG
            if commitOpen { DrawerPerfProbe.beginOpen(surveyOn: survey.surveyOn) }
#endif
            withAnimation(.spring(duration: 0.35)) { expanded.toggle(); dragY = 0 }
        } else {
            withAnimation(.spring(duration: 0.3)) { dragY = 0 }
        }
    }

    private var sheetDrag: some Gesture {
        DragGesture(minimumDistance: 12)
            .onChanged { trackDrag($0) }
            .onEnded { endDrag($0) }
    }

    /// P8 dot popup — web clientDotPopupHTML parity (app.js:1281-1308): the
    /// tier label, then the observer detail (WHO was observed, WHO relayed the
    /// ping into the recon radio, hops), then the coordinates. Observer rows
    /// only appear on promoted teal/yellow dots (obsActor etc.).
    /// t_cfc9547e: member list for a count-badge cluster that cannot split
    /// (exact-coordinate stack / max zoom) — Meshtastic-Android
    /// ClusterMembersDialog analog. Labels use the same
    /// NodeClustering.displayLabel chain as single-node badges.
    private func clusterList(_ members: [ServerClient.NodeInfo]) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("\(members.count) nodes").font(.headline)
            ScrollView {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(members, id: \.id) { n in
                        Text(NodeClustering.displayLabel(shortName: n.short_name,
                                                        longName: n.long_name,
                                                        nodeNum: n.id))
                            .font(.footnote)
                    }
                }
            }
            Button("Done") { clusterMembers = nil }
        }
        .padding(20)
        .frame(maxWidth: .infinity, alignment: .leading)
        .presentationDetents([.height(260)])
    }

    @ViewBuilder
    private func dotPopup(_ d: SessionDot) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(d.kind.label).font(.headline)
            if let a = d.obsActor {
                Text(String(format: "observed: !%08x", a))
                    .font(.system(.footnote, design: .monospaced))
            }
            if let r = d.obsRelay {
                Text(String(format: "relayed via: !%08x", r))
                    .font(.system(.footnote, design: .monospaced))
            }
            if let h = d.obsHops {
                Text("hops: \(h)").font(.footnote).foregroundStyle(.secondary)
            }
            Text(String(format: "%.5f, %.5f", d.lat, d.lon))
                .font(.footnote).foregroundStyle(.secondary)
            Spacer(minLength: 6)
            Button("Done") { survey.selectedDot = nil }
        }
        .padding(20)
        .frame(maxWidth: .infinity, alignment: .leading)
        .presentationDetents([.height(260)])
    }

    private var picker: some View {
        VStack {
            Text("Pick a radio").font(.headline).padding()
            if survey.devices.isEmpty {
                ProgressView("Scanning…").padding()
                Button("Stop") { showPicker = false }
            } else {
                List(survey.devices) { d in
                    Button {
                        survey.connect(d); showPicker = false
                    } label: {
                        HStack {
                            VStack(alignment: .leading) {
                                Text(d.name)
                                Text(d.id.uuidString.prefix(8)).font(.caption2).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Text("\(d.rssi) dBm").foregroundStyle(.secondary)
                        }
                    }
                }
            }
        }
        .presentationDetents([.medium])
    }

    // Provisioning onboarding sheet (web parity): explains what provisioning
    // does, shows the live status, and lets the user deliberately PROCEED.
    private var provisioningScreen: some View {
        VStack(alignment: .leading, spacing: 14) {
            Label("Set up your radio for wardriving", systemImage: "antenna.radiowaves.left.and.right").font(.headline)
            Text("This radio isn't on the wardriving mesh yet. Proceeding adds a “Wardriving” secondary channel with the mesh's shared PSK, then reads it back to verify your radio accepted it — we never trust the write ack alone. Your PSK must match the mesh (Meshtastic app → Channels → PSK).")
                .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            if !survey.provisionMessage.isEmpty {
                Text(survey.provisionMessage)
                    .font(.footnote)
                    .foregroundStyle(survey.provisioningInProgress ? Color.secondary : Color.red)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 6)
            Button { survey.provisionNow() } label: {
                Label(survey.provisioningInProgress ? "Provisioning…" : "Proceed with provisioning",
                      systemImage: survey.provisioningInProgress ? "hourglass" : "checkmark.seal.fill")
                    .font(.headline).frame(maxWidth: .infinity).padding(.vertical, 12)
                    .background(Color.accentColor, in: Capsule()).foregroundStyle(.white)
            }
            .disabled(survey.connState != "connected" || survey.provisioningInProgress || survey.channelIdx >= 0)
            Button("Not now") { survey.dismissProvisioning() }.frame(maxWidth: .infinity)
        }
        .padding(20)
        .presentationDetents([.medium, .large])
    }
}

// MARK: - Server / region picker (contract v1 §8)

/// First-run + "Change server" surface: pick a region from the published
/// directory or enter an https address. A server is NEVER saved before it
/// proves itself via /api/hello (identity + grid params) and, when no stored
/// credential exists for it, mints one via /api/register — per-server
/// credentials, contract §8. On success serverBase is set, which makes the
/// parent's fullScreenCover binding (serverBase.isEmpty) dismiss on its own.
struct ServerPickerView: View {
    /// The server the user is LEAVING — passed back through
    /// onConnected so the switch can clear that server's session cache
    /// (dots must not survive a server change, Gregory 2026-12-01).
    var previousServerBase: String
    var onConnected: (String) -> Void

    private let settings = AppSettings()
    private let client = ServerClient()

    @Environment(\.dismiss) private var dismiss
    @State private var entries: [ServerClient.DirectoryEntry] = []
    @State private var customServers: [AppSettings.CustomServer] = []
    @State private var source = ""            // "directory" | "offline snapshot"
    @State private var loading = true
    @State private var busy = ""              // URL being connected, "" = idle
    @State private var adding = false         // manual-field Add in flight
    @State private var error = ""
    @State private var manual = ""
    @State private var renameTarget: AppSettings.CustomServer? = nil

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text("Wardriving is run regionally — your app talks to the server nearest you. Pick your region, or enter a server address.")
                        .font(.footnote).foregroundStyle(.secondary)
                }
                // Errors stay at the TOP: below a long region list they scrolled
                // off-screen, so a failed selection looked like a dead tap.
                if !error.isEmpty {
                    Section { Text(error).font(.footnote).foregroundStyle(.red) }
                }
                if !customServers.isEmpty {
                    Section(header: Text("Custom servers")) {
                        ForEach(customServers) { c in
                            HStack {
                                // Plain tap-gesture label, NOT a Button: a Button
                                // sibling in this List row also fired when the
                                // Rename/Remove buttons were tapped (verified
                                // on simulator: connect + rename both ran),
                                // which connected and dismissed the picker
                                // before the rename sheet could be edited.
                                VStack(alignment: .leading) {
                                    Text(c.label).font(.body.weight(.semibold))
                                    Text(c.url).font(.caption).foregroundStyle(.secondary)
                                }
                                .onTapGesture { connect(c.url) }
                                Spacer()
                                Button("Rename") { renameTarget = c }
                                    .buttonStyle(.plain)
                                    .accessibilityIdentifier("custom-rename-\(c.url)")
                                Button("Remove") { removeCustom(c) }
                                    .buttonStyle(.plain)
                                    .accessibilityIdentifier("custom-remove-\(c.url)")
                            }
                            .disabled(!busy.isEmpty || adding)
                        }
                    }
                }
                Section(header: Text(
                        !busy.isEmpty ? "Connecting… (one moment)" :
                        (loading ? "Loading server directory…" :
                         (entries.isEmpty ? "Directory unavailable — enter an address below" :
                          "\(entries.count) region\(entries.count == 1 ? "" : "s") · \(source)")))) {
                    ForEach(entries) { s in
                        Button {
                            connect(s.url)
                        } label: {
                            HStack {
                                VStack(alignment: .leading) {
                                    Text("\(s.iata) — \(s.name ?? "")").font(.body.weight(.semibold))
                                    if let n = s.note, !n.isEmpty { Text(n).font(.caption).foregroundStyle(.secondary) }
                                }
                                Spacer()
                                if busy == s.url { ProgressView() }
                            }
                        }
                        .disabled(!busy.isEmpty)
                    }
                }
                Section(header: Text("Or enter a server address")) {
                    HStack {
                        TextField("https://ward.your-region.example", text: $manual)
                            .textInputAutocapitalization(.never).keyboardType(.URL)
                        Button("Add") { addCustom(manual) }
                            .disabled(!busy.isEmpty || adding || manual.trimmingCharacters(in: .whitespaces).isEmpty)
                            .accessibilityIdentifier("customAddButton")
                    }
                    Text("Add saves the server to your custom list after it proves itself via /api/hello — it does not switch servers.")
                        .font(.caption).foregroundStyle(.secondary)
                }
            }
            .navigationTitle("Choose a server")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }.disabled(!busy.isEmpty)
                }
            }
            .sheet(item: $renameTarget) { target in
                RenameServerSheet(target: target) {
                    customServers = settings.customServers
                }
            }
            .task { await load() }
        }
    }

    private func load() async {
        customServers = settings.customServers
        let live = await client.fetchDirectory()
        if let live, !live.isEmpty {
            entries = live; source = "directory"
        } else {
            entries = ServerClient.fallbackDirectory; source = "offline snapshot"
        }
        loading = false
    }

    /// Validate + SAVE a custom server WITHOUT switching to it (t_9176b618):
    /// https-only, /api/hello must answer ok, grid params must match — the
    /// same gates as connect(), minus the credential mint / serverBase switch.
    /// Error text distinguishes invalid-scheme / unreachable / grid-mismatch.
    private func addCustom(_ rawUrl: String) {
        let url = rawUrl.trimmingCharacters(in: .whitespaces).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        error = ""
        guard url.hasPrefix("https://") else { error = "Server address must start with https://"; return }
        adding = true
        Task { @MainActor in
            defer { adding = false }
            guard let hello = await client.hello(url: url), hello.ok else {
                error = "Not a Wardriving server (no /api/hello) or offline — not saved"
                return
            }
            let cs = hello.cell_size ?? .nan, gl = hello.grid_ref_lat ?? .nan
            guard abs(cs - GridParams.cellSizeM) < 1e-6, abs(gl - GridParams.gridRefLat) < 1e-6 else {
                error = "Server grid parameters differ from this app — refusing (not saved)"
                return
            }
            let label = (hello.region_name?.isEmpty == false ? hello.region_name! : (URL(string: url)?.host ?? url))
            settings.addCustomServer(url: url, label: label)
            customServers = settings.customServers
            error = ""
        }
    }

    /// Remove a custom server + its stored credential. The ACTIVE server is
    /// protected: removal is refused until the user switches away.
    private func removeCustom(_ c: AppSettings.CustomServer) {
        guard c.url != settings.serverBase else {
            error = "That is the active server — switch to another server before removing it"
            return
        }
        settings.removeCustomServer(url: c.url)
        customServers = settings.customServers
        error = ""
    }

    private func connect(_ rawUrl: String) {
        let url = rawUrl.trimmingCharacters(in: .whitespaces).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        error = ""
        guard url.hasPrefix("https://") else { error = "Server address must start with https://"; return }
        busy = url
        // @MainActor: success/failure mutate @State (busy/error) and the
        // parent's presentation flag; off the main actor SwiftUI silently
        // drops those updates — the spinner stayed and the cover never
        // closed ("stuck on the screen", Gregory on-device 2026-11-07).
        Task { @MainActor in
            defer { busy = "" }
            guard let hello = await client.hello(url: url), hello.ok else {
                error = "Not a Wardriving server (no /api/hello) or offline"
                return
            }
            // Grid compat: cells only paint correctly when both sides agree.
            let cs = hello.cell_size ?? .nan, gl = hello.grid_ref_lat ?? .nan
            guard abs(cs - GridParams.cellSizeM) < 1e-6, abs(gl - GridParams.gridRefLat) < 1e-6 else {
                error = "Server grid parameters differ from this app — refusing"
                return
            }
            var cred = settings.serverCredential(for: url) ?? AppSettings.ServerCred()
            if cred.secret.isEmpty {
                guard let minted = await client.register(url: url) else {
                    error = "Server refused registration (invite required?)"
                    return
                }
                cred = minted
            }
            cred.regionCode = hello.region_code ?? ""
            settings.setServerCredential(cred, for: url)
            settings.serverBase = url
            onConnected(previousServerBase)
            // Parent binding sees serverBase non-empty → cover dismisses itself.
        }
    }
}

/// Rename UI for a custom server. A real sheet (not a `.alert` with a
/// TextField): the alert form dismissed instantly on the target iOS version
/// and the picker's background error flashed then vanished. Here the draft
/// and any validation error live in the sheet itself, so Save with an empty
/// label reports inline and the sheet stays open until the user fixes it or
/// cancels.
struct RenameServerSheet: View {
    let target: AppSettings.CustomServer
    var onSaved: () -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var draft: String
    @State private var renameError = ""

    init(target: AppSettings.CustomServer, onSaved: @escaping () -> Void) {
        self.target = target
        self.onSaved = onSaved
        _draft = State(initialValue: target.label)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("Label") {
                    TextField("Label", text: $draft)
                        .accessibilityIdentifier("renameLabelField")
                    Text(target.url).font(.caption).foregroundStyle(.secondary)
                }
                if !renameError.isEmpty {
                    Section {
                        Text(renameError).font(.footnote).foregroundStyle(.red)
                            .accessibilityIdentifier("renameError")
                    }
                }
            }
            .navigationTitle("Rename server")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { save() }
                        .accessibilityIdentifier("renameSaveButton")
                }
            }
        }
    }

    private func save() {
        let label = draft.trimmingCharacters(in: .whitespaces)
        guard !label.isEmpty else {
            renameError = "Label must not be empty"
            return
        }
        AppSettings().renameCustomServer(url: target.url, newLabel: label)
        onSaved()
        dismiss()
    }
}

/// P13 — the map legend, verbatim web wording (index.html legend block):
/// the radio-procedure tier names Roger (HQ) / Roger (Recon) / Oscar Mike /
/// Copy (Relay) / Intercept (Other Node) / Drop, plus the skip-dot rows and
/// the time-opacity note. Colorblind/palette changes must stay anchored to
/// the web legend (P32 anchor — re-diff on palette edits).
struct LegendSheet: View {
    private struct Row { let hex: String; let text: String }
    // Row set + order anchored to the web legend (index.html:448-462) and the
    // core DISPLAY axis (StatusPalette.LEGEND_DISPLAY [0,9,1,8,5,6,10,3,11]) —
    // rainbow spectrum, achromatic tail last. Parity-delta scan 2026-12-05
    // MEDIUM: was missing Gray·Dead, stale Green-first order, and a Purple
    // swatch (#b388ff) that matched neither web (#6f42c1) nor iOS's OWN
    // CellPalette (ContentView.swift:51 `6: "6f42c1"`). P32 anchor: re-diff
    // against the web legend on any palette edit.
    private let rows: [Row] = [
        Row(hex: "#bd2130", text: "Red· Drop — unconfirmed (dropped)"),
        Row(hex: "#fadb14", text: "Yellow· Oscar Mike (Mobile Recon) — recon pair both moving (transient)"),
        Row(hex: "#1e7e34", text: "Green· Roger (HQ) — server heard direct (proven — skip)"),
        Row(hex: "#0d9488", text: "Teal· Roger (Recon) — recon-confirmed, one party parked (proven — skip)"),
        Row(hex: "#17a2b8", text: "Cyan· Copy (Relay) — acked via relay"),
        Row(hex: "#6f42c1", text: "Purple· Intercept (Other Node) — heard other-node traffic"),
        Row(hex: "#ff69b4", text: "Pink· Co-travel (Partner) — a DOT, never a cell (skip-like)"),
        Row(hex: "#6c757d", text: "Gray· Dead — heard, not re-broadcast"),
        Row(hex: "#9db4c0", text: "STD· Standard position (no dot-grade fix)"),
        Row(hex: "#000000", text: "Black· skipped: cell already fully green"),
        Row(hex: "#ffffff", text: "White· skipped: channel congested"),
        Row(hex: "#ff69b4", text: "Pink· skipped: other reason"),
    ]

    var body: some View {
        NavigationStack {
            List {
                ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                    HStack(spacing: 10) {
                        RoundedRectangle(cornerRadius: 3)
                            .fill(Color(hex: row.hex))
                            .frame(width: 14, height: 10)
                            .overlay(RoundedRectangle(cornerRadius: 3)
                                .stroke(Color.secondary.opacity(0.4), lineWidth: 0.5))
                        Text(row.text).font(.footnote)
                    }
                }
                // Web legend tail: time-opacity note + the session-route key
                // (P34 #3b82f6 dashed line now exists on iOS too).
                HStack(spacing: 10) {
                    RoundedRectangle(cornerRadius: 3)
                        .fill(Color(hex: "#3b82f6"))
                        .frame(width: 14, height: 3)
                    Text("Session route — your driven track this session")
                        .font(.footnote).foregroundStyle(.secondary)
                }
                Text("Cell opacity = time: full for 30 days, fades to 10% (never dropped). Offline node badges sit at 60% opacity.")
                    .font(.caption2).foregroundStyle(.secondary)
            }
            .navigationTitle("Legend")
            .navigationBarTitleDisplayMode(.inline)
        }
        .presentationDetents([.medium, .large])
    }
}


/// Upward-pointing isosceles triangle for node markers (Gregory 2026-12-01):
/// apex at top-center, base along the bottom edge. Shape protocol so it takes
/// the same .fill/.frame/.overlay modifiers the Rectangle it replaced did.
struct Triangle: Shape {
    func path(in rect: CGRect) -> Path {
        var p = Path()
        p.move(to: CGPoint(x: rect.midX, y: rect.minY))
        p.addLine(to: CGPoint(x: rect.maxX, y: rect.maxY))
        p.addLine(to: CGPoint(x: rect.minX, y: rect.maxY))
        p.closeSubpath()
        return p
    }
}
