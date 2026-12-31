// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import XCTest

/// Region-picker acceptance (Gregory 2026-11-07: "Selecting one of the regions
/// does not configure settings for that region and there is no way to cancel
/// other than closing the app"). Drives the REAL UI over the live directory:
///  1. first run presents the picker and Cancel dismisses it to the main UI;
///  2. selecting the DEV region configures it (server label = DEV, persists
///     across relaunch — no picker on second start);
///  3. leaves the app back on BUF for whatever runs next.
final class ServerPickerUITests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        super.setUp()
        continueAfterFailure = false
        // Location prompt can interrupt at any moment (fresh sim installs):
        // answer it so assertions aren't raced by the system alert.
        addUIInterruptionMonitor(withDescription: "Location permission") { alert in
            let allow = alert.buttons["Allow While Using App"]
            if allow.exists { allow.tap(); return true }
            let once = alert.buttons["Allow Once"]
            if once.exists { once.tap(); return true }
            return false
        }
        app = XCUIApplication()
        app.launchArguments = ["-wipeServer"]
        app.launch()
    }

    private func shot(_ name: String) {
        let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    private var title: XCUIElement {
        app.navigationBars["Choose a server"]
    }

    func testPickerCancelAndRegionSelect() throws {
        // 1) first run: picker shown WITH a Cancel affordance
        XCTAssertTrue(title.waitForExistence(timeout: 8), "first-run picker did not present")
        shot("picker-first-run")
        let cancel = app.navigationBars.buttons["Cancel"]
        XCTAssertTrue(cancel.exists, "picker has no Cancel button")
        cancel.tap()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 5))
        XCTAssertFalse(title.waitForExistence(timeout: 2), "picker snapped back after Cancel")
        shot("after-cancel")

        // 2) select DEV from the live directory (re-open via the drawer row)
        reopenPicker()
        XCTAssertTrue(title.waitForExistence(timeout: 8), "drawer did not re-open the picker")
        // the directory is data-driven; DEV row renders as "DEV — …" cell
        let devCell = app.cells.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'DEV —'")).firstMatch
        XCTAssertTrue(devCell.waitForExistence(timeout: 10), "DEV region row absent from live directory")
        // Tap the row text: hit-testing routes it to the enclosing button cell.
        devCell.tap()
        shot("after-dev-tap")
        // Success = cover dismisses itself (onConnected); failure leaves an
        // error section up top — surface it in the assertion if so.
        let gone = NSPredicate(format: "exists == false")
        expectation(for: gone, evaluatedWith: title)
        waitForExpectations(timeout: 25)
        shot("picker-dismissed-after-connect")

        // 3) configured: the drawer's Server row reads DEV, and relaunch does
        //    NOT re-present the picker (settings really persisted).
        openDrawer()
        let serverRow = app.staticTexts.matching(NSPredicate(format: "label == 'DEV'")).firstMatch
        XCTAssertTrue(serverRow.waitForExistence(timeout: 5), "server label did not become DEV")
        closeDrawer()

        app.terminate()
        // XCUIApplication reuses launchArguments across launch() — clear them
        // or -wipeServer (now applied in App.init, BEFORE the empty-server
        // check) wipes the very state this step asserts persisted.
        app.launchArguments = []
        app.launch()  // persisted state must stick
        XCTAssertFalse(title.waitForExistence(timeout: 5), "picker re-presented despite persisted server")
        shot("relaunch-persisted")

        // 4) tidy: roam home to BUF for subsequent runs
        reopenPicker()
        XCTAssertTrue(title.waitForExistence(timeout: 8))
        let bufText = app.cells.staticTexts.matching(
            NSPredicate(format: "label BEGINSWITH 'BUF —'")).firstMatch
        XCTAssertTrue(bufText.waitForExistence(timeout: 10))
        bufText.tap()
        expectation(for: gone, evaluatedWith: title)
        waitForExpectations(timeout: 25)
        shot("back-on-buf")
    }

    // t_9176b618: user-managed custom servers. Add BUF by hand (it is also a
    // directory entry — custom list is separate), relabel it, prove it
    // survives a relaunch (retain), then remove it. Add must NOT switch
    // serverBase, so the picker stays up after Add.
    func testCustomServerAddRetainRenameRemove() throws {
        XCTAssertTrue(title.waitForExistence(timeout: 8), "first-run picker did not present")
        let url = "https://agent.tail9b7a54.ts.net"
        let field = app.textFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 5), "manual address field missing")
        field.tap()
        field.typeText(url)
        shot("after-type")
        XCTAssertTrue((field.value as? String ?? "").contains(url), "manual field did not accept typed URL: \(field.value ?? "nil")")
        app.buttons["customAddButton"].tap()
        shot("after-add-tap")
        // Diagnose which branch failed if the row never appears: error banner
        // text distinguishes unreachable vs grid-mismatch vs invalid-scheme.
        let row = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", url)).firstMatch
        if !row.waitForExistence(timeout: 70) {
            let banners = ["Not a Wardriving server", "grid parameters", "must start with https"]
            let seen = banners.filter { app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", $0)).firstMatch.exists }
            XCTFail("custom row did not appear after Add; error banners seen: \(seen)")
        }
        XCTAssertTrue(title.exists, "Add switched servers — picker should have stayed up")
        shot("custom-added")

        // Rename via the row's Rename button: a sheet (not the old .alert)
        // with an editable label field. Cancel first (no change), then
        // clear+Save (error must render INSIDE the sheet and it must stay
        // open), then a real rename.
        app.buttons["custom-rename-\(url)"].tap()
        // The sheet's TextField is not firstMatch: the picker's manual
        // address field is also in the tree (value = the typed URL). Wait
        // for the sheet, then pick the TextField whose value is the
        // prefilled label instead.
        XCTAssertTrue(app.navigationBars["Rename server"].waitForExistence(timeout: 5), "rename sheet did not present")
        var labelField = app.textFields.firstMatch
        for candidate in app.textFields.allElementsBoundByIndex {
            if (candidate.value as? String ?? "").isEmpty == false
                && (candidate.value as? String ?? "") != url {
                labelField = candidate
                break
            }
        }
        XCTAssertTrue(labelField.waitForExistence(timeout: 5), "rename sheet did not present")
        shot("rename-sheet-open")
        let prefilled = (labelField.value as? String ?? "")
        XCTAssertFalse(prefilled.isEmpty, "rename sheet did not prefill the current label")
        labelField.tap()
        clearField(labelField)
        // XCUITest reports the placeholder ("Label") as value when the
        // field is empty — either that or "" proves the clear worked.
        let afterClear = (labelField.value as? String ?? "")
        XCTAssertTrue(afterClear.isEmpty || afterClear == "Label", "clearField did not empty the field (value: \(labelField.value ?? "nil"))")
        app.buttons["Save"].tap()
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "Label must not be empty")).firstMatch.waitForExistence(timeout: 3),
                      "empty-label error did not render in the rename sheet")
        XCTAssertTrue(labelField.exists, "rename sheet dismissed on empty-label Save (must stay open)")
        shot("rename-empty-error-stays-open")
        labelField.tap()
        labelField.typeText("My Test Server")
        app.buttons["Save"].tap()
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "My Test Server")).firstMatch.waitForExistence(timeout: 5), "rename did not render")

        // Cancel path: reopen, edit, Cancel — the saved label must not change.
        app.buttons["custom-rename-\(url)"].tap()
        XCTAssertTrue(labelField.waitForExistence(timeout: 5), "rename sheet did not re-present")
        labelField.tap()
        clearField(labelField)
        labelField.typeText("Should Not Stick")
        // Two Cancel buttons exist (picker nav bar behind the sheet + sheet
        // toolbar) — address the sheet's by its navigation bar.
        app.navigationBars["Rename server"].buttons["Cancel"].tap()
        XCTAssertFalse(labelField.waitForExistence(timeout: 2), "rename sheet did not dismiss on Cancel")
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "My Test Server")).firstMatch.exists,
                      "Cancel changed the label")

        app.terminate()
        app.launchArguments = []
        app.launch()
        XCTAssertTrue(title.waitForExistence(timeout: 8), "picker did not re-present (serverBase still empty)")
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "My Test Server")).firstMatch.waitForExistence(timeout: 8),
                      "custom server did not survive relaunch")
        shot("custom-retained-after-relaunch")

        // Remove: row + its stored credential go; the row must disappear.
        app.buttons["custom-remove-\(url)"].tap()
        XCTAssertFalse(app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "My Test Server")).firstMatch.waitForExistence(timeout: 3),
                       "custom server row survived removal")
        shot("custom-removed")
    }

    /// Delete every character currently in a focused text field (prefilled
    /// on sheet open). The simulator has no on-screen Keyboard element
    /// (hardware keyboard connected), so backspaces are injected via
    /// typeText instead of tapping a delete key.
    private func clearField(_ field: XCUIElement) {
        let current = (field.value as? String ?? "")
        guard !current.isEmpty else { return }
        field.typeText(String(repeating: "\u{8}", count: current.count))
    }

    // MARK: drawer plumbing (mirrors WardrivingUITests G14 pattern)
    private func openDrawer() {
        // bottom-sheet grip: swipe up from the lower third of the screen
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.92))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.45))
        start.press(forDuration: 0.05, thenDragTo: end)
    }
    private func closeDrawer() {
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.55))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.92))
        start.press(forDuration: 0.05, thenDragTo: end)
    }
    private func reopenPicker() {
        openDrawer()
        let change = app.buttons["Change…"]
        XCTAssertTrue(change.waitForExistence(timeout: 5), "drawer Server row has no Change… button")
        change.tap()
    }
}

