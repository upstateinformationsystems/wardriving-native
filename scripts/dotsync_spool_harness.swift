// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-only
// C6 harness (gates/ios-dot-sync-2026-11-25.md): DotSyncSpool logic — fold
// rules (D6), rung-raiser identity, count/time merge, cap eviction, acked
// trim, per-server partition, batch wire shape. Mirror of ios/Parity.swift
// DotSyncSpool (in-memory variant; same algorithms).
import Foundation

var failures = 0
func check(_ cond: Bool, _ name: String) {
    if cond { print("ok   \(name)") } else { print("FAIL \(name)"); failures += 1 }
}

enum DotKind: String {
    case pending, acked, heard, drop, covered, congested, cotravel, obsTeal, obsYellow, confirmed, skipOther
    var rank: Int {
        switch self {
        case .drop: return 0
        case .pending: return 1
        case .heard: return 2
        case .covered: return 3
        case .congested: return 4
        case .obsYellow: return 5
        case .obsTeal: return 6
        case .cotravel: return 7
        case .skipOther: return 8
        case .acked: return 9
        case .confirmed: return 10
        }
    }
}

struct Spool {
    static let coalesceAt = 400
    static let cap = 2_000
    var rows: [[String: Any]] = []
    var hasFolded = false
    var srv = "http://prod:8000"

    static func foldKey(_ item: [String: Any]) -> String? {
        guard let cx = (item["cellX"] as? NSNumber)?.intValue,
              let cy = (item["cellY"] as? NSNumber)?.intValue else { return nil }
        return "\(cx)_\(cy)"
    }
    static func effRank(_ item: [String: Any]) -> Int {
        if let t = (item["tier"] as? NSNumber)?.intValue { return t }
        return rank(item)
    }
    static func rank(_ item: [String: Any]) -> Int {
        DotKind(rawValue: (item["kind"] as? String) ?? "")?.rank ?? -1
    }
    static func cnt(_ item: [String: Any]) -> Int {
        Int((item["count"] as? NSNumber)?.int64Value ?? 1)
    }
    static func num(_ item: [String: Any], _ k: String) -> Int64? { (item[k] as? NSNumber)?.int64Value }
    static func ids(_ item: [String: Any]) -> [String] { (item["ackedIds"] as? [String]) ?? [] }

        static func coalesce(_ q: [[String: Any]]) -> [[String: Any]] {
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
                var carried = ids(out[slot])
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
            var headIds = ids(item)
            if !headIds.contains(itemId) { headIds.append(itemId) }
            head["ackedIds"] = headIds
            slotOf[k] = out.count
            out.append(head)
        }
        return out
    }
    static func enforceCap(_ q: [[String: Any]]) -> [[String: Any]] {
        guard q.count > cap else { return q }
        return Array(q.dropFirst(q.count - cap))
    }
    static func item(_ dotId: String, _ kind: String, cx: Int, cy: Int, first: Int64, last: Int64, count: Int = 1, server: String = "http://prod:8000", tier: Int? = nil) -> [String: Any] {
        var m: [String: Any] = ["dotId": dotId, "kind": kind, "cellX": cx, "cellY": cy, "count": count,
         "firstTs": first, "lastTs": last, "ts": last, "lat": 42.9, "lon": -78.8, "srv": server]
        if let tier { m["tier"] = tier }
        return m
    }
    mutating func enqueue(_ new: [[String: Any]]) {
        var q = rows
        for var item in new { item["srv"] = srv; q.append(item) }
        // once the spool has EVER crossed the threshold, every enqueue folds
        // (D6: a 30-min drive past 400 pending keeps folding as new dots add)
        if q.count > Spool.coalesceAt { hasFolded = true }
        rows = hasFolded ? Spool.enforceCap(Spool.coalesce(q)) : q
    }
    var pendingCount: Int { rows.filter { ($0["srv"] as? String) == srv }.count }
    mutating func markAcked(_ ackIds: [String]) {
        let gone = Set(ackIds)
        rows = rows.filter {
            if ($0["srv"] as? String) != srv { return true }
            if Spool.ids($0).isEmpty { return !gone.contains(($0["dotId"] as? String) ?? "") }
            return !Spool.ids($0).allSatisfy { gone.contains($0) }   // trim when EVERY folded id is acked
        }
    }

    // ── sync-exception band (Gregory 2026-11-27; mirror of ios/Parity.swift
    // DotSyncSpool band). `meta` stands in for the durable UserDefaults/JSON
    // band keys ("syncOk"/"stall") — a RELOAD = a new Spool over the SAME meta.
    static let exceptionThreshold = 10
    var meta: [String: Double] = [:]
    private var syncOkAt: Double { meta["syncOk"] ?? 0 }
    private var stallAt: Double? { meta["stall"] }
    private func lastSyncOkAt() -> Double { max(syncOkAt, stallAt ?? 0) }
    mutating func markSyncOk(_ now: Double) { meta["syncOk"] = now; meta.removeValue(forKey: "stall") }
    mutating func noteSyncAttempt(rows r: Int, acked: Int, now: Double) {
        if acked > 0 { markSyncOk(now); return }
        guard r > 0 else { return }
        meta["stall"] = max(stallAt ?? now, lastSyncOkAt())
    }
    mutating func resetIfDrained(_ now: Double) {
        guard let st = stallAt, syncOkAt < st else { return }
        meta.removeValue(forKey: "stall")
    }
    mutating func closeBandOnQuit() { meta.removeValue(forKey: "stall") }
    func bannerInfo(_ now: Double) -> (count: Int, minutes: Int)? {
        guard stallAt != nil else { return nil }
        let n = pendingCount
        guard n > 0, now - lastSyncOkAt() >= Double(Self.exceptionThreshold * 60) else { return nil }
        return (n, max(1, Int((now - lastSyncOkAt()) / 60)))
    }
}

