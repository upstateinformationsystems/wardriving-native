// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import Foundation
import ActivityKit

/// App-side Live Activity lifecycle for the survey (Variant C).
///
/// Glance-only: the activity mirrors survey state/counts and never starts,
/// stops, or changes survey mode — that stays on the phone. Started on
/// survey start, updated on snapshot publishes (throttled >= 5 s), ended on
/// survey stop. No interactive buttons, no text input.
@MainActor
final class SurveyLiveActivityManager {
    private var activity: Activity<SurveyActivityAttributes>?
    private var lastUpdateAt: Date?

    /// Start if survey just started and no activity is live; otherwise refresh.
    func sync(with snapshot: SurveySnapshot, force: Bool = false) {
        if !snapshot.surveyOn {
            end()
            return
        }
        if activity == nil {
            guard ActivityAuthorizationInfo().areActivitiesEnabled else { return }
            activity = try? Activity.request(
                attributes: SurveyActivityAttributes(),
                contentState: snapshot.contentState)
            lastUpdateAt = Date()
            return
        }
        let now = Date()
        guard force || lastUpdateAt == nil || now.timeIntervalSince(lastUpdateAt!) >= 5 else {
            return
        }
        lastUpdateAt = now
        Task { await activity?.update(using: snapshot.contentState) }
    }

    func end() {
        guard let current = activity else { return }
        activity = nil
        lastUpdateAt = nil
        Task { await current.end(nil, dismissalPolicy: .immediate) }
    }
}