/// Cell-layer drop regression (Gregory 2026-11-09: "the iOS apps cell layer
/// seems to drop regularly then come back"). The server's /api/grid cache-miss
/// rebuilds run 10–17 s and blow the 15 s URLSession timeout; the old client
/// painted that failure as an EMPTY grid, then the next cache-HIT poll
/// restored the cells — a visible drop/return cycle every rebuild.
/// The fix (Android paint-rule parity): a failed fetch keeps the last-known
/// grid. This test proves it deterministically with the -wvGridFailAfterFirst
/// hook: paint once from the live DEV server, then make every later grid fetch
/// fail; the cell count chip must NOT fall to "0 cells" across several poll
/// cycles (5 s cadence here).
final class GridDropUITests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        super.setUp()
        continueAfterFailure = false
        addUIInterruptionMonitor(withDescription: "Location permission") { alert in
            let allow = alert.buttons["Allow While Using App"]
            if allow.exists { allow.tap(); return true }
            let once = alert.buttons["Allow Once"]
            if once.exists { once.tap(); return true }
            return false
        }
        app = XCUIApplication()
    }

    private func shot(_ name: String) {
        let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    private var title: XCUIElement { app.navigationBars["Choose a server"] }
    private var cellChip: XCUIElement {
        app.staticTexts.matching(NSPredicate(format: "label ENDSWITH ' cells'")).firstMatch
    }

    func testFailedGridFetchKeepsCellsPainted() throws {
        // 1) fresh DEV configuration (same proven picker flow as ServerPickerUITests)
        app.launchArguments = ["-wipeServer"]
        app.launch()
        XCTAssertTrue(title.waitForExistence(timeout: 8), "first-run picker did not present")
        let devCell = app.cells.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'DEV —'")).firstMatch
        XCTAssertTrue(devCell.waitForExistence(timeout: 10), "DEV region row absent from live directory")
        devCell.tap()
        let gone = NSPredicate(format: "exists == false")
        expectation(for: gone, evaluatedWith: title)
        waitForExpectations(timeout: 25)

        // 2) grid paints from the live DEV server (DEV serves 84 cells today;
        //    assert non-zero, never hardcode the count)
        XCTAssertTrue(cellChip.waitForExistence(timeout: 20), "cell count chip never appeared")
        let painted = cellChip.label
        XCTAssertFalse(painted.hasPrefix("0 "), "DEV grid did not paint: \(painted)")
        shot("grid-painted-dev")

        // 3) relaunch WITH the hook: first poll paints, every later poll fails
        //    exactly like the rebuild timeouts. Three poll cycles later the
        //    old client would show "0 cells"; the fixed client holds the grid.
        app.terminate()
        app.launchArguments = ["-wvGridFailAfterFirst"]
        app.launch()
        XCTAssertTrue(cellChip.waitForExistence(timeout: 25), "grid did not paint with hook launch")
        let painted2 = cellChip.label
        XCTAssertFalse(painted2.hasPrefix("0 "), "grid absent on hook launch: \(painted2)")
        sleep(16)   // > 3 × 5 s poll cycles, each failing the grid fetch
        let stillThere = app.staticTexts.matching(
            NSPredicate(format: "label == %@", painted2)).firstMatch
        XCTAssertTrue(stillThere.waitForExistence(timeout: 3),
                      "failed grid fetch WIPED the cell layer (was \(painted2))")
        XCTAssertFalse(cellChip.label.hasPrefix("0 "),
                       "cell count fell to zero while grid fetches were failing")
        shot("grid-held-through-fetch-failures")

        // 4) tidy: roam back to BUF so other suites see the default region
        app.terminate()
        app.launchArguments = []
        app.launch()
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.92))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.45))
        start.press(forDuration: 0.05, thenDragTo: end)   // open drawer
        let change = app.buttons["Change…"]
        XCTAssertTrue(change.waitForExistence(timeout: 5))
        change.tap()
        XCTAssertTrue(title.waitForExistence(timeout: 8))
        let bufText = app.cells.staticTexts.matching(
            NSPredicate(format: "label BEGINSWITH 'BUF —'")).firstMatch
        XCTAssertTrue(bufText.waitForExistence(timeout: 10))
        bufText.tap()
        expectation(for: gone, evaluatedWith: title)
        waitForExpectations(timeout: 25)
    }
}

