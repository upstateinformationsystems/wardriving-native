// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
// Unit harness for iOS node summarization (t_cfc9547e). Compiles with the REAL
// production source — pure Foundation, no app deps:
//   swiftc -O ios/NodeClustering.swift scripts/node_cluster_harness.swift -o /tmp/node_cluster && /tmp/node_cluster
// Thresholds are the Meshtastic-Android MapLibre literals (NodeLayers.kt):
// clusterRadius 50 px, clusterMinPoints 10, clusterMaxZoom 20.
import Foundation

@main
struct NodeClusterHarness {
static func main() {

var failures = 0
var checks = 0
func check(_ cond: Bool, _ name: String) {
    checks += 1
    if cond { print("ok   \(name)") } else { print("FAIL \(name)"); failures += 1 }
}

let baseLat = 42.6708, baseLon = -78.89975
func pt(_ id: Int64, _ dLatM: Double, _ dLonM: Double) -> NodeClusterPoint {
    // meters → degrees at the base latitude (local tangent plane)
    NodeClusterPoint(id: id,
                     latitude: baseLat + dLatM / 111320.0,
                     longitude: baseLon + dLonM / (111320.0 * cos(baseLat * .pi / 180)))
}

// ── Constants parity ─────────────────────────────────────────────────────────
check(NodeClustering.clusterRadiusPx == 50, "radius == 50 px (Android NodeLayers)")
check(NodeClustering.clusterMinPoints == 10, "minPoints == 10 (Android NodeLayers)")
check(NodeClustering.clusterMaxZoom == 20, "maxZoom == 20 (Android NodeLayers)")

// ── G3: dense set collapses — 25 nodes in a 20 m radius at zoom 10 → 1 group ─
let dense: [NodeClusterPoint] = (1...25).map { pt(Int64($0), Double($0 % 7) * 3, Double($0 % 5) * 4) }
let denseGroups = NodeClustering.clusters(points: dense, zoom: 10)
check(denseGroups.count == 1, "G3a 25 nodes / 20 m at zoom 10 → 1 group (was 25 annotations)")
check(denseGroups.first?.count == 25, "G3b collapsed group holds all 25 members")

// ── Min-points: 9 nearby nodes stay individual ──────────────────────────────
let nine: [NodeClusterPoint] = (1...9).map { pt(Int64($0), Double($0) * 2, 0) }
let nineGroups = NodeClustering.clusters(points: nine, zoom: 10)
check(nineGroups.count == 9 && nineGroups.allSatisfy(\.isSingle),
      "9 nearby nodes at zoom 10 → 9 singletons (minPoints 10)")

// ── Zoom dependence: same dense set, zoom 19 → splits; zoom 20 → no radius ──
let dense19 = NodeClustering.clusters(points: dense, zoom: 19)
check(dense19.count > 1, "dense set at zoom 18 splits (zoom dependence)")
let dense20 = NodeClustering.clusters(points: dense, zoom: 20)
check(dense20.count == 25, "dense set at zoom 20 → 25 singletons (maxZoom, no radius clustering)")

// ── Exact-coordinate stacking at any zoom ───────────────────────────────────
let stack: [NodeClusterPoint] = (1...3).map { NodeClusterPoint(id: Int64($0), latitude: baseLat, longitude: baseLon) }
let stackGroups = NodeClustering.clusters(points: stack, zoom: 20)
check(stackGroups.count == 1 && stackGroups.first?.count == 3 && stackGroups.first?.isExactStack == true,
      "3 exact-coordinate nodes at zoom 20 → 1 stacked badge")
let stackLow = NodeClustering.clusters(points: stack, zoom: 5)
check(stackLow.count == 1 && stackLow.first?.count == 3, "exact stack badges at low zoom too")

// ── Two far-apart dense groups → two badges ─────────────────────────────────
let twoSets = dense + (101...125).map { pt(Int64($0), 5000, 5000) }
let twoGroups = NodeClustering.clusters(points: twoSets, zoom: 10)
check(twoGroups.count == 2 && twoGroups.allSatisfy { $0.count == 25 },
      "two 25-node groups 5 km apart → 2 badges")

// ── Determinism: shuffled input → same grouping ─────────────────────────────
let shuffled = NodeClustering.clusters(points: Array(dense.reversed()), zoom: 10)
check(shuffled == denseGroups, "input order does not change grouping (id-sorted)")

// ── Expansion: spread members split at some zoom ≤ 20; exact stack never ────
let spread: [NodeClusterPoint] = (1...12).map { pt(Int64($0), Double($0) * 25, 0) }  // 25 m apart
let ez = NodeClustering.expansionZoom(members: spread, currentZoom: 10)
check(ez != nil && ez! > 10 && ez! <= 20, "spread members: expansionZoom non-nil in (10, 20] (got \(String(describing: ez)))")
check(NodeClustering.expansionZoom(members: stack, currentZoom: 10) == nil,
      "exact stack: expansionZoom nil → member-list fallback")
check(NodeClustering.expansionZoom(members: spread, currentZoom: 20) == nil,
      "at maxZoom expansionZoom nil → member-list fallback")

// ── Zoom-from-span round-trip (width-corrected: z = log2(360·W/(256·delta))) ─
let deltaFor12 = 360.0 * 430.0 / (256.0 * pow(2, 12))
check(abs(NodeClustering.zoom(forLatitudeDelta: deltaFor12, viewportWidth: 430) - 12) < 0.01,
      "zoom(forLatitudeDelta:viewportWidth:) round-trips zoom 12 at W=430")
check(abs(NodeClustering.zoom(forLatitudeDelta: 0.6, viewportWidth: 430) - 9.977) < 0.01,
      "default span 0.6° at W=430 → zoom ≈ 9.98 (was 1.23 without width)")
check(NodeClustering.zoom(forLatitudeDelta: 0.5, viewportWidth: 430) < 11,
      "huge span → low zoom (width-corrected)")

// ── Abbreviated count (MapLibre point_count_abbreviated) ─────────────────────
check(NodeClustering.abbreviatedCount(999) == "999", "abbrev 999")
check(NodeClustering.abbreviatedCount(1000) == "1k", "abbrev 1000 → 1k")
check(NodeClustering.abbreviatedCount(1250) == "1.3k", "abbrev 1250 → 1.3k")
check(NodeClustering.abbreviatedCount(10000) == "10k", "abbrev 10000 → 10k")
check(NodeClustering.abbreviatedCount(1_000_000) == "1M", "abbrev 1M")

// ── Label chain (P12 web parity, preserved from the single-node path) ────────
check(NodeClustering.displayLabel(shortName: "NODE", longName: "Long Name", nodeNum: 0x12345678) == "NODE",
      "label: short_name wins")
check(NodeClustering.displayLabel(shortName: "  ", longName: "Long Name Here", nodeNum: 0x12345678) == "Long",
      "label: blank short → first word of long_name")
check(NodeClustering.displayLabel(shortName: nil, longName: nil, nodeNum: 0x12345678) == "5678",
      "label: no names → last-4 hex")


// ── A2: dense-mesh regression — seed-20261226 Buffalo mesh, zoom 11 ────────
// 152 nodes: 100-node ~1.3 km downtown core + 3 suburbs + 12 lone nodes +
// one exact stack of 3 (repro/mesh.py). Star semantics must NOT over-merge:
// ≥ 4 clusters, ≥ 10 singles, no group > 50% of nodes. (Greedy scored
// 5 / 15 / 58.6% — fails the cap; star 5 / 19 / 44.7%.)
let meshRaw: [(Int64, Double, Double)] = [
    (Int64(1000), 42.6880099130184, -78.9031844238411),
    (Int64(1001), 42.6836992361467, -78.9230674449689),
    (Int64(1002), 42.6512897738353, -78.8875796723202),
    (Int64(1003), 42.6828519433124, -78.9026201586114),
    (Int64(1004), 42.6741952634282, -78.8848198826717),
    (Int64(1005), 42.681164704436, -78.9165068902336),
    (Int64(1006), 42.69804646152, -78.918314531821),
    (Int64(1007), 42.6527556905912, -78.9172677144331),
    (Int64(1008), 42.6861828485104, -78.9140178765931),
    (Int64(1009), 42.6832860620444, -78.8987719027335),
    (Int64(1010), 42.6672052862124, -78.9055334374645),
    (Int64(1011), 42.6859069548487, -78.9031348910058),
    (Int64(1012), 42.6907385390345, -78.8836105691572),
    (Int64(1013), 42.6566670186175, -78.9056002020566),
    (Int64(1014), 42.6405817046867, -78.9084075403859),
    (Int64(1015), 42.6925529702659, -78.9064267876364),
    (Int64(1016), 42.6636292768096, -78.9058473593405),
    (Int64(1017), 42.6869389466772, -78.8888499458259),
    (Int64(1018), 42.6711446148245, -78.8973259553709),
    (Int64(1019), 42.6857143585044, -78.8993390345238),
    (Int64(1020), 42.6654881236454, -78.9388648974654),
    (Int64(1021), 42.6763038532342, -78.8904352957767),
    (Int64(1022), 42.659947264345, -78.9242433160853),
    (Int64(1023), 42.6627171357531, -78.9195769993939),
    (Int64(1024), 42.6695462695763, -78.9285948371187),
    (Int64(1025), 42.6847013750544, -78.9036974566422),
    (Int64(1026), 42.6641261032517, -78.8988931143121),
    (Int64(1027), 42.6784671958591, -78.9150287365107),
    (Int64(1028), 42.6812215565299, -78.9147129336044),
    (Int64(1029), 42.670627040197, -78.8867083458089),
    (Int64(1030), 42.6750133355415, -78.905819342424),
    (Int64(1031), 42.6806326971116, -78.9040833966399),
    (Int64(1032), 42.677704918941, -78.9100149572001),
    (Int64(1033), 42.6724765960142, -78.9145461171739),
    (Int64(1034), 42.6574929209939, -78.9144060801253),
    (Int64(1035), 42.6790274235044, -78.8989886245939),
    (Int64(1036), 42.6681409518714, -78.9504181996862),
    (Int64(1037), 42.6539501982864, -78.8996749633212),
    (Int64(1038), 42.6773725867812, -78.9100989102033),
    (Int64(1039), 42.6548190050946, -78.8946501404686),
    (Int64(1040), 42.6844683673128, -78.89989304556),
    (Int64(1041), 42.6480607518519, -78.8955273323267),
    (Int64(1042), 42.6732502034183, -78.9003430493402),
    (Int64(1043), 42.6713771865825, -78.8894474959433),
    (Int64(1044), 42.6668410797395, -78.914539846861),
    (Int64(1045), 42.6790530006128, -78.8872970428346),
    (Int64(1046), 42.6632764737926, -78.9089735298967),
    (Int64(1047), 42.6568892423915, -78.8956599123466),
    (Int64(1048), 42.684612113345, -78.9068586645268),
    (Int64(1049), 42.6486553175082, -78.8663836012284),
    (Int64(1050), 42.6613962078623, -78.9018528591578),
    (Int64(1051), 42.6644360101142, -78.8864316392127),
    (Int64(1052), 42.6692236766599, -78.9007161038365),
    (Int64(1053), 42.6583877573618, -78.930665646539),
    (Int64(1054), 42.6528829467854, -78.9100549310769),
    (Int64(1055), 42.6607919538344, -78.8982432637874),
    (Int64(1056), 42.6686524096724, -78.9090850398204),
    (Int64(1057), 42.667440824565, -78.8996496338379),
    (Int64(1058), 42.648703918685, -78.9018667732311),
    (Int64(1059), 42.6677134236506, -78.9233370419943),
    (Int64(1060), 42.6530039977157, -78.9225420308191),
    (Int64(1061), 42.645285850855, -78.8808430525251),
    (Int64(1062), 42.6769223955457, -78.9000556834932),
    (Int64(1063), 42.6738611632328, -78.8997480878977),
    (Int64(1064), 42.6501491143557, -78.8801177170202),
    (Int64(1065), 42.6679926068645, -78.8927802105808),
    (Int64(1066), 42.6803696079614, -78.8899340098924),
    (Int64(1067), 42.6703444508709, -78.8905768888555),
    (Int64(1068), 42.6531372005963, -78.9024715045913),
    (Int64(1069), 42.6749117125188, -78.9205668989638),
    (Int64(1070), 42.6489987873614, -78.9088163729359),
    (Int64(1071), 42.6670442645118, -78.8987316976319),
    (Int64(1072), 42.6636298316135, -78.8952729206742),
    (Int64(1073), 42.6608102848585, -78.8786729130028),
    (Int64(1074), 42.6630655287904, -78.9274307790473),
    (Int64(1075), 42.6617600549588, -78.8991414875691),
    (Int64(1076), 42.655914780313, -78.8916186785648),
    (Int64(1077), 42.6745214091554, -78.9003555661872),
    (Int64(1078), 42.6867698353484, -78.9134320782493),
    (Int64(1079), 42.6737026796507, -78.9263225877705),
    (Int64(1080), 42.6744351199744, -78.8906070329398),
    (Int64(1081), 42.6843167811217, -78.8925573634794),
    (Int64(1082), 42.6706197922074, -78.9003662060001),
    (Int64(1083), 42.6755983452453, -78.8879195660387),
    (Int64(1084), 42.6730515531816, -78.9031444652334),
    (Int64(1085), 42.6764418313036, -78.9166758680769),
    (Int64(1086), 42.6661244943521, -78.8709526562172),
    (Int64(1087), 42.6666345787352, -78.9131733504297),
    (Int64(1088), 42.6732561496608, -78.8653856515755),
    (Int64(1089), 42.6853827164675, -78.9197059187468),
    (Int64(1090), 42.6634775826249, -78.9112938072817),
    (Int64(1091), 42.6697935605213, -78.8980940444593),
    (Int64(1092), 42.6653442459088, -78.9000660362784),
    (Int64(1093), 42.65911259203, -78.906497023934),
    (Int64(1094), 42.6903537899849, -78.9053221485829),
    (Int64(1095), 42.6781236417344, -78.8856826824015),
    (Int64(1096), 42.6612065588695, -78.91971313304),
    (Int64(1097), 42.6649248749439, -78.9091455931502),
    (Int64(1098), 42.6719983782551, -78.8881260842129),
    (Int64(1099), 42.6826624955405, -78.9085288732181),
    (Int64(1100), 42.7330240409165, -78.8116166350016),
    (Int64(1101), 42.7357923422147, -78.8229482229823),
    (Int64(1102), 42.7386883683692, -78.8158918059464),
    (Int64(1103), 42.729328948997, -78.8218318785954),
    (Int64(1104), 42.7396432531328, -78.8162837330174),
    (Int64(1105), 42.7320332345902, -78.8264323208022),
    (Int64(1106), 42.7337170484929, -78.8194609162678),
    (Int64(1107), 42.7378498682713, -78.8184163717945),
    (Int64(1108), 42.7391879947082, -78.8157911190336),
    (Int64(1109), 42.7402721612761, -78.8245065395502),
    (Int64(1110), 42.7368867889829, -78.8116793558499),
    (Int64(1111), 42.7320662055031, -78.8227263187955),
    (Int64(1112), 42.7346239332376, -78.8188238768123),
    (Int64(1113), 42.7403383961803, -78.8218558319781),
    (Int64(1114), 42.7393241357395, -78.8240384217236),
    (Int64(1115), 42.608049944649, -78.8385996224505),
    (Int64(1116), 42.6132551979628, -78.8490024934596),
    (Int64(1117), 42.6178444410907, -78.8483327020828),
    (Int64(1118), 42.6072045735271, -78.834389025525),
    (Int64(1119), 42.6058031282749, -78.8517034241807),
    (Int64(1120), 42.6164906973089, -78.8435041154903),
    (Int64(1121), 42.6050239011508, -78.8379804175863),
    (Int64(1122), 42.6045794245095, -78.8390892521103),
    (Int64(1123), 42.6079237130838, -78.8476896551396),
    (Int64(1124), 42.6085995897103, -78.8419534934177),
    (Int64(1125), 42.6149103984949, -78.8492244888019),
    (Int64(1126), 42.6124568765917, -78.8425581092037),
    (Int64(1127), 42.6881096557206, -78.9722064799555),
    (Int64(1128), 42.6830681446084, -78.9678375127013),
    (Int64(1129), 42.6834523312317, -78.9714102640366),
    (Int64(1130), 42.682841527349, -78.9726906703543),
    (Int64(1131), 42.6828940431153, -78.9690567410123),
    (Int64(1132), 42.6812214885845, -78.9779913174211),
    (Int64(1133), 42.6819006727101, -78.9739241784196),
    (Int64(1134), 42.6837724132659, -78.9699260607406),
    (Int64(1135), 42.6834920587734, -78.9681486581935),
    (Int64(1136), 42.6884653469038, -78.9700908751885),
    (Int64(1137), 42.8246709576524, -78.9525469721422),
    (Int64(1138), 42.6274122778532, -79.1312984327596),
    (Int64(1139), 42.5306724452516, -79.1949288943727),
    (Int64(1140), 42.9219375145237, -78.7831036351835),
    (Int64(1141), 42.5696742010712, -79.2418184488843),
    (Int64(1142), 42.8728571385978, -78.6575131351223),
    (Int64(1143), 42.8415158777782, -79.1508342762078),
    (Int64(1144), 42.6667106282226, -78.7444591798681),
    (Int64(1145), 42.8107718554828, -78.7202375335487),
    (Int64(1146), 42.6249644450893, -79.0246866412133),
    (Int64(1147), 42.7458363192492, -78.6685277899179),
    (Int64(1148), 42.5291844410557, -78.606098587516),
    (Int64(1149), 42.6748, -78.89175),
    (Int64(1150), 42.6748, -78.89175),
    (Int64(1151), 42.6748, -78.89175),
]
let meshPoints = meshRaw.map { NodeClusterPoint(id: $0.0, latitude: $0.1, longitude: $0.2) }
let meshGroups = NodeClustering.clusters(points: meshPoints, zoom: 11)
let meshClusters = meshGroups.filter { $0.count > 1 }.count
let meshSingles = meshGroups.filter(\.isSingle).count
let meshLargest = meshGroups.map(\.count).max() ?? 0
print("dense-mesh z11: clusters=\(meshClusters) singles=\(meshSingles) largest=\(meshLargest) maxSharePct=\(100.0 * Double(meshLargest) / Double(meshPoints.count))")
check(meshPoints.count == 152, "dense-mesh fixture has 152 nodes")
check(meshClusters >= 4, "dense-mesh z11: ≥4 clusters (got \(meshClusters))")
check(meshSingles >= 10, "dense-mesh z11: ≥10 singles (got \(meshSingles))")
check(Double(meshLargest) * 2 <= Double(meshPoints.count),
      "dense-mesh z11: no group >50% of nodes (largest \(meshLargest))")

// ── A3: corridor regression (anti-chaining guard) — zoom 13 ────────────────
// Two 25-node dense groups ~5.4 km apart, joined by 8 bridge nodes at
// 600 m spacing (< 699 m ground radius at z13). Seed-star keeps the dense
// groups as clusters and dissolves the sparse bridges: ≥2 clusters,
// ≥4 singles, no group >50%. Single-linkage collapses this to 1×100%.
var corridor: [NodeClusterPoint] = []
var cid: Int64 = 2000
for i in 0..<25 { corridor.append(pt(cid, Double(i % 5) * 40, Double(i / 5) * 40)); cid += 1 }
for i in 0..<8 { corridor.append(pt(cid, 0, 600 * Double(i + 1))); cid += 1 }
for i in 0..<25 { corridor.append(pt(cid, Double(i % 5) * 40, 600 * 9 + Double(i / 5) * 40)); cid += 1 }
let corridorGroups = NodeClustering.clusters(points: corridor, zoom: 13)
let corridorClusters = corridorGroups.filter { $0.count > 1 }.count
let corridorSingles = corridorGroups.filter(\.isSingle).count
let corridorLargest = corridorGroups.map(\.count).max() ?? 0
print("corridor z13: clusters=\(corridorClusters) singles=\(corridorSingles) largest=\(corridorLargest) maxSharePct=\(100.0 * Double(corridorLargest) / Double(corridor.count))")
check(corridor.count == 58, "corridor fixture has 58 nodes")
check(corridorClusters >= 2, "corridor z13: ≥2 clusters (got \(corridorClusters))")
check(corridorSingles >= 4, "corridor z13: ≥4 singles (got \(corridorSingles))")
check(Double(corridorLargest) * 2 <= Double(corridor.count),
      "corridor z13: no group >50% of nodes (largest \(corridorLargest))")

// ── Scale-fix regressions: REAL 149-node Buffalo mesh (repro/local-nodes.json)
// at the CORRECTED zoom (W=430 pt, iPhone 15 Pro Max). Default span 0.6° →
// z≈9.98 must split into multiple badges with singles and no mega-group;
// city span 0.05° → z≈13.56 likewise. The OLD width-less formula's zoom
// (z≈1.23 at 0.6°) is pinned as now-wrong: it merged all 149 into 1 badge. ──
let realMeshRaw: [(Int64, Double, Double)] = [
    (Int64(2), 42.8121881, -78.894352),
    (Int64(4), 42.743648, -78.8025756),
    (Int64(6), 42.8121548, -78.894495),
    (Int64(10), 42.6977728, -78.9008796),
    (Int64(11), 42.8502016, -78.9008796),
    (Int64(13), 42.8681664, -78.8877724),
    (Int64(14), 42.6931526, -78.6975554),
    (Int64(15), 42.8026304, -78.9008796),
    (Int64(16), 42.8157376, -78.8877724),
    (Int64(17), 42.8550592, -78.9008796),
    (Int64(19), 42.5535936, -78.7829148),
    (Int64(20), 42.7716866, -78.8731866),
    (Int64(21), 42.7698624, -78.8025756),
    (Int64(22), 42.743648, -78.763254),
    (Int64(24), 42.8157376, -78.9139868),
    (Int64(25), 42.645344, -78.9008796),
    (Int64(26), 42.8550592, -78.8484508),
    (Int64(27), 42.5011648, -78.7567004),
    (Int64(28), 42.8550592, -78.8484508),
    (Int64(29), 42.8502016, -78.9008796),
    (Int64(31), 42.8026304, -78.8484508),
    (Int64(32), 42.8502016, -78.896022),
    (Int64(33), 42.8502016, -78.8435932),
    (Int64(34), 42.8502016, -78.896022),
    (Int64(35), 42.8500396728943, -78.9000336514),
    (Int64(36), 42.5535936, -78.7829148),
    (Int64(37), 42.6625846, -78.902675),
    (Int64(39), 42.8026304, -78.9008796),
    (Int64(40), 42.7796928, -78.8386204),
    (Int64(41), 42.8502016, -78.9008796),
    (Int64(43), 42.5929152, -78.8435932),
    (Int64(44), 42.8550592, -78.9008796),
    (Int64(46), 42.8550592, -78.8484508),
    (Int64(47), 42.6977728, -78.6911644),
    (Int64(48), 42.8502016, -78.8435932),
    (Int64(50), 42.8502016, -78.9008796),
    (Int64(54), 42.645344, -78.896022),
    (Int64(57), 42.8026304, -78.9008796),
    (Int64(58), 42.7698624, -78.8681116),
    (Int64(59), 42.8502016, -78.8484508),
    (Int64(60), 42.8550592, -78.8484508),
    (Int64(75), 42.7923316, -78.892915),
    (Int64(83), 42.5273792, -78.7567004),
    (Int64(88), 42.6060224, -78.7567004),
    (Int64(95), 42.4356288, -78.8435932),
    (Int64(109), 42.8353984, -78.8681116),
    (Int64(110), 42.7633088, -78.8091292),
    (Int64(118), 42.645344, -78.896022),
    (Int64(132), 42.6584512, -78.8091292),
    (Int64(155), 42.743648, -78.8025756),
    (Int64(206), 42.5929152, -78.896022),
    (Int64(210), 42.7141926, -78.6408168),
    (Int64(213), 42.6772928, -78.718198),
    (Int64(225), 42.6861, -78.91655),
    (Int64(311), 42.8943808, -78.99263),
    (Int64(313), 42.6908603, -78.9217798),
    (Int64(314), 42.743648, -78.8812188),
    (Int64(324), 42.6977728, -78.8435932),
    (Int64(377), 42.8502016, -78.896022),
    (Int64(388), 42.6977728, -78.9008796),
    (Int64(389), 42.8026304, -78.9008796),
    (Int64(415), 42.645344, -78.896022),
    (Int64(453), 42.645344, -78.8484508),
    (Int64(476), 43.0123456, -79.7921692),
    (Int64(499), 42.8026304, -78.8484508),
    (Int64(509), 42.8502016, -78.8435932),
    (Int64(573), 42.5208256, -78.8681116),
    (Int64(595), 42.849995, -78.89977),
    (Int64(601), 42.5241024, -78.8582812),
    (Int64(605), 42.907488, -78.9533084),
    (Int64(607), 42.8500126319459, -78.8999559524191),
    (Int64(626), 42.6060224, -78.730486),
    (Int64(628), 42.5175488, -78.8582812),
    (Int64(641), 42.7628009342952, -78.785211342692),
    (Int64(663), 42.8550592, -79.0057372),
    (Int64(665), 42.8943808, -78.99263),
    (Int64(672), 42.252128, -79.189238),
    (Int64(705), 42.3307712, -79.1630236),
    (Int64(739), 42.8502016, -78.9008796),
    (Int64(741), 43.3793472, -79.5300252),
    (Int64(759), 42.7960768, -78.894326),
    (Int64(774), 42.2259136, -78.8435932),
    (Int64(778), 42.3242176, -79.1826844),
    (Int64(791), 43.0647744, -79.0057372),
    (Int64(796), 42.3307712, -78.8435932),
    (Int64(802), 42.8500411628618, -78.8998638234391),
    (Int64(819), 42.7633088, -78.8091292),
    (Int64(821), 42.3045568, -79.1368092),
    (Int64(822), 42.3373248, -79.1826844),
    (Int64(1074), 42.6322368, -78.8091292),
    (Int64(1103), 42.3307712, -78.8435932),
    (Int64(1121), 42.3242176, -79.1826844),
    (Int64(1224), 42.837505, -78.8513916),
    (Int64(1287), 42.8026304, -78.9008796),
    (Int64(1300), 42.8026304, -78.9008796),
    (Int64(1320), 42.8500037321544, -78.8999736408597),
    (Int64(1324), 42.5273792, -78.7567004),
    (Int64(1347), 42.5404864, -78.896022),
    (Int64(1388), 42.645344, -78.9008796),
    (Int64(1423), 42.8502016, -78.9008796),
    (Int64(1519), 43.0909888, -79.8183836),
    (Int64(1542), 42.8026304, -78.9008796),
    (Int64(1570), 42.8026304, -78.9008796),
    (Int64(1575), 42.8500396728943, -78.9000336514),
    (Int64(1637), 42.8026304, -78.6911644),
    (Int64(1711), 42.7818836, -78.8291552),
    (Int64(1744), 42.8500133197927, -78.9000079539058),
    (Int64(1746), 42.8502016, -78.9008796),
    (Int64(1934), 42.3307712, -78.8435932),
    (Int64(1935), 42.8550592, -78.9533084),
    (Int64(1954), 42.71088, -78.8091292),
    (Int64(1959), 42.6846656, -78.8353436),
    (Int64(1960), 42.71088, -78.8091292),
    (Int64(1964), 42.71088, -78.8091292),
    (Int64(1965), 42.6846656, -78.8091292),
    (Int64(1966), 42.71088, -78.8091292),
    (Int64(1967), 42.71088, -78.8091292),
    (Int64(1968), 42.71088, -78.8353436),
    (Int64(1971), 42.6846656, -78.8353436),
    (Int64(1972), 42.71088, -78.8091292),
    (Int64(1973), 42.6846656, -78.8091292),
    (Int64(1974), 42.645344, -78.896022),
    (Int64(1975), 42.71088, -78.8091292),
    (Int64(1976), 42.8550592, -78.9533084),
    (Int64(1977), 42.6846656, -78.8353436),
    (Int64(1978), 42.8550592, -78.9533084),
    (Int64(1979), 42.6846656, -78.8353436),
    (Int64(1980), 42.71088, -78.8091292),
    (Int64(1981), 42.6846656, -78.8353436),
    (Int64(1985), 42.6846656, -78.8091292),
    (Int64(1995), 42.6846656, -78.8091292),
    (Int64(1996), 42.5601472, -78.894326),
    (Int64(1997), 42.71088, -78.8353436),
    (Int64(2004), 42.71088, -78.8091292),
    (Int64(2006), 42.8502016, -78.8484508),
    (Int64(2007), 42.7633088, -78.7829148),
    (Int64(2019), 42.8502016, -78.9008796),
    (Int64(2021), 42.8502016, -78.8484508),
    (Int64(2022), 42.8502016, -78.896022),
    (Int64(2024), 42.5601472, -78.82879),
    (Int64(2025), 42.6846656, -78.8353436),
    (Int64(2027), 43.3793472, -79.5300252),
    (Int64(2032), 42.71088, -78.8091292),
    (Int64(2034), 42.5404864, -78.896022),
    (Int64(2038), 42.6846656, -78.8353436),
    (Int64(2039), 42.71088, -78.8091292),
    (Int64(2040), 42.9599168, -79.2154524),
    (Int64(2046), 42.71088, -78.8091292),
    (Int64(2047), 42.71088, -78.8091292),
]
let realMeshPoints = realMeshRaw.map { NodeClusterPoint(id: $0.0, latitude: $0.1, longitude: $0.2) }
let realDefault = NodeClustering.clusters(points: realMeshPoints,
    zoom: NodeClustering.zoom(forLatitudeDelta: 0.6, viewportWidth: 430))
let realDefaultClusters = realDefault.filter { $0.count > 1 }.count
let realDefaultSingles = realDefault.filter(\.isSingle).count
let realDefaultLargest = realDefault.map(\.count).max() ?? 0
print("real-mesh default 0.6° W=430: clusters=\(realDefaultClusters) singles=\(realDefaultSingles) largest=\(realDefaultLargest) maxSharePct=\(100.0 * Double(realDefaultLargest) / Double(realMeshPoints.count))")
check(realMeshPoints.count == 149, "real-mesh fixture has 149 nodes")
check(realDefaultClusters >= 4, "real-mesh default span: ≥4 badges (got \(realDefaultClusters))")
check(realDefaultSingles >= 10, "real-mesh default span: ≥10 singles (got \(realDefaultSingles))")
check(Double(realDefaultLargest) * 2 <= Double(realMeshPoints.count),
      "real-mesh default span: no group >50% (largest \(realDefaultLargest))")
let realCity = NodeClustering.clusters(points: realMeshPoints,
    zoom: NodeClustering.zoom(forLatitudeDelta: 0.05, viewportWidth: 430))
let realCityClusters = realCity.filter { $0.count > 1 }.count
let realCitySingles = realCity.filter(\.isSingle).count
print("real-mesh city 0.05° W=430: clusters=\(realCityClusters) singles=\(realCitySingles) largest=\(realCity.map(\.count).max() ?? 0) maxSharePct=\(100.0 * Double(realCity.map(\.count).max() ?? 0) / Double(realMeshPoints.count))")
check(realCityClusters >= 2, "real-mesh city span: ≥2 badges (got \(realCityClusters))")
check(realCitySingles >= 4, "real-mesh city span: ≥4 singles (got \(realCitySingles))")
// Negative pin: the OLD formula zoom for 0.6° (log2(360/(256·0.6)) ≈ 1.229)
// merged the whole mesh into one 149-group — that output is now wrong.
let oldFormulaZoom = log2(360.0 / (256.0 * 0.6))
let oldFormulaGroups = NodeClustering.clusters(points: realMeshPoints, zoom: oldFormulaZoom)
check(oldFormulaGroups.count == 1 && oldFormulaGroups.first?.count == 149,
      "old width-less formula pinned as the bug: 1 badge / 149 nodes / 0 singles at default span")

print(failures == 0 ? "ALL_PASS" : "FAILURES=\(failures)")
exit(failures == 0 ? 0 : 1)

}
}
