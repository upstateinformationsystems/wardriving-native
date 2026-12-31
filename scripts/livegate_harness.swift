// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import Foundation

var failures = 0
func check(_ cond: Bool, _ name: String) {
    if cond { print("ok   \(name)") } else { print("FAIL \(name)"); failures += 1 }
}

let me: UInt32 = 0x1C09_A29A          // the 🧪 node
let other: UInt32 = 0x9107_5B18       // the server ear !91075b18

// ── gates (web handleLiveEvent parity) ─────────────────────────────────────
check(LiveGates.shouldConfirm(type: "heard", src: "rf", role: nil,
                              actorIsMe: true, listener: other, me: me),
      "t1 rf-confirmed greens")
check(!LiveGates.shouldConfirm(type: "heard", src: "app", role: nil,
                               actorIsMe: true, listener: nil, me: me),
      "self-echo (src=app) does NOT green")
check(!LiveGates.shouldConfirm(type: "heard", src: "rf", role: nil,
                               actorIsMe: false, listener: other, me: me),
      "wrong actor does NOT green")
check(LiveGates.shouldConfirm(type: "heard", src: "obs", role: "recon",
                              actorIsMe: true, listener: other, me: me),
      "t2 recon relay greens")
check(!LiveGates.shouldConfirm(type: "heard", src: "obs", role: "recon",
                               actorIsMe: true, listener: me, me: me),
      "t2 recon self-listener does NOT green")
check(LiveGates.shouldConfirm(type: "server_ack", src: "app", role: nil,
                              actorIsMe: true, listener: other, me: me),
      "t3 server_ack greens")
check(!LiveGates.shouldConfirm(type: "server_ack", src: "app", role: nil,
                               actorIsMe: true, listener: nil, me: me),
      "t3 server_ack without listener does NOT green")
check(!LiveGates.shouldConfirm(type: "tapback_direction", src: "rf", role: nil,
                               actorIsMe: true, listener: other, me: me),
      "non-confirm event types ignored")

// ── URL derivation (web WS_URL parity) ─────────────────────────────────────
check(LiveGates.liveURL("http://100.126.198.65:8000", wsPort: 8764) == "ws://100.126.198.65:8764/ws",
      "direct: raw WARD_WS_PORT from health")
check(LiveGates.liveURL("http://100.126.198.65:8000") == nil,
      "direct without ws_port: nil (REST port does NOT serve /ws)")
check(LiveGates.liveURL("https://agent.tail9b7a54.ts.net/") == "wss://agent.tail9b7a54.ts.net/ws",
      "proxy: same-origin /ws trailing-slash")
check(LiveGates.liveURL("") == nil, "empty base -> nil")

// ── dot promotion mechanics ────────────────────────────────────────────────
let dots = SessionDots()
let la = 43.0652, lo = -78.87825
let d1 = dots.add(la, lo, kind: .pending, pktId: 123)
let d2 = dots.add(42.6708, -78.89975, kind: .pending, pktId: 456)   // far cell, distinct pkt
check(dots.markServerConfirmed(pktId: 123) == 1, "exact pkt greens exactly one")
check(dots.all()[0].kind == .confirmed && dots.all()[1].kind == .pending,
      "only pkt 123 green (d1=\(dots.all()[0].kind) d2=\(dots.all()[1].kind))")
check(dots.markServerConfirmed(pktId: 123) == 0, "already-confirmed not re-counted")
check(dots.markServerConfirmed(pktId: 999) == 0, "unknown pkt greens nothing")

// cell fallback: pktId==nil -> same cell only
let _d3 = dots.add(la + 0.0002, lo + 0.0002, kind: .pending, pktId: nil)  // same cell as (la,lo)
let n = dots.markServerConfirmed(pktId: nil, lat: la + 0.0001, lon: lo + 0.0001)
check(n == 1, "cell fallback greens same-cell pkt-less dot (got \(n))")

// no pkt + no coords -> divergence guard: nothing greens
let _d4 = dots.add(42.7748, -78.92175, kind: .pending, pktId: nil)
check(dots.markServerConfirmed(pktId: nil) == 0, "pkt-less coord-less event greens nothing")

// signed pktId vs unsigned event id (KMP Int32 vs server u32)
let dots2 = SessionDots()
let big: UInt32 = 0xFFFF_FFF0
let _d5 = dots2.add(la, lo, kind: .pending, pktId: Int(Int32(bitPattern: big)))
check(dots2.markServerConfirmed(pktId: big) == 1, "signed pktId matches u32 event id")

// ── parity cell keys: match the server's served cell (containment-verified) ──
let c = SessionDots.parityCell(la, lo, size: 300)
check(c.x == -21361 && c.y == 15845, "parity key == served key: \(c)")