// t_1befd442: the last-known grid must paint from DISK on a cold start even
// when NO grid fetch ever succeeds (stand-in for the 10–17 s rebuild stalls
// that once dropped the layer). Warm the cache via live DEV, relaunch with
// -wvGridFailAll: cells appear with the "saved HH:mm" annotation, and stay —
// server truth remains the only source of updates (there are none).
final class GridDiskCacheUITests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        super.setUp()
        continueAfterFailure = false
        addUIInterruptionMonitor(withDescription: "Location permission") { alert in
            let allow = alert.buttons["Allow While Using App"]
            if allow.exists { allow.tap(); return true }
            let once = alert.buttons["Allow Once"]
            if once.exists { once.tap(); return true }
            return false
        }
        app = XCUIApplication()
    }

    private func shot(_ name: String) {
        let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    private var title: XCUIElement { app.navigationBars["Choose a server"] }
    private var cellChip: XCUIElement {
        app.staticTexts.matching(NSPredicate(format: "label ENDSWITH ' cells'")).firstMatch
    }
    private var savedTag: XCUIElement {
        app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'saved '")).firstMatch
    }

    func testColdStartPaintsGridFromDisk() throws {
        // 1) fresh DEV configuration (proven picker flow) — server persists to disk
        app.launchArguments = ["-wipeServer"]
        app.launch()
        XCTAssertTrue(title.waitForExistence(timeout: 8), "first-run picker did not present")
        let devCell = app.cells.staticTexts.matching(
            NSPredicate(format: "label BEGINSWITH 'DEV —'")).firstMatch
        XCTAssertTrue(devCell.waitForExistence(timeout: 10), "DEV region row absent from live directory")
        devCell.tap()
        let gone = NSPredicate(format: "exists == false")
        expectation(for: gone, evaluatedWith: title)
        waitForExpectations(timeout: 25)

        // 2) live DEV paint ⇒ the SAME successful response is written verbatim
        //    to the disk cache (fire-and-forget IO — give it a moment).
        XCTAssertTrue(cellChip.waitForExistence(timeout: 25), "cell count chip never appeared")
        XCTAssertFalse(cellChip.label.hasPrefix("0 "), "DEV grid did not paint: \(cellChip.label)")
        XCTAssertFalse(savedTag.exists, "live paint must NOT carry the saved-annotation")
        shot("grid-live-then-cached")
        sleep(2)

        // 3) COLD relaunch, grid fetches failing from process start: nothing
        //    can arrive over the network, so a painted layer can only be disk.
        app.terminate()
        app.launchArguments = ["-wvGridFailAll"]
        app.launch()
        XCTAssertTrue(cellChip.waitForExistence(timeout: 20),
                      "cells did NOT paint from disk on cold start (no fetch ever succeeded)")
        let painted = cellChip.label
        XCTAssertFalse(painted.hasPrefix("0 "), "disk paint empty: \(painted)")
        XCTAssertTrue(savedTag.waitForExistence(timeout: 5),
                      "disk-retained grid lacks the required 'saved HH:mm' annotation")
        shot("grid-painted-from-disk-annotated")

        // 4) it HOLDS: poll cycles fail forever, disk truth stays until a live
        //    fetch (which never comes here) would replace it.
        sleep(12)   // > 2 poll cycles, all failing
        XCTAssertTrue(app.staticTexts.matching(
            NSPredicate(format: "label == %@", painted)).firstMatch.waitForExistence(timeout: 3),
            "disk-retained grid vanished while fetches failed (was \(painted))")
        XCTAssertTrue(savedTag.exists, "saved-annotation disappeared while fetches failed")

        // 5) tidy: roam back to BUF so other suites see the default region
        app.terminate()
        app.launchArguments = []
        app.launch()
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.92))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.45))
        start.press(forDuration: 0.05, thenDragTo: end)   // open drawer
        let change = app.buttons["Change…"]
        XCTAssertTrue(change.waitForExistence(timeout: 5))
        change.tap()
        XCTAssertTrue(title.waitForExistence(timeout: 8))
        let bufText = app.cells.staticTexts.matching(
            NSPredicate(format: "label BEGINSWITH 'BUF —'")).firstMatch
        XCTAssertTrue(bufText.waitForExistence(timeout: 10))
        bufText.tap()
        expectation(for: gone, evaluatedWith: title)
        waitForExpectations(timeout: 25)
    }
}

