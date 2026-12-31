// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import Foundation
import ActivityKit

/// Shared survey-status mirror for the Wardriving widget extension and the
/// survey Live Activity (Variant C — CarPlay Dashboard via WidgetKit /
/// ActivityKit, NO CarPlay entitlement, NO `import CarPlay`).
///
/// The app writes a tiny Codable snapshot into the App Group container; the
/// widget extension and the Live Activity read it. The file is written with
/// `.completeUntilFirstUserAuthentication` so the widget/LA can read it while
/// the iPhone is LOCKED (CarPlay guideline: protection classes A/B —
/// Complete / CompleteUnlessOpen — are generally non-functional in CarPlay).
///
/// This file is compiled into BOTH the app target and the WardrivingWidget
/// extension target. It must stay free of app-only types (no SurveyController,
/// no ServerClient) — plain Codable data only.

enum SurveySnapshotStore {
    static let appGroupID = "group.org.wardriving.shared"
    static let fileName = "survey-snapshot.json"

    static var fileURL: URL? {
        FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroupID)?
            .appendingPathComponent(fileName)
    }

    /// Write the snapshot and set locked-accessible data protection on it.
    /// Returns false when the App Group container is unavailable (e.g. the
    /// entitlement is missing) — callers treat that as "no widget mirror".
    static func write(_ snapshot: SurveySnapshot) -> Bool {
        guard let url = fileURL,
              let data = try? JSONEncoder().encode(snapshot) else { return false }
        do {
            try data.write(to: url, options: .atomic)
        } catch { return false }
        // Locked-accessible: readable after first unlock, even while locked.
        try? FileManager.default.setAttributes(
            [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
            ofItemAtPath: url.path)
        return true
    }

    static func read() -> SurveySnapshot? {
        guard let url = fileURL,
              let data = try? Data(contentsOf: url) else { return nil }
        return try? JSONDecoder().decode(SurveySnapshot.self, from: data)
    }
}

/// The whole widget/LA data contract. Every number has a real source in
/// SurveyController (see GATES.carplay-c-widget.md definitions):
/// - cellsScanned = gridRows.count at snapshot time
/// - newCells = rows whose cell key was first seen this app-process session
/// - heatStrip = up to 24 statuses sampled evenly across gridRows
struct SurveySnapshot: Codable, Equatable {
    var surveyOn: Bool
    var modeActive: Bool          // true = active TX, false = passive
    var connState: String         // SurveyController.connState verbatim
    var nodeName: String          // AppSettings.lastNodeName ("" when unknown)
    var cellsScanned: Int
    var newCells: Int
    var gpsLocked: Bool
    var gpsAccuracyM: Double      // -1 = no fix yet
    var heatStrip: [Int]          // GridRow.status values, <= 24, evenly sampled
    var updatedAt: TimeInterval   // epoch seconds

    /// Evenly sample up to `max` statuses from a full status list. Pure and
    /// unit-testable: deterministic, preserves order, never exceeds max.
    static func sampleHeatStrip(_ statuses: [Int], max count: Int = 24) -> [Int] {
        guard !statuses.isEmpty, count > 0 else { return [] }
        guard statuses.count > count else { return statuses }
        var out: [Int] = []
        out.reserveCapacity(count)
        for i in 0..<count {
            let idx = (i * statuses.count) / count
            out.append(statuses[idx])
        }
        return out
    }

    /// Default-palette status -> hex, mirrored from CellPalette.hex
    /// (ContentView.swift, web defaultPalette). The widget paints the heat
    /// strip with this map so it matches the phone map.
    static let heatHex: [Int: String] = [
        0: "bd2130", 1: "1e7e34", 2: "fd7e14", 3: "6c757d", 5: "17a2b8",
        6: "6f42c1", 7: "20c997", 8: "0d9488", 9: "fadb14", 10: "ff69b4",
    ]

    /// Unknown status -> neutral grey (same rule as CellPalette).
    static func hex(forStatus status: Int) -> String {
        heatHex[status] ?? "6c757d"
    }
}

/// ActivityKit attributes for the survey Live Activity. Compiled into both
/// targets: the app requests/updates/ends it, the widget extension renders it.
struct SurveyActivityAttributes: ActivityAttributes {
    struct ContentState: Codable, Hashable {
        var surveyOn: Bool
        var modeActive: Bool
        var connState: String
        var nodeName: String
        var cellsScanned: Int
        var newCells: Int
        var gpsLocked: Bool
        var gpsAccuracyM: Double
    }
}

extension SurveySnapshot {
    var contentState: SurveyActivityAttributes.ContentState {
        SurveyActivityAttributes.ContentState(
            surveyOn: surveyOn, modeActive: modeActive, connState: connState,
            nodeName: nodeName, cellsScanned: cellsScanned, newCells: newCells,
            gpsLocked: gpsLocked, gpsAccuracyM: gpsAccuracyM)
    }
}