// ── full dot path (web parity round 2) ─────────────────────────────────────
let ad = SessionDots()
_ = ad.add(1, 1, kind: .pending, pktId: 777)
_ = ad.add(1, 1, kind: .pending, pktId: nil)
check(ad.ack(requestId: 777) != nil && ad.all()[0].kind == .acked && ad.all()[1].kind == .pending,
      "ack exact ackId wins over newer pending")
check(ad.ack(requestId: 999) != nil && ad.all()[1].kind == .acked,
      "ack falls back to newest pending when id did not stick")
let cd = SessionDots()
_ = cd.add(1, 1, kind: .pending, pktId: 5)
_ = cd.markServerConfirmed(pktId: 5)
_ = cd.ack(requestId: 5)
check(cd.all()[0].kind == .confirmed, "ack never demotes confirmed")

let st = SessionDots()
_ = st.add(1, 1, kind: .pending)
st.stampLatestPending(pktId: 4242)
check(st.all()[0].pktId == 4242, "stampLatestPending backfills ackId")

let ep = SessionDots()
let ed = ep.add(1, 1, kind: .pending)
_ = ep.add(2, 2, kind: .pending)
let expired = ep.expirePending(nowMs: ed.ts + 29_000)   // web window = 20 s + 8 s
check(expired.count == 2 && ep.all().allSatisfy { $0.kind == .drop },
      "reaper reds stale pendings and returns them for poll-timeout reports")
check(ep.expirePending(nowMs: ed.ts + 40_000).isEmpty, "expired dot not re-reported")
let ep2 = SessionDots()
let fresh = ep2.add(3, 3, kind: .pending)
check(ep2.expirePending(nowMs: fresh.ts + 5_000).isEmpty, "fresh pending survives reaper")

// web burst coalescence MOVES the dot; confirmed survives the rekindle
let mvS = SessionDots()
let mv0 = mvS.add(0, 0, kind: .pending)
let mvd = mvS.move(id: mv0.id, lat: 9, lon: 9, nowMs: 1, rekindleIfNotConfirmed: .acked)
check(mvd != nil && abs(mvd!.lat - 9) < 1e-9 && mvd!.kind == .acked,
      "move() relocates + rekindles non-confirmed (web addSkipDot/addRxDot)")
let gS = SessionDots()
let g0 = gS.add(0, 0, kind: .confirmed)
let gmv = gS.move(id: g0.id, lat: 5, lon: 5, nowMs: 1, rekindleIfNotConfirmed: .skipOther)
check(gmv != nil && gmv!.kind == .confirmed, "move() never repaints the green")
let stS = SessionDots()
let st0 = stS.add(0, 0, kind: .acked)
_ = stS.stamp(id: st0.id, pktId: 4242)
_ = stS.stamp(id: st0.id, pktId: 555)
check(stS.all().first { $0.id == st0.id }?.pktId == 4242,
      "stamp(): first ackId sticks, later ids ignored (web ackId==null rule)")
check(DotKind.skipOther.hex == DotKind.cotravel.hex, "skipOther shares web's pink bucket")

let ct = SessionDots()
_ = ct.add(la, lo, kind: .acked, pktId: 88)
_ = ct.add(42.6708, -78.89975, kind: .acked, pktId: nil)
check(ct.promoteToCoTravel(pkts: [88]) == 1 && ct.all()[0].kind == .cotravel && ct.all()[1].kind == .acked,
      "co-travel pink by pkt id only")
check(ct.promoteToCoTravelInCells(coTravelCells: [(42.6708, -78.89975, 300)]) == 1
      && ct.all()[1].kind == .cotravel, "co-travel pink by cell containment")
_ = ct.markServerConfirmed(pktId: 88)
check(ct.all()[0].kind == .confirmed, "confirmed outranks co-travel")

let ob = SessionDots()
_ = ob.add(1, 1, kind: .acked, pktId: 21)
_ = ob.add(1, 1, kind: .acked, pktId: 22)
let n2 = ob.promoteToObserved(teal: [21], yellow: [22],
                              promotions: [21: ObsPromotion(actor: 7, relay: 8, hops: 1)])
check(n2 == 2 && ob.all()[0].kind == .obsTeal && ob.all()[1].kind == .obsYellow
      && ob.all()[0].obsActor == 7 && ob.all()[0].obsRelay == 8 && ob.all()[0].obsHops == 1,
      "observer tiers teal/yellow + popup detail")
let obg = SessionDots()
_ = obg.add(1, 1, kind: .pending, pktId: 31)
_ = obg.markServerConfirmed(pktId: 31)
_ = obg.promoteToObserved(teal: [31], yellow: [], promotions: [:])
check(obg.all()[0].kind == .confirmed, "obs never demotes confirmed")

print(failures == 0 ? "ALL_PASS" : "FAILURES=\(failures)")
exit(failures == 0 ? 0 : 1)