// t_3b34333e: the drawer's Coverage GeoJSON sheet must show the ACTIVE
// server's own layer URL, and Add-to-Meshtastic must download the file and
// present the system share sheet (the sanctioned Open-In path for
// Meshtastic-Apple; the user's tap into the app happens on real devices —
// bench gate H8). DEV keeps the fetch fast and proves server-specific URL.
final class GeoJSONHandoffUITests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        super.setUp()
        continueAfterFailure = false
        addUIInterruptionMonitor(withDescription: "Location permission") { alert in
            let allow = alert.buttons["Allow While Using App"]
            if allow.exists { allow.tap(); return true }
            let once = alert.buttons["Allow Once"]
            if once.exists { once.tap(); return true }
            return false
        }
        app = XCUIApplication()
    }

    private func shot(_ name: String) {
        let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    private var title: XCUIElement { app.navigationBars["Choose a server"] }

    func testCoverageSheetShowsServerUrlAndPresentsShare() throws {
        app.launchArguments = ["-wipeServer"]
        app.launch()
        XCTAssertTrue(title.waitForExistence(timeout: 8), "first-run picker did not present")
        let devCell = app.cells.staticTexts.matching(
            NSPredicate(format: "label BEGINSWITH 'DEV —'")).firstMatch
        XCTAssertTrue(devCell.waitForExistence(timeout: 10), "DEV region row absent")
        devCell.tap()
        let gone = NSPredicate(format: "exists == false")
        expectation(for: gone, evaluatedWith: title)
        waitForExpectations(timeout: 25)

        // drawer → Coverage GeoJSON → sheet
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.92))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.45))
        start.press(forDuration: 0.05, thenDragTo: end)
        let cov = app.buttons["coverageGeoJSON"]
        XCTAssertTrue(cov.waitForExistence(timeout: 6), "coverage row missing from drawer")
        cov.tap()
        XCTAssertTrue(app.staticTexts["Coverage layer in Meshtastic"].waitForExistence(timeout: 6),
                      "coverage sheet did not present")
        XCTAssertTrue(app.staticTexts.matching(
            NSPredicate(format: "label CONTAINS '/dev/grid.geojson'")).firstMatch
            .waitForExistence(timeout: 4),
            "sheet URL does not carry the ACTIVE server's own grid.geojson path")
        shot("coverage-sheet")

        // Add to Meshtastic: download then system share sheet (DEV < 2 s usual;
        // ceiling generous for funnel rebuild stalls).
        app.buttons["coverageAddMeshtastic"].tap()
        XCTAssertTrue(app.staticTexts["Copy"].waitForExistence(timeout: 90),
                      "system share sheet never appeared after download")
        XCTAssertFalse(app.staticTexts.matching(
            NSPredicate(format: "label BEGINSWITH 'Download failed'")).firstMatch.exists,
            "coverage download reported an error")
        shot("coverage-share-sheet")

        // tidy: roam back to BUF so other suites see the default region
        app.terminate()
        app.launchArguments = []
        app.launch()
        start.press(forDuration: 0.05, thenDragTo: end)
        let change = app.buttons["Change…"]
        XCTAssertTrue(change.waitForExistence(timeout: 5))
        change.tap()
        XCTAssertTrue(title.waitForExistence(timeout: 8))
        let bufText = app.cells.staticTexts.matching(
            NSPredicate(format: "label BEGINSWITH 'BUF —'")).firstMatch
        XCTAssertTrue(bufText.waitForExistence(timeout: 10))
        bufText.tap()
        expectation(for: gone, evaluatedWith: title)
        waitForExpectations(timeout: 25)
    }
}
