// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import ActivityKit
import WidgetKit
import SwiftUI

/// Survey Live Activity — glance-only mirror of survey state on the
/// Lock Screen, Dynamic Island, and the CarPlay Dashboard (iOS 26+).
/// Content per Variant C: "SURVEY ACTIVE — N new cells" while active;
/// GPS status: lock/accuracy only. CoreLocation exposes NO satellite count
/// (verified 2026-12-31: `satellites` appears nowhere in the iOS 27 SDK
/// CoreLocation headers) — the mockup's "GPS N sat" is therefore ABANDONED,
/// recorded in GATES.carplay-c-widget.md G10, and the widget/LA show
/// lock/accuracy instead of an invented number.
/// No buttons, no text input; the activity never changes survey mode.
struct SurveyLiveActivity: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: SurveyActivityAttributes.self) { context in
            let s = context.state
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Circle().fill(s.surveyOn ? Color.green : Color.orange)
                        .frame(width: 9, height: 9)
                    Text(s.surveyOn ? "SURVEY ACTIVE — \(s.newCells) new cells"
                                    : "Survey idle\(s.nodeName.isEmpty ? "" : " — \(s.nodeName) connected")")
                        .font(.headline)
                }
                Text(s.modeActive ? "Active TX · \(s.cellsScanned.formatted()) cells scanned"
                                  : "Passive monitoring · \(s.cellsScanned.formatted()) cells scanned")
                    .font(.caption)
                Text(gpsLine(s)).font(.caption).foregroundStyle(.secondary)
            }
            .padding()
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    Circle().fill(context.state.surveyOn ? Color.green : Color.orange)
                        .frame(width: 10, height: 10)
                }
                DynamicIslandExpandedRegion(.center) {
                    Text(context.state.surveyOn ? "SURVEY ACTIVE" : "Survey idle")
                        .font(.headline)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    Text("\(context.state.newCells) new").font(.caption)
                }
                DynamicIslandExpandedRegion(.bottom) {
                    Text(gpsLine(context.state)).font(.caption)
                }
            } compactLeading: {
                Circle().fill(context.state.surveyOn ? Color.green : Color.orange)
                    .frame(width: 10, height: 10)
            } compactTrailing: {
                Text("\(context.state.newCells)").font(.caption)
            } minimal: {
                Circle().fill(context.state.surveyOn ? Color.green : Color.orange)
                    .frame(width: 10, height: 10)
            }
        }
    }

    private func gpsLine(_ s: SurveyActivityAttributes.ContentState) -> String {
        if s.gpsAccuracyM >= 0 { return "GPS ±\(Int(s.gpsAccuracyM)) m" }
        return "GPS no fix"
    }
}
