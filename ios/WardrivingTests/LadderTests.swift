// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import XCTest

@testable import Wardriving

/// Unit tests for the iOS ladder fallback / refetch / no-blank contract
/// (t_ece69f0e, building on t_08a23705 seeding + t_34d4d99a refetch).
///
/// These drive `LadderState` — the pure value type SurveyController delegates
/// every ladder decision to — so a fetch failure, a TTL expiry, a reconnect
/// and a server hot-switch are exercised without a radio or a network.
/// A failed fetch is modelled exactly as ServerClient.fetchLadder models it:
/// `nil` (transport error / timeout / undecodable payload all collapse to
/// nil in fetchLadder); an *unusable* payload is modelled as a non-nil
/// fetch whose fields fail Ladder.parse.
final class LadderTests: XCTestCase {

    // MARK: - 1. Fallback parity

    /// Parity constants — cross-reference Android
    /// core/src/main/kotlin/org/wardriving/core/net/Ladder.kt:25-29
    /// (Ladder.DEFAULT: name="green_top", order=[0,10,3,2,6,7,5,9,8,1],
    /// greenSet=setOf(1,8)). If Android's DEFAULT changes, change these
    /// constants and this test together — drift must fail loudly here.
    func testDefaultsMatchAndroidParity() {
        XCTAssertEqual(Ladder.DEFAULT_ORDER, [0, 10, 3, 2, 6, 7, 5, 9, 8, 1])
        XCTAssertEqual(Ladder.DEFAULT_GREEN_SET, [1, 8])
        XCTAssertEqual(Ladder.DEFAULT_NAME, "green_top")
        XCTAssertEqual(LadderState.bootstrap.order, Ladder.DEFAULT_ORDER)
        XCTAssertEqual(LadderState.bootstrap.greenSet, Ladder.DEFAULT_GREEN_SET)
        XCTAssertNil(LadderState.bootstrap.lastSuccessfulFetchAt)
    }

    /// nil / error / timeout all surface as a nil fetch: the bootstrap
    /// defaults must survive untouched (map never blanked).
    func testFailedFetchKeepsDefaults() {
        var state = LadderState.bootstrap
        XCTAssertTrue(state.beginFetch(now: Date(), force: false),
                      "bootstrap (no success yet) must fetch")
        XCTAssertFalse(state.completeFetch(name: nil, order: nil, greenSet: nil),
                       "nil fetch (error/timeout) must not apply")
        XCTAssertEqual(state.order, [0, 10, 3, 2, 6, 7, 5, 9, 8, 1])
        XCTAssertEqual(state.greenSet, [1, 8])
        XCTAssertNil(state.lastSuccessfulFetchAt,
                     "a failure must not advance the success timestamp")
        XCTAssertFalse(state.fetchInFlight)

        // Unusable payloads (present fetch, bad fields) also keep defaults.
        for (label, order, greenSet) in [
            ("empty order", [Int](), [1, 8] as [Int]?),
            ("missing order", nil as [Int]?, [1, 8] as [Int]?),
            ("missing green_set", [0, 10, 3, 2, 6, 7, 5, 9, 8, 1] as [Int]?, nil as [Int]?),
        ] {
            var s = LadderState.bootstrap
            _ = s.beginFetch(now: Date(), force: false)
            XCTAssertFalse(s.completeFetch(name: "green_top", order: order, greenSet: greenSet),
                           "\(label) must not apply")
            XCTAssertEqual(s.order, Ladder.DEFAULT_ORDER, label)
            XCTAssertEqual(s.greenSet, Ladder.DEFAULT_GREEN_SET, label)
            XCTAssertNil(s.lastSuccessfulFetchAt, label)
        }
    }

    // MARK: - 2. Smart-skip behaviour under fallback

    /// With the default ladder in place, a covered/green status (BIDIR 1,
    /// TEAL 8) is green and ranks at the top; CO_TRAVEL (10) and RX (6) are
    /// NOT proven green. This is the fallback smart-skip contract: green
    /// cells suppress further pings instead of being re-pinged at the floor.
    func testSmartSkipUnderFallback() {
        let state = LadderState.bootstrap
        XCTAssertTrue(state.isGreen(1), "BIDIR is green under the default ladder")
        XCTAssertTrue(state.isGreen(8), "TEAL is green under the default ladder")
        XCTAssertFalse(state.isGreen(10), "CO_TRAVEL is skip-like, not proven")
        XCTAssertFalse(state.isGreen(6), "RX (cyan) is not proven")
        XCTAssertFalse(state.isGreen(0), "DROP is not green")
        XCTAssertEqual(state.rank(of: 1), 9, "BIDIR ranks last (highest)")
        XCTAssertEqual(state.rank(of: 8), 8)
        XCTAssertEqual(state.rank(of: 10), 1, "CO_TRAVEL sits just above DROP")
        XCTAssertEqual(state.rank(of: 0), 0)
        XCTAssertEqual(state.rank(of: 99), 0, "unknown status ranks 0")
    }

