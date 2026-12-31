// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
// Unit harness for the iOS ladder seed/replace decision (task t_08a23705).
// Compiles with the REAL production source — pure Foundation, no app deps:
//   swiftc -O ios/Ladder.swift scripts/ladder_seed_harness.swift -o /tmp/ladder_seed && /tmp/ladder_seed
// The LadderSeedReplay below mirrors SurveyController.pollGridOnce's ladder
// block 1:1 (fetch stubbed as an injected payload; await/log elided — the
// decision structure is identical). The real block is pinned by the G3/G4 grep
// checks in GATES.ios-ladder-seed.md and the full xcodebuild (G7).
import Foundation

var failures = 0
var checks = 0
func check(_ cond: Bool, _ name: String) {
    checks += 1
    if cond { print("ok   \(name)") } else { print("FAIL \(name)"); failures += 1 }
}

// ── Android parity literals (core/.../net/Ladder.kt:25-29, read 2026-12-18) ──
// Future drift on either side must light these up: iOS Ladder.swift mirrors
// Android Ladder.DEFAULT, and the live server matched both on 2026-12-18
// (t_946754a3: {"green_set":[1,8],"name":"green_top","order":[0,10,3,2,6,7,5,9,8,1]}).
let ANDROID_KT_ORDER: [Int] = [0, 10, 3, 2, 6, 7, 5, 9, 8, 1]   // Ladder.kt:27
let ANDROID_KT_GREEN: Set<Int> = [1, 8]                          // Ladder.kt:28 (BIDIR + TEAL)

// ── G1: shipping defaults == Android Ladder.DEFAULT == live green_top ──────
check(Ladder.DEFAULT_ORDER == ANDROID_KT_ORDER, "G1a DEFAULT_ORDER == Ladder.kt:27 shipping order")
check(Ladder.DEFAULT_GREEN_SET == ANDROID_KT_GREEN, "G1b DEFAULT_GREEN_SET == Ladder.kt:28 {BIDIR,TEAL}")
check(Ladder.DEFAULT_NAME == "green_top", "G1c DEFAULT_NAME == green_top")

// ── Live-server JSON shape parses back to the defaults (round-trip) ────────
if let live = Ladder.parse(name: "green_top", order: ANDROID_KT_ORDER, greenSet: [1, 8]) {
    check(live.order == Ladder.DEFAULT_ORDER && live.greenSet == Ladder.DEFAULT_GREEN_SET,
          "G1d live /api/ladder payload round-trips to defaults")
} else {
    check(false, "G1d live /api/ladder payload round-trips to defaults")
}

// ── Android Ladder.fromJson parity: unusable payloads ⇒ nil (caller keeps) ─
check(Ladder.parse(name: "green_top", order: nil, greenSet: [1, 8]) == nil, "G3a order missing ⇒ nil (keep)")
check(Ladder.parse(name: "green_top", order: [], greenSet: [1, 8]) == nil, "G3b order empty ⇒ nil (keep — old code blanked ranks here)")
check(Ladder.parse(name: "green_top", order: ANDROID_KT_ORDER, greenSet: nil) == nil, "G3c green_set missing ⇒ nil (keep)")
if let emptyGreen = Ladder.parse(name: "green_top", order: ANDROID_KT_ORDER, greenSet: []) {
    check(emptyGreen.order == ANDROID_KT_ORDER && emptyGreen.greenSet.isEmpty,
          "G3d empty green_set array is VALID (server proves nothing green)")
} else {
    check(false, "G3d empty green_set array is VALID (server proves nothing green)")
}

// ── State machine replay of SurveyController.pollGridOnce ──────────────────
struct LadderSeedReplay {
    // == SurveyController property initializers (t_08a23705 seed)
    var ladderOrder: [Int] = Ladder.DEFAULT_ORDER
    var greenSet: Set<Int> = Ladder.DEFAULT_GREEN_SET
    var ladderFromServer = false
    var ladderFailLogged = false
    var failLogs = 0

    // Mirrors the pollGridOnce ladder block: fetch stubbed as `fetched`.
    mutating func poll(fetched: (name: String?, order: [Int]?, greenSet: [Int]?)?) {
        guard !ladderFromServer else { return }   // no refetch after first success (TTL policy = t_34d4d99a)
        let next = fetched.flatMap { Ladder.parse(name: $0.name, order: $0.order, greenSet: $0.green_set) }
        if let next = next {
            ladderOrder = next.order              // atomic pair swap, one synchronous block
            greenSet = next.greenSet
            ladderFromServer = true
        } else if !ladderFailLogged {
            ladderFailLogged = true
            failLogs += 1
        }
    }
}

// ── ACCEPTANCE 1: fetchLadder() stubbed nil ⇒ defaults survive, retry logged once ──
var s = LadderSeedReplay()
for _ in 0..<5 { s.poll(fetched: nil) }           // 5 failed polls (50 s of outage)
check(s.ladderOrder == ANDROID_KT_ORDER, "A1a nil fetch ×5 ⇒ ladderOrder == shipping order (smart-skip stays live)")
check(s.greenSet == ANDROID_KT_GREEN, "A1b nil fetch ×5 ⇒ greenSet == {1, 8} (skip-dots paint)")
check(!s.ladderFromServer, "A1c nil fetch ⇒ still retrying (first success not yet landed)")
check(s.failLogs == 1, "A1d failure logged once per launch (no 10 s spam)")

// ── Malformed payload ⇒ keep current, never blank ───────────────────────────
s.poll(fetched: ("green_top", [], [1, 8]))        // the old `l.order ?? []` blanker
check(s.ladderOrder == ANDROID_KT_ORDER && s.greenSet == ANDROID_KT_GREEN,
      "A1e empty-order payload ⇒ defaults untouched (no blank map)")

// ── ACCEPTANCE 2: successful fetch fully overrides — no default survives ────
let tealOrder: [Int] = [5, 4, 3, 2]               // hypothetical teal_top bench order
let tealGreen: [Int] = [9, 7]
s.poll(fetched: ("teal_top", tealOrder, tealGreen))
check(s.ladderFromServer, "A2a success ⇒ fromServer set (no more bootstrap fetches)")
check(s.ladderOrder == tealOrder, "A2b order fully replaced (element-wise, sequence exact)")
check(s.greenSet == Set(tealGreen), "A2c green_set fully replaced")
check(s.ladderOrder != Ladder.DEFAULT_ORDER, "A2d no default order survives")
check(s.greenSet.isDisjoint(with: Ladder.DEFAULT_GREEN_SET), "A2e no default green survives")

// ── Failure AFTER success keeps last-good (never blanks; future TTL refetch) ─
s.ladderFromServer = false                        // simulate t_34d4d99a's TTL refetch window
s.poll(fetched: nil)
check(s.ladderOrder == tealOrder && s.greenSet == Set(tealGreen),
      "A3a failed refetch after success ⇒ last-good kept (map never blanked)")
s.poll(fetched: ("teal_top", nil, nil))           // unusable payload refetch
check(s.ladderOrder == tealOrder && s.greenSet == Set(tealGreen),
      "A3b unusable refetch payload ⇒ last-good kept")

print(failures == 0 ? "ALL_PASS (\(checks) checks)" : "FAILURES: \(failures)/\(checks)")
exit(failures == 0 ? 0 : 1)