// 1: below coalesceAt — no folding (D6: fold only when the spool grows)
var s = Spool()
s.enqueue((1...400).map { Spool.item("p\($0)", "heard", cx: 100, cy: 200, first: Int64($0), last: Int64($0)) })
check(s.rows.count == 400, "no fold at exactly coalesceAt (\(s.rows.count))")

// 2: one past threshold — same cell+kind folds
s.enqueue([Spool.item("p401", "heard", cx: 100, cy: 200, first: 401, last: 401)])
check(s.rows.count == 1, "fold at 401: same cell+kind collapses to 1 row (\(s.rows.count))")
check(Spool.cnt(s.rows[0]) == 401, "folded count == 401 (\(Spool.cnt(s.rows[0])))")
check(Spool.num(s.rows[0], "firstTs") == 1 && Spool.num(s.rows[0], "lastTs") == 401, "folded first/last span")

// 3: rung-raiser folds into its cell; rank rides the head's tier (identity
//    = FIRST registered row), every dot id kept for acking (ackedIds).
s.enqueue([Spool.item("p900", "acked", cx: 100, cy: 200, first: 900, last: 900)])
check(s.rows.count == 1, "rung-raiser folds into same-cell row (\(s.rows.count))")
check((s.rows[0]["dotId"] as? String) == "p1", "head identity = first registered (stable across folds)")
check(Spool.cnt(s.rows[0]) == 402, "folded count 401 + 1 (\(Spool.cnt(s.rows[0])))")
check(Spool.num(s.rows[0], "firstTs") == 1 && Spool.num(s.rows[0], "lastTs") == 900, "span covers fold")
check(Spool.ids(s.rows[0]).count == 402 && Set(Spool.ids(s.rows[0])) == Set((1...400).map { "p\($0)" } + ["p401", "p900"]), "ackedIds carries EVERY folded dot id (\(Spool.ids(s.rows[0]).count))")

// 4: higher-rung re-visit raises the head tier, keeps the first identity
s.enqueue([Spool.item("p950", "confirmed", cx: 100, cy: 200, first: 50, last: 950)])
check(s.rows.count == 1, "cell stays one row (\(s.rows.count))")
check((s.rows[0]["tier"] as? NSNumber)?.intValue == 10, "tier rides the max rank folded in (confirmed=10)")
check(Spool.cnt(s.rows[0]) == 403, "count accumulates every fold (\(Spool.cnt(s.rows[0])))")
check(Spool.num(s.rows[0], "lastTs") == 950, "last extends")
check(Spool.ids(s.rows[0]).count == 403 && Set(Spool.ids(s.rows[0])).count == 403, "ackedIds covers every dot ever folded (\(Spool.ids(s.rows[0]).count))")