    // MARK: - 3. Refetch

    /// A second fetch returning a different order/green_set (a teal_top-style
    /// hot-switch) is applied after the first success, via TTL expiry.
    func testRefetchViaTTLExpiry() {
        var state = LadderState.bootstrap
        _ = state.beginFetch(now: Date(), force: false)
        XCTAssertTrue(state.completeFetch(name: "green_top",
                                          order: [0, 10, 3, 2, 6, 7, 5, 9, 8, 1],
                                          greenSet: [1, 8]))
        XCTAssertEqual(state.greenSet, [1, 8])

        // Inside the TTL window: no refetch.
        XCTAssertFalse(state.beginFetch(now: Date().addingTimeInterval(-1), force: false),
                       "fresh success must not refetch inside the TTL")
        // At/after TTL expiry: refetch, and the new payload replaces both fields.
        XCTAssertTrue(state.beginFetch(now: Date().addingTimeInterval(Ladder.REFRESH_TTL), force: false),
                      "TTL-expired ladder must refetch")
        XCTAssertTrue(state.completeFetch(name: "teal_top",
                                          order: [0, 10, 3, 2, 6, 7, 5, 9, 1, 8],
                                          greenSet: [8]))
        XCTAssertEqual(state.order, [0, 10, 3, 2, 6, 7, 5, 9, 1, 8])
        XCTAssertEqual(state.greenSet, [8])
        XCTAssertFalse(state.isGreen(1), "teal_top drops BIDIR from the green set")
        XCTAssertTrue(state.isGreen(8))
    }

    /// Reconnect (force) refetches regardless of a fresh TTL, and a pending
    /// force flag is consumed by the next fetch that starts.
    func testRefetchViaReconnectForce() {
        var state = LadderState.bootstrap
        _ = state.beginFetch(now: Date(), force: false)
        XCTAssertTrue(state.completeFetch(name: "green_top",
                                          order: Ladder.DEFAULT_ORDER,
                                          greenSet: [1, 8]))
        XCTAssertTrue(state.beginFetch(now: Date(), force: true),
                      "reconnect force must refetch inside the TTL")
        XCTAssertTrue(state.completeFetch(name: "teal_top",
                                          order: [0, 10, 3, 2, 6, 7, 5, 9, 1, 8],
                                          greenSet: [8]))
        XCTAssertEqual(state.greenSet, [8])

        // Pending force flag (set while idle) is honoured by the next begin.
        var flagged = LadderState.bootstrap
        _ = flagged.beginFetch(now: Date(), force: false)
        XCTAssertTrue(flagged.completeFetch(name: "green_top",
                                            order: Ladder.DEFAULT_ORDER, greenSet: [1, 8]))
        flagged.refreshForced = true
        XCTAssertTrue(flagged.beginFetch(now: Date(), force: false),
                      "a pending reconnect force must bypass the TTL")
        XCTAssertFalse(flagged.refreshForced, "force flag is consumed on start")
    }

    /// No refetch inside the TTL window, and the pure policy agrees:
    /// never-succeeded → fetch, fresh → no, at-TTL → yes, force → yes.
    func testNoRefetchInsideTTL() {
        XCTAssertEqual(Ladder.REFRESH_TTL, 300, "TTL ceiling is 5 min")
        let t0 = Date()
        XCTAssertTrue(Ladder.shouldRefetch(lastSuccessfulFetchAt: nil, now: t0, force: false))
        XCTAssertFalse(Ladder.shouldRefetch(lastSuccessfulFetchAt: t0,
                                            now: t0.addingTimeInterval(299), force: false))
        XCTAssertTrue(Ladder.shouldRefetch(lastSuccessfulFetchAt: t0,
                                           now: t0.addingTimeInterval(300), force: false))
        XCTAssertTrue(Ladder.shouldRefetch(lastSuccessfulFetchAt: t0, now: t0, force: true))
    }

