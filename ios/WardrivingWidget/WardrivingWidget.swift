// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import WidgetKit
import SwiftUI

/// "Wardriving" widget — survey state mirror for the home screen and the
/// CarPlay Dashboard (iOS 26+). Glance-only: one tap opens the app; no
/// start/stop, no mode changes from any car surface. Reads the App Group
/// snapshot written by SurveyController; renders a placeholder when no
/// snapshot exists yet (fresh install, app never launched).
struct WardrivingWidget: Widget {
    let kind = "WardrivingWidget"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: WardrivingTimelineProvider()) {
            entry in
            WardrivingWidgetView(entry: entry)
        }
        .configurationDisplayName("Wardriving")
        .description("Survey state, cells scanned, and a coverage heat strip.")
        .supportedFamilies([.systemSmall, .systemMedium])
    }
}

struct WardrivingTimelineProvider: TimelineProvider {
    func placeholder(in context: Context) -> WardrivingEntry {
        WardrivingEntry(snapshot: nil, date: Date())
    }

    func getSnapshot(in context: Context, completion: @escaping (WardrivingEntry) -> Void) {
        completion(WardrivingEntry(snapshot: SurveySnapshotStore.read(), date: Date()))
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<WardrivingEntry>) -> Void) {
        // Reload on the app's publish cadence; the app also calls
        // WidgetCenter.shared.reloadAllTimelines() on state changes.
        let entry = WardrivingEntry(snapshot: SurveySnapshotStore.read(), date: Date())
        let next = Date().addingTimeInterval(60)
        completion(Timeline(entries: [entry], policy: .after(next)))
    }
}

struct WardrivingEntry: TimelineEntry {
    let snapshot: SurveySnapshot?
    let date: Date
}

struct WardrivingWidgetView: View {
    let entry: WardrivingEntry

    var body: some View {
        if let s = entry.snapshot {
            content(s)
        } else {
            VStack(alignment: .leading, spacing: 4) {
                Text("📡 Wardriving").font(.headline)
                Text("Open the app to start a survey").font(.caption)
            }
        }
    }

    private func content(_ s: SurveySnapshot) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Circle()
                    .fill(s.surveyOn ? Color.green : Color.orange)
                    .frame(width: 9, height: 9)
                Text(s.surveyOn ? "SURVEY ACTIVE" : "Idle")
                    .font(.headline)
                Spacer()
                Text(s.modeActive ? "Active TX" : "Passive").font(.caption2).foregroundStyle(.secondary)
            }
            Text("\(s.cellsScanned.formatted()) cells · \(s.newCells) new")
                .font(.subheadline)
            Text(s.nodeName.isEmpty
                 ? s.connState
                 : "\(s.nodeName) · \(s.connState)")
                .font(.caption).foregroundStyle(.secondary)
            Text(gpsLine(s)).font(.caption).foregroundStyle(.secondary)
            Spacer(minLength: 2)
            heatStrip(s.heatStrip)
        }
    }

    private func gpsLine(_ s: SurveySnapshot) -> String {
        if s.gpsAccuracyM >= 0 { return "GPS ±\(Int(s.gpsAccuracyM)) m" }
        return "GPS no fix"
    }

    private func heatStrip(_ statuses: [Int]) -> some View {
        HStack(spacing: 2) {
            ForEach(Array(statuses.enumerated()), id: \.offset) { _, status in
                RoundedRectangle(cornerRadius: 2)
                    .fill(Color(hex: SurveySnapshot.hex(forStatus: status)))
                    .frame(maxWidth: .infinity, maxHeight: 14)
            }
        }
        .frame(height: 14)
    }
}

extension Color {
    init(hex: String) {
        let hex = hex.hasPrefix("#") ? String(hex.dropFirst()) : hex
        var value: UInt64 = 0
        Scanner(string: hex).scanHexInt64(&value)
        self.init(
            red: Double((value >> 16) & 0xFF) / 255,
            green: Double((value >> 8) & 0xFF) / 255,
            blue: Double(value & 0xFF) / 255)
    }
}

#Preview(as: .systemMedium) {
    WardrivingWidget()
} timeline: {
    WardrivingEntry(snapshot: SurveySnapshot(
        surveyOn: true, modeActive: true, connState: "connected",
        nodeName: "D63A", cellsScanned: 1247, newCells: 12,
        gpsLocked: true, gpsAccuracyM: 4.2,
        heatStrip: [1, 8, 5, 6, 0, 1, 8, 10, 5, 1, 8, 5],
        updatedAt: Date().timeIntervalSince1970), date: Date())
}
