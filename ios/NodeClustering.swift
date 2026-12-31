// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import Foundation

/// Client-side node summarization (count) for the iOS map, mirroring the
/// official Meshtastic apps:
///   • Meshtastic-Apple: ClusterBadge — 34 pt circle, accent fill, white 2 pt
///     stroke, white bold count; tap expands, coincident (exact-coordinate)
///     stacks get a member picker.
///   • Meshtastic-Android (MapLibre): clusterRadius 50 px,
///     clusterMinPoints 10, clusterMaxZoom 20, abbreviated count label
///     (point_count_abbreviated), tap → expansion zoom or a member list when
///     the cluster cannot split.
/// Pure Foundation (no MapKit/SwiftUI) so the grouping rules are unit-testable
/// with `swiftc` against this real file (scripts/node_cluster_harness.swift),
/// the same pattern as Ladder.swift. ContentView clusters the `inView`-culled,
/// `showNodes`-gated node set and paints one Annotation per group: singleton →
/// today's triangle+label; group → ClusterBadge.
struct NodeClusterPoint: Equatable, Hashable {
    let id: Int64
    let latitude: Double
    let longitude: Double
}

struct NodeClusterGroup: Equatable {
    /// Members sorted by node id (deterministic regardless of input order).
    let members: [NodeClusterPoint]

    var count: Int { members.count }
    var isSingle: Bool { members.count == 1 }
    /// Centroid (arithmetic mean) — the badge anchor.
    var centerLatitude: Double { members.reduce(0.0) { $0 + $1.latitude } / Double(members.count) }
    var centerLongitude: Double { members.reduce(0.0) { $0 + $1.longitude } / Double(members.count) }
    /// All members at the exact same coordinate (bit-identical lat/lon).
    var isExactStack: Bool {
        members.dropFirst().allSatisfy { $0.latitude == members[0].latitude && $0.longitude == members[0].longitude }
    }
}

enum NodeClustering {
    /// Meshtastic-Android NodeLayers.kt: clusterRadius = 50 px.
    static let clusterRadiusPx: Double = 50
    /// Meshtastic-Android: clusterMinPoints = 10 — below this, nearby nodes
    /// stay individual markers (exact-coordinate stacks still badge).
    static let clusterMinPoints: Int = 10
    /// Meshtastic-Android: clusterMaxZoom = 20 — no radius clustering beyond.
    static let clusterMaxZoom: Double = 20
    private static let earthRadiusM: Double = 6371000

    /// Web-Mercator zoom implied by a latitude span on a viewport of the
    /// given width (points): world width is 256·2^z px and the span covers
    /// latitudeDelta/360 of the world, scaled by viewportWidth/256 px per
    /// tile-width. The width factor is essential: omitting it under-reads
    /// zoom by log2(viewportWidth/256) (≈0.75 at 430 pt), so a ~0.6° default
    /// span computed as z≈1.23 instead of z≈9.98 and the 50 px radius became
    /// ~2,440 km — the whole mesh merged into one badge. Callers pass the
    /// map view's actual width (ContentView: UIScreen.main.bounds.width —
    /// the map is full-bleed, .ignoresSafeArea(.all)). Clamped to
    /// [0, clusterMaxZoom].
    static func zoom(forLatitudeDelta delta: Double, viewportWidth: Double) -> Double {
        guard delta > 0, viewportWidth > 0 else { return clusterMaxZoom }
        return min(clusterMaxZoom, max(0, log2(360.0 * viewportWidth / (256.0 * delta))))
    }

    /// Ground meters per screen pixel at this zoom/latitude (Web Mercator):
    /// 156543.03 at zoom 0 on the equator.
    static func metersPerPixel(zoom: Double, latitude: Double) -> Double {
        2 * .pi * earthRadiusM * cos(latitude * .pi / 180) / (256 * pow(2, zoom))
    }