    /// Two concurrent callers coalesce: the second beginFetch while a fetch
    /// is in flight is refused (even forced), and completion re-arms.
    func testConcurrentFetchesCoalesced() {
        var state = LadderState.bootstrap
        XCTAssertTrue(state.beginFetch(now: Date(), force: false))
        XCTAssertFalse(state.beginFetch(now: Date(), force: false),
                       "second caller must coalesce while a fetch is in flight")
        XCTAssertFalse(state.beginFetch(now: Date(), force: true),
                       "even a forced caller coalesces while in flight")
        XCTAssertTrue(state.completeFetch(name: "green_top",
                                          order: Ladder.DEFAULT_ORDER, greenSet: [1, 8]))
        XCTAssertFalse(state.fetchInFlight)
        XCTAssertTrue(state.beginFetch(now: Date(), force: true),
                      "after completion a new fetch may start")
    }

    // MARK: - 4. No regression

    /// A successful fetch fully overrides the defaults: no default value
    /// survives (order AND green set both come from the new payload).
    func testSuccessfulFetchFullyOverridesDefaults() {
        var state = LadderState.bootstrap
        _ = state.beginFetch(now: Date(), force: false)
        XCTAssertTrue(state.completeFetch(name: "teal_top",
                                          order: [0, 10, 3, 2, 6, 7, 5, 9, 1, 8],
                                          greenSet: [8]))
        XCTAssertNotEqual(state.order, Ladder.DEFAULT_ORDER)
        XCTAssertNotEqual(state.greenSet, Ladder.DEFAULT_GREEN_SET)
        XCTAssertEqual(state.order, [0, 10, 3, 2, 6, 7, 5, 9, 1, 8])
        XCTAssertEqual(state.greenSet, [8])
        XCTAssertNotNil(state.lastSuccessfulFetchAt)
    }

    /// A failed fetch after a successful fetch leaves the last-good values
    /// and the success timestamp — the map is never blanked.
    func testFailedFetchAfterSuccessKeepsLastGood() {
        var state = LadderState.bootstrap
        _ = state.beginFetch(now: Date(), force: false)
        XCTAssertTrue(state.completeFetch(name: "teal_top",
                                          order: [0, 10, 3, 2, 6, 7, 5, 9, 1, 8],
                                          greenSet: [8]))
        let goodOrder = state.order, goodGreen = state.greenSet
        let goodAt = state.lastSuccessfulFetchAt
        XCTAssertNotNil(goodAt)

        _ = state.beginFetch(now: Date(), force: true)
        XCTAssertFalse(state.completeFetch(name: nil, order: nil, greenSet: nil))
        XCTAssertEqual(state.order, goodOrder, "failure must not blank the order")
        XCTAssertEqual(state.greenSet, goodGreen, "failure must not blank the green set")
        XCTAssertEqual(state.lastSuccessfulFetchAt, goodAt,
                       "failure must not advance the success timestamp")
        XCTAssertFalse(state.order.isEmpty)
        XCTAssertFalse(state.greenSet.isEmpty)
    }

    /// Parse contract (Android Ladder.fromJson parity): empty green_set is a
    /// VALID payload (server proves nothing green); only missing fields reject.
    func testParseRejectsUnusableButAcceptsEmptyGreenSet() {
        XCTAssertNil(Ladder.parse(name: "x", order: nil, greenSet: [1]))
        XCTAssertNil(Ladder.parse(name: "x", order: [], greenSet: [1]))
        XCTAssertNil(Ladder.parse(name: "x", order: [0], greenSet: nil))
        let parsed = Ladder.parse(name: "none_top", order: [0, 10], greenSet: [])
        XCTAssertNotNil(parsed)
        XCTAssertEqual(parsed?.greenSet, Set<Int>())
    }
}

/// Status 11 (STD, t_1ea568ab): palette paint + ladder orthogonality.
final class StatusPaletteMirrorTests: XCTestCase {

    func testSTDIs9db4c0InAllFivePalettes() {
        for name in StatusPaletteMirror.names {
            XCTAssertEqual(StatusPaletteMirror.palettes[name]?[11], "9db4c0",
                           "palette \(name) missing STD")
            XCTAssertEqual(StatusPaletteMirror.hex(status: 11, palette: name), "9db4c0",
                           "palette \(name) must paint STD, not the grey fallback")
        }
        // Distinct from DEAD (3) grey in the default palette.
        XCTAssertNotEqual(StatusPaletteMirror.hex(status: 11, palette: "default"),
                          StatusPaletteMirror.hex(status: 3, palette: "default"))
    }

    func testSTDIsNotALadderRung() {
        // rank falls back to 0 and isGreen(11) is false — STD is paint-only,
        // never proven / never a dot-confirmation rung.
        XCTAssertEqual(LadderState.bootstrap.rank(of: 11), 0)
        XCTAssertFalse(LadderState.bootstrap.isGreen(11))
    }
}
