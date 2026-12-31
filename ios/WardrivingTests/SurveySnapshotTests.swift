// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import XCTest

@testable import Wardriving

/// Unit tests for the Variant C widget/LA snapshot contract (pure parts):
/// heat-strip sampling and the status->hex palette mirror. The counting
/// rule (first-seen cell keys per app session) lives in SurveyController
/// and is exercised on device; the pure sampling is checked here.
final class SurveySnapshotTests: XCTestCase {

    func testSampleHeatStripEmptyAndShort() {
        XCTAssertEqual(SurveySnapshot.sampleHeatStrip([]), [])
        XCTAssertEqual(SurveySnapshot.sampleHeatStrip([1, 8, 5]), [1, 8, 5])
    }

    func testSampleHeatStripCapsAt24AndPreservesOrder() {
        let statuses = Array(0..<100)
        let sampled = SurveySnapshot.sampleHeatStrip(statuses)
        XCTAssertEqual(sampled.count, 24)
        XCTAssertEqual(sampled.first, 0)
        XCTAssertEqual(sampled.last, 95)  // (23 * 100) / 24
        XCTAssertEqual(sampled, sampled.sorted())
    }

    func testHeatHexMatchesCellPaletteDefault() {
        XCTAssertEqual(SurveySnapshot.hex(forStatus: 0), "bd2130")   // DROP
        XCTAssertEqual(SurveySnapshot.hex(forStatus: 1), "1e7e34")   // BIDIR
        XCTAssertEqual(SurveySnapshot.hex(forStatus: 5), "17a2b8")   // RX cyan
        XCTAssertEqual(SurveySnapshot.hex(forStatus: 6), "6f42c1")   // DISC
        XCTAssertEqual(SurveySnapshot.hex(forStatus: 10), "ff69b4")  // CO-TRAVEL
        XCTAssertEqual(SurveySnapshot.hex(forStatus: 99), "6c757d")  // unknown -> grey
    }

    func testSnapshotCodableRoundTrip() {
        let snap = SurveySnapshot(
            surveyOn: true, modeActive: false, connState: "connected",
            nodeName: "D63A", cellsScanned: 42, newCells: 3,
            gpsLocked: true, gpsAccuracyM: 3.5,
            heatStrip: [1, 8], updatedAt: 1234.5)
        let data = try! JSONEncoder().encode(snap)
        XCTAssertEqual(try! JSONDecoder().decode(SurveySnapshot.self, from: data), snap)
    }
}
