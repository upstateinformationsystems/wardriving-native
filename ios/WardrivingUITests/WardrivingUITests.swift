// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import XCTest


/// G14 — iOS bottom-sheet swipe (Gregory 2026-11-01: "drawer opens when clicked
/// but not when swiped up… still does not work"). Proves the real gesture
/// end-to-end in the UI-test engine: swipe up on the grip opens the drawer
/// (Journal pane becomes reachable), swipe down closes it, tap still toggles.
final class WardrivingUITests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        super.setUp()
        app = XCUIApplication()
        app.launch()
    }

    private func swipe(_ element: XCUIElement, dy: CGFloat) {
        let start = element.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        let end = start.withOffset(CGVector(dx: 0, dy: dy))
        start.press(forDuration: 0.05, thenDragTo: end)
    }

    private func shot(_ name: String) {
        let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    func testDrawerSwipeOpensAndCloses() throws {
        let grip = app.descendants(matching: .any)["drawerGrip"]
        XCTAssertTrue(grip.waitForExistence(timeout: 10), "drawer grip not found")

        let journal = app.staticTexts["Journal"]
        XCTAssertFalse(journal.exists, "drawer should start collapsed")
        shot("collapsed")

        // swipe up on the grip -> opens
        swipe(grip, dy: -120)
        shot("after-swipe-up")
        XCTAssertTrue(journal.waitForExistence(timeout: 3),
                    "swipe-up did not open the drawer")

        // swipe down on the grip -> closes
        swipe(grip, dy: 120)
        XCTAssertTrue(journal.waitForNonExistence(timeout: 3),
                    "swipe-down did not close the drawer")

        // tap on the grip still toggles (no regression)
        grip.tap()
        XCTAssertTrue(journal.waitForExistence(timeout: 3),
                    "tap on grip stopped opening the drawer")
        grip.tap()
        XCTAssertTrue(journal.waitForNonExistence(timeout: 3),
                    "tap on grip stopped closing the drawer")
    }
}
