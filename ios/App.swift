// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import SwiftUI

@main
struct WardrivingApp: App {
    @StateObject private var survey = SurveyController()
    @Environment(\.scenePhase) private var scenePhase

    init() {
        // TEST HOOK: must run BEFORE ContentView.onAppear reads serverBase —
        // an onAppear-ordered wipe raced with the empty-server check, so a
        // persisted server silently suppressed the first-run picker (the
        // 08:35 XCUITest failure; passed earlier only on a pristine sim).
        if CommandLine.arguments.contains("-wipeServer") {
            AppSettings().wipeForTests()
        }
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(survey)
                .onChange(of: scenePhase) { _, phase in
                    // background→resume: never reset the engine ramp
                    if phase == .active { survey.appResumedFromBackground() }
                    // leaving foreground = last guaranteed moment before iOS
                    // may freeze then kill us (session retention, 2026-11-22)
                    if phase == .background { survey.persistSessionNow() }
                }
                .onAppear {
                    //  -server=https://host:port   point the app at a specific
                    //                                server (DEV) deterministically.
                    //                                MUST run BEFORE bootstrap(): bootstrap
                    //                                loads the disk cache + starts polling
                    //                                against settings.serverBase, so setting
                    //                                it afterwards is too late.
                    if let i = CommandLine.arguments.firstIndex(of: "-server"),
                       i + 1 < CommandLine.arguments.count {
                        survey.settings.serverBase = CommandLine.arguments[i + 1]
                    }
                    survey.bootstrap()
                    // TEST HOOKS (launch-arg gated; default behavior unchanged):
                    //  -autoStartSurvey   drive ticks without UI toggling
                    //  -demoDots          paint breadcrumb-kind colors + route (no RF needed)
                    //  -testReport        queue one payload & flush → proves /api/report auth
                    if CommandLine.arguments.contains("-autoStartSurvey") {
                        survey.setSurvey(on: true)
                    }
                    if CommandLine.arguments.contains("-demoDots") {
                        survey.injectDemoDots()
                    }
                    if CommandLine.arguments.contains("-testReport") {
                        survey.testReportFlush()
                    }
                    //  -centerOn=lat,lon    ease the map camera to a coordinate so
                    //                        an XCUITest can frame a coverage cell.
                    if let i = CommandLine.arguments.firstIndex(of: "-centerOn"),
                       i + 1 < CommandLine.arguments.count {
                        let parts = CommandLine.arguments[i + 1].split(separator: ",")
                        if parts.count == 2,
                           let lat = Double(parts[0]), let lon = Double(parts[1]) {
                            survey.testCameraCenter = CLLocationCoordinate2D(latitude: lat, longitude: lon)
                        }
                    }
                    //  -wvAutoConnect     self-driven BLE test: connect to the first
                    //                     advertising Meshtastic radio (no picker tap).
                    if CommandLine.arguments.contains("-wvAutoConnect") {
                        survey.bridge.connect(identifier: "*", name: nil)
                    }
                    // Top-bar node-chip test hooks (simulator has no radio):
                    //   -wvNodeNum a29a -wvFakeConnected
                    if let i = CommandLine.arguments.firstIndex(of: "-wvNodeNum"),
                       i + 1 < CommandLine.arguments.count,
                       let hex = UInt32(CommandLine.arguments[i + 1], radix: 16) {
                        survey.nodeNumOverride = hex
                    }
                    if CommandLine.arguments.contains("-wvFakeConnected") {
                        survey.fakeConnectedForTests()
                    }
                    if let i = CommandLine.arguments.firstIndex(of: "-wvNodeShort"),
                       i + 1 < CommandLine.arguments.count {
                        survey.nodeShortOverride = CommandLine.arguments[i + 1]
                    }
                }
        }
    }
}