    /// Group positioned nodes into clusters at the given zoom.
    ///   1. Exact-coordinate stacks (bit-identical lat/lon) always form one
    ///      group — at any zoom, any size ≥ 2.
    ///   2. Seed-star (Supercluster) clustering over stack-units, in
    ///      node-id order: each unprocessed seed gathers the still-
    ///      unprocessed units within clusterRadiusPx of the seed itself
    ///      (never of a drifting centroid), and members are consumed
    ///      once a cluster forms — no transitive chaining.
    ///   3. A radius cluster only badges when it holds ≥ clusterMinPoints
    ///      members; smaller radius clusters dissolve back into their units
    ///      (stacks keep their badge, singles paint individually).
    /// At zoom ≥ clusterMaxZoom only exact stacking applies.
    static func clusters(points: [NodeClusterPoint], zoom: Double) -> [NodeClusterGroup] {
        // 1. Exact stacks.
        var stacks: [NodeClusterGroup] = []
        var byCoord: [String: [NodeClusterPoint]] = [:]
        for p in points.sorted(by: { $0.id < $1.id }) {
            byCoord["\(p.latitude.bitPattern),\(p.longitude.bitPattern)", default: []].append(p)
        }
        for members in byCoord.values.sorted(by: { $0[0].id < $1[0].id }) {
            stacks.append(NodeClusterGroup(members: members))
        }
        guard zoom < clusterMaxZoom, stacks.count > 1 || points.count >= clusterMinPoints else {
            return stacks  // only stacks (or < 2 units): nothing to radius-cluster
        }
        // 2. Seed-star radius clustering over stack-units (Supercluster
        //    semantics): a seed gathers only its own within-radius,
        //    still-unprocessed neighbours once; ≥ clusterMinPoints ⇒ one
        //    cluster and all members are consumed. A seed below the gate
        //    dissolves to its own unit and neighbours stay available to
        //    seed later clusters. Centroids never drift, so dense
        //    corridors cannot chain into one mega-group.
        struct Unit {
            let members: [NodeClusterPoint]
            var count: Int { members.count }
            var latitude: Double { members[0].latitude }   // stack members share coords
            var longitude: Double { members[0].longitude }
        }
        let units = stacks.map { Unit(members: $0.members) }
        // Spatial grid, cell = clusterRadiusPx, in local tangent-plane
        // pixel coordinates anchored on the first (lowest-id) unit.
        let anchor = units[0]
        let mpp = metersPerPixel(zoom: zoom, latitude: anchor.latitude)
        func pixelCoords(_ u: Unit) -> (Double, Double) {
            ((u.longitude - anchor.longitude) * .pi / 180 * earthRadiusM
                * cos(u.latitude * .pi / 180) / mpp,
             (u.latitude - anchor.latitude) * .pi / 180 * earthRadiusM / mpp)
        }
        let coords = units.map(pixelCoords)
        var buckets: [[Int]: [Int]] = [:]
        for (idx, c) in coords.enumerated() {
            buckets[[Int(floor(c.0 / clusterRadiusPx)),
                     Int(floor(c.1 / clusterRadiusPx))], default: []].append(idx)
        }
        var processed = [Bool](repeating: false, count: units.count)
        var acc: [NodeClusterGroup] = []
        for i in units.indices {
            if processed[i] { continue }
            processed[i] = true  // seed is consumed regardless
            let (xi, yi) = coords[i]
            let cx = Int(floor(xi / clusterRadiusPx)), cy = Int(floor(yi / clusterRadiusPx))
            var nbrs: [Int] = []
            for gx in (cx - 1)...(cx + 1) {
                for gy in (cy - 1)...(cy + 1) {
                    for j in buckets[[gx, gy]] ?? [] {
                        if processed[j] { continue }
                        let (xj, yj) = coords[j]
                        if hypot(xi - xj, yi - yj) <= clusterRadiusPx { nbrs.append(j) }
                    }
                }
            }
            let total = units[i].count + nbrs.reduce(0) { $0 + units[$1].count }
            if total >= clusterMinPoints && !nbrs.isEmpty {
                var members = units[i].members
                for j in nbrs {
                    processed[j] = true
                    members.append(contentsOf: units[j].members)
                }
                acc.append(NodeClusterGroup(members: members.sorted(by: { $0.id < $1.id })))
            } else {
                acc.append(NodeClusterGroup(members: units[i].members))
            }
        }
        return acc.sorted(by: { $0.members[0].id < $1.members[0].id })
    }

    /// Smallest integer zoom above `currentZoom` (≤ clusterMaxZoom) at which
    /// `members` split into ≥ 2 clusters; nil when they never split (exact
    /// stack, or already at max zoom) → caller shows the member list.
    static func expansionZoom(members: [NodeClusterPoint], currentZoom: Double) -> Double? {
        guard members.count >= 2 else { return nil }
        if members.dropFirst().allSatisfy({ $0.latitude == members[0].latitude && $0.longitude == members[0].longitude }) {
            return nil  // exact stack: zooming never separates them
        }
        var z = floor(currentZoom) + 1
        while z <= clusterMaxZoom {
            if clusters(points: members, zoom: z).count > 1 { return z }
            z += 1
        }
        return nil
    }

    /// MapLibre `point_count_abbreviated` style: 999 → "999", 1000 → "1k",
    /// 1250 → "1.3k", 10000 → "10k", 1_000_000 → "1M".
    static func abbreviatedCount(_ n: Int) -> String {
        guard n >= 1000 else { return String(n) }
        // Integer tenths, rounding half away from zero (1250 → "1.3k", not
        // printf banker's "1.2k").
        if n >= 1_000_000 {
            let tenths = (n * 10 + 500_000) / 1_000_000
            return trimTrailingZero("\(tenths / 10).\(tenths % 10)") + "M"
        }
        let tenths = (n * 10 + 500) / 1000
        return trimTrailingZero("\(tenths / 10).\(tenths % 10)") + "k"
    }

    private static func trimTrailingZero(_ s: String) -> String {
        s.hasSuffix(".0") ? String(s.dropLast(2)) : s
    }

    /// P12 web parity (app.js:1827), preserved from the single-node path:
    /// short_name → first word of long_name → last-4 lowercase hex of the
    /// node number. NEVER a bare "?".
    static func displayLabel(shortName: String?, longName: String?, nodeNum: Int64) -> String {
        let short = (shortName ?? "").trimmingCharacters(in: .whitespaces)
        if !short.isEmpty { return short }
        let longFirstWord = (longName ?? "").trimmingCharacters(in: .whitespaces)
            .split(separator: " ").first.map(String.init) ?? ""
        if !longFirstWord.isEmpty { return longFirstWord }
        return String(String(format: "%08x", UInt32(truncatingIfNeeded: nodeNum)).suffix(4))
    }

    /// Screen-pixel distance between a point and a centroid at `zoom`,
    /// projected on the local tangent plane around the point's latitude.
    private static func pixelDistance(fromLat: Double, fromLon: Double,
                                      to centroid: (Double, Double),
                                      zoom: Double) -> Double {
        let dx = (fromLon - centroid.1) * .pi / 180 * earthRadiusM * cos(fromLat * .pi / 180)
        let dy = (fromLat - centroid.0) * .pi / 180 * earthRadiusM
        return hypot(dx, dy) / metersPerPixel(zoom: zoom, latitude: fromLat)
    }
}