// 4b: a DIFFERENT cell is its own row — folding never merges across cells
s.enqueue([Spool.item("z1", "pending", cx: 500, cy: 600, first: 1, last: 1)])
check(s.rows.count == 2, "separate cells stay separate (\(s.rows.count))")

// 4c: ack frontier — partial ack keeps a folded row; full ack trims it
s.markAcked(["p1"])
check(s.rows.count == 2 && Spool.ids(s.rows[0]).count == 403, "partial ack keeps the folded row (\(s.rows.count))")
s.markAcked((1...400).map { "p\($0)" } + ["p401", "p900", "p950"])
check(s.rows.count == 1 && (s.rows[0]["dotId"] as? String) == "z1", "fully-acked folded row trims; other server untouched")

// 5: cap eviction drops OLDEST (one cell per row so nothing folds; all rows
// share the spool's current server so they all count toward the cap)
var big: [[String: Any]] = []
for i: Int in 0..<3_000 { big.append(Spool.item("q\(i)", "pending", cx: i, cy: 0, first: Int64(i), last: Int64(i), server: "http://prod:8000")) }
// NOTE: Spool.item's DEFAULT server is "http://other:8000" — enqueue() stamps
// the live srv itself, but DIRECT rows.test rows must carry it explicitly.
var s2 = Spool()
s2.enqueue(big)
check(s2.rows.count == Spool.cap, "cap enforced at 2000 (\(s2.rows.count))")
check((s2.rows.first?["dotId"] as? String) == "q1000" && (s2.rows.last?["dotId"] as? String) == "q2999", "evicted OLDEST, kept newest")

// 6: per-server partition + acked trim
var s3 = Spool()
s3.rows = [Spool.item("a1", "heard", cx: 1, cy: 1, first: 1, last: 1, server: "http://prod:8000"),
           Spool.item("a2", "heard", cx: 2, cy: 2, first: 1, last: 1, server: "http://other:8010")]
check(s3.pendingCount == 1, "other server's rows are not pending for this one")
s3.markAcked(["a1", "a2"])
check(s3.rows.count == 1 && (s3.rows[0]["srv"] as? String) == "http://other:8010", "markAcked trims ONLY current-server ids")

// 7: wire shape (server contract) — s3 (test 6) still holds its unacked row
if let row = s3.rows.first(where: { ($0["dotId"] as? String) == "a1" }),
   let n = (row["count"] as? NSNumber)?.int64Value { check(n == 1, "NSNumber round-trip for count (\(n))") }
check(Spool.rank(["kind": "acked"]) == 9 && Spool.rank(["kind": "bogus"]) == -1, "rank mapping + unknown kind")

// ── 8: sync-exception band (banner is an EXCEPTION, Gregory 2026-11-27) ──
let T: Double = 1_000_000                       // arbitrary epoch base
var b = Spool()
b.enqueue([Spool.item("d1", "heard", cx: 7, cy: 7, first: 1, last: 1)])

// 8a: a failed cycle BEFORE the threshold stays silent (the old bug's fix)
b.noteSyncAttempt(rows: 1, acked: 0, now: T + 300)          // stall anchored T+300
check(b.bannerInfo(T + 300 + 540) == nil, "no banner before 10 cycles (\(String(describing: b.bannerInfo(T + 300 + 540))))")
if let x = b.bannerInfo(T + 300 + 600) { check(x.minutes == 10, "banner opens at cycle 10 (~\(x.minutes) min)") }
else { check(false, "banner opens at cycle 10") }

// 8b: an EMPTY probe never escalates (no backlog / route closed ≠ cycle).
// Fresh spool, no band open: a rows==0 call must not ANCHOR a stall, even
// when the clock already sits far past any threshold window.
var e1 = Spool()
e1.enqueue([Spool.item("g1", "heard", cx: 12, cy: 12, first: 1, last: 1)])
e1.noteSyncAttempt(rows: 0, acked: 0, now: T + 90_000)
check(e1.bannerInfo(T + 90_000) == nil, "empty probe inert: never anchors a stall")

