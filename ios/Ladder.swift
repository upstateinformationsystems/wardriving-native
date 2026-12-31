// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import Foundation

/// iOS mirror of Android core/src/main/kotlin/org/wardriving/core/net/Ladder.kt.
/// The ladder is SERVER-AUTHORITATIVE: GET /api/ladder returns
/// {"green_set":[1,8],"name":"green_top","order":[0,10,3,2,6,7,5,9,8,1]} and
/// the server may ship teal_top instead — hard-coded values are BOOTSTRAP
/// ONLY (Android Ladder.DEFAULT parity) and the first successful fetch fully
/// replaces them. A failed or unusable fetch must NEVER blank the map: the
/// caller keeps its current (default or last-good) ladder.
enum Ladder {

    /// Shipping default = green_top (Ladder.kt:25-29 parity; live-verified
    /// MATCH on PROD + DEV tiers 2026-12-18, task t_946754a3).
    /// Rank order: DROP < CO_TRAVEL(skip) < DEAD/TX/DISC/TRACE < RX < YELLOW
    /// < TEAL < GREEN. Status 10 (CO_TRAVEL) sits at rank 1 — just above DROP
    /// and below every real observation — because it is skip-like: it must
    /// never outrank a cell that was actually heard.
    static let DEFAULT_ORDER: [Int] = [0, 10, 3, 2, 6, 7, 5, 9, 8, 1]

    /// BIDIR(1) + TEAL(8) — RX(cyan) and CO_TRAVEL(10) are NOT proven.
    static let DEFAULT_GREEN_SET: Set<Int> = [1, 8]

    static let DEFAULT_NAME = "green_top"

    /// Max age of a successful server ladder before the poll loop refetches
    /// it (t_34d4d99a): a WARD_LADDER hot-switch (e.g. bench teal_top) must
    /// become visible on iOS without killing and restarting the app. 300 s
    /// (5 min) is the ceiling — a reconnect forces a fetch regardless.
    static let REFRESH_TTL: TimeInterval = 300

    /// Refresh policy (pure, unit-testable): fetch when forced (radio
    /// (re)connect / session (re)start), when no fetch has ever succeeded
    /// (bootstrap — defaults keep the map alive meanwhile), or when the
    /// last SUCCESSFUL fetch is REFRESH_TTL old. Failures never advance
    /// the timestamp, so a failed fetch cannot starve the next retry.
    static func shouldRefetch(lastSuccessfulFetchAt: Date?, now: Date, force: Bool) -> Bool {
        if force { return true }
        guard let last = lastSuccessfulFetchAt else { return true }
        return now.timeIntervalSince(last) >= REFRESH_TTL
    }

    /// Parse a /api/ladder payload — Android Ladder.fromJson parity
    /// (Ladder.kt:32-43): nil when order is missing/empty or green_set is
    /// missing (anything unexpected ⇒ the caller keeps its current ladder; a
    /// bad payload must never blank the map). An EMPTY green_set array is a
    /// VALID payload (the server genuinely proves nothing green) — only a
    /// MISSING field is not. A non-nil result carries BOTH fields from the
    /// SAME payload: the caller assigns them in one synchronous block, so
    /// rank/green lookups never straddle two ladders.
    static func parse(name: String?, order: [Int]?, greenSet: [Int]?) -> (order: [Int], greenSet: Set<Int>)? {
        guard let order = order, !order.isEmpty, let greenSet = greenSet else { return nil }
        return (order: order, greenSet: Set(greenSet))
    }
}

/// Fetch bookkeeping + current ladder view, as one value type so the refresh
/// policy (TTL / force / coalescing / never-blank) is unit-testable without a
/// SurveyController or a radio (t_ece69f0e). SurveyController owns one
/// LadderState and delegates every ladder decision to it — the tests exercise
/// the production code path, not a parallel reimplementation.
struct LadderState: Equatable {
    var order: [Int]
    var greenSet: Set<Int>
    var lastSuccessfulFetchAt: Date?
    var fetchInFlight = false
    var refreshForced = false

    /// Bootstrap view: the shipping green_top defaults (Ladder.kt:25-29
    /// parity) until the first successful fetch replaces them.
    static var bootstrap: LadderState {
        LadderState(order: Ladder.DEFAULT_ORDER, greenSet: Ladder.DEFAULT_GREEN_SET,
                    lastSuccessfulFetchAt: nil)
    }

    /// Rank of a status under the current ladder: its index in `order`,
    /// 0 when absent (same rule as SurveyController's rank derivation).
    func rank(of status: Int) -> Int32 { Int32(order.firstIndex(of: status) ?? 0) }

    /// Whether a status counts as proven/green under the current ladder.
    func isGreen(_ status: Int) -> Bool { greenSet.contains(status) }

    /// Start a fetch if the policy allows one: forced (radio (re)connect),
    /// never-yet-succeeded, or TTL-expired. A fetch already in flight
    /// coalesces (returns false). Consumes a pending force flag only when a
    /// fetch actually starts.
    mutating func beginFetch(now: Date, force: Bool) -> Bool {
        guard !fetchInFlight else { return false }
        guard Ladder.shouldRefetch(lastSuccessfulFetchAt: lastSuccessfulFetchAt,
                                   now: now, force: force || refreshForced) else { return false }
        refreshForced = false
        fetchInFlight = true
        return true
    }

    /// Complete a fetch attempt. A parseable payload replaces BOTH fields
    /// atomically and advances the success timestamp; anything else (nil
    /// fetch — error/timeout — or an unusable payload) leaves every field,
    /// including the timestamp, untouched, so the current (default or
    /// last-good) ladder stays live and the next poll retries. Returns
    /// whether the fetch was applied.
    @discardableResult
    mutating func completeFetch(name: String?, order: [Int]?, greenSet: [Int]?) -> Bool {
        fetchInFlight = false
        guard let next = Ladder.parse(name: name, order: order, greenSet: greenSet) else {
            return false
        }
        self.order = next.order
        self.greenSet = next.greenSet
        lastSuccessfulFetchAt = Date()
        return true
    }
}