import XCTest

/// Main flows against the app's UI test mode (fake server and tunnel, see App/UITestMode.swift).
final class FabricLinkUITests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = ["-FLUITest", "-AppleLanguages", "(en)", "-AppleLocale", "en_US"]
        app.launch()
        let agree = app.buttons["consent-agree"]
        XCTAssertTrue(agree.waitForExistence(timeout: 10))
        XCTAssertFalse(app.textFields["enterprise-code"].exists)
        agree.tap()
    }

    private func onboard(username: String = "alice") {
        let code = app.textFields["enterprise-code"]
        XCTAssertTrue(code.waitForExistence(timeout: 10))
        code.tap()
        code.typeText("DEMO")
        app.buttons["onboarding-next"].tap()
        let user = app.textFields["username"]
        XCTAssertTrue(user.waitForExistence(timeout: 10))
        user.tap()
        user.typeText(username)
        let password = app.secureTextFields.firstMatch
        password.tap()
        password.typeText("secret")
        app.buttons["onboarding-finish"].tap()
        XCTAssertTrue(app.buttons["node-hq"].waitForExistence(timeout: 10))
    }

    private func status(_ text: String, timeout: TimeInterval = 10) -> Bool {
        let title = app.staticTexts["status-title"]
        return waitFor(title, "label == %@", text, timeout)
    }

    func testUnknownEnterpriseIsRejected() {
        let code = app.textFields["enterprise-code"]
        XCTAssertTrue(code.waitForExistence(timeout: 10))
        code.tap()
        code.typeText("NOPE")
        app.buttons["onboarding-next"].tap()
        XCTAssertTrue(app.staticTexts["error"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.textFields["username"].exists)
    }

    func testOnboardConnectDisconnect() {
        onboard()
        XCTAssertTrue(app.buttons["node-branch"].exists)
        app.buttons["node-branch"].tap()
        let action = app.buttons["primary-action"]
        XCTAssertEqual(action.label, "Connect")
        action.tap()
        XCTAssertTrue(status("Connected securely"))
        XCTAssertEqual(action.label, "Disconnect")
        action.tap()
        XCTAssertTrue(waitFor(action, "label == %@", "Connect"))
    }

    func testAuthenticationFailureShowsAnError() {
        onboard(username: "wrong")
        app.buttons["primary-action"].tap()
        XCTAssertTrue(app.staticTexts["error"].waitForExistence(timeout: 10))
        XCTAssertEqual(app.buttons["primary-action"].label, "Retry")
    }

    func testSignOutReturnsToOnboarding() {
        onboard()
        app.tabBars.buttons["Settings"].tap()
        let signOut = app.buttons["sign-out"]
        XCTAssertTrue(signOut.waitForExistence(timeout: 10))
        signOut.tap()
        let confirm = app.buttons["sign-out-confirm"].firstMatch
        XCTAssertTrue(confirm.waitForExistence(timeout: 10))
        confirm.tap()
        XCTAssertTrue(app.textFields["enterprise-code"].waitForExistence(timeout: 10))
    }

    func testTabsOpen() {
        onboard()
        for tab in ["Diagnostics", "Logs", "Settings", "Connection"] {
            app.tabBars.buttons[tab].tap()
        }
        XCTAssertTrue(app.buttons["node-hq"].waitForExistence(timeout: 10))
    }
}

/// Waits until `element` matches `format` (with `value`).
private func waitFor(_ element: XCUIElement, _ format: String, _ value: String, _ timeout: TimeInterval = 10) -> Bool {
    let e = XCTNSPredicateExpectation(predicate: NSPredicate(format: format, value), object: element)
    return XCTWaiter().wait(for: [e], timeout: timeout) == .completed
}