// 8c: a fresh band fires exactly at its 10th minute, one second early = silent
var c1 = Spool()
c1.enqueue([Spool.item("e1", "heard", cx: 6, cy: 6, first: 1, last: 1)])
c1.noteSyncAttempt(rows: 1, acked: 0, now: T)
check(c1.bannerInfo(T + 599) == nil, "silent one second short of 10 min")
if let x = c1.bannerInfo(T + 600) { check(x.count == 1 && x.minutes == 10, "banner at exactly 10 cycles: ~10 min (\(x.minutes))") }
else { check(false, "banner at exactly 10 cycles") }

// 8d: durable across relaunch WITHOUT a quit hook (jetsam keeps the honest age)
var b2 = Spool(); b2.rows = b.rows; b2.meta = b.meta
if let x = b2.bannerInfo(T + 3_900) { check(x.minutes == 60, "stall age survives a hook-less kill (~\(x.minutes) min)") }
else { check(false, "stall survives a hook-less kill") }

// 8d-quit: a quit that CAN run the hook closes the counted band (offline-
// spooled rows never counted as failed cycles; band re-opens fresh next boot)
var bq = Spool(); bq.rows = b.rows; bq.meta = b.meta
bq.closeBandOnQuit()
var b5 = Spool(); b5.rows = bq.rows; b5.meta = bq.meta
check(b5.bannerInfo(T + 3_600) == nil, "quit hook closes the band (fresh ~10-min window next boot)")
b5.noteSyncAttempt(rows: 1, acked: 0, now: T + 3_700)   // first real failure after reboot
check(b5.bannerInfo(T + 3_700 + 540) == nil, "reboot band needs its own 10 cycles")
if let x = b5.bannerInfo(T + 3_700 + 600) { check(x.minutes == 10, "reboot band fires fresh at ~10 min (\(x.minutes))") }
else { check(false, "reboot band fires fresh at ~10 min") }

// 8e: first ack CLOSES the exception (band + counted cycles gone)
b2.markAcked(["d1"]); b2.noteSyncAttempt(rows: 1, acked: 1, now: T + 3_660)
check(b2.bannerInfo(T + 7_200) == nil, "ack closes the band")

// 8f: band re-anchors at the LAST ack, not the ancient first failure
b2.enqueue([Spool.item("d2", "pending", cx: 8, cy: 8, first: 2, last: 2)])
b2.noteSyncAttempt(rows: 1, acked: 0, now: T + 3_720)       // fresh failure
check(b2.bannerInfo(T + 3_720 + 540) == nil, "new band hasn't run its 10 cycles yet")
if let x = b2.bannerInfo(T + 3_720 + 600) { check(x.minutes == 10, "minutes count from the LAST ACK (\(x.minutes))") }
else { check(false, "band re-anchors at last ack") }

// 8g: no-ack-ever anchors at the FIRST failure (offline boot honesty)
var b3 = Spool()
b3.enqueue([Spool.item("x1", "heard", cx: 9, cy: 9, first: 1, last: 1)])
b3.noteSyncAttempt(rows: 1, acked: 0, now: T)
b3.noteSyncAttempt(rows: 1, acked: 0, now: T + 5_400)       // many cycles, none acked
if let x = b3.bannerInfo(T + 600) { check(x.minutes == 10, "never-acked band counts from FIRST failure (\(x.minutes))") }
else { check(false, "never-acked band anchors at first failure") }

// 8h: drained spool ends the band; a fresh backlog starts its OWN window
b3.markAcked(["x1"])
b3.resetIfDrained(T + 660)
b3.enqueue([Spool.item("y1", "pending", cx: 10, cy: 10, first: 3, last: 3)])
check(b3.bannerInfo(T + 660 + 600) == nil, "post-drain backlog starts a fresh band")

// 8i: drained band stays closed even while an ack-posted later (resetIfDrained
// never reopens what an ack already closed)
var b4 = Spool()
b4.enqueue([Spool.item("k1", "pending", cx: 11, cy: 11, first: 1, last: 1)])
b4.noteSyncAttempt(rows: 1, acked: 0, now: T)
b4.markSyncOk(T + 300)
b4.resetIfDrained(T + 360)
check(b4.bannerInfo(T + 10_000) == nil, "ack-closed band: drained reset is a no-op")

print(failures == 0 ? "ALL_PASS" : "FAILURES=\(failures)")
exit(failures == 0 ? 0 : 1)
