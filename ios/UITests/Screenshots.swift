import XCTest

/// App Store screenshots in UI test mode (fake server and tunnel): run by
/// `ios/build.sh screenshots`, skipped by the other UI test runs. The
/// language comes from FL_SHOT_LANG (en or zh-Hans).
final class Screenshots: XCTestCase {
    func testCapture() throws {
        let lang = ProcessInfo.processInfo.environment["FL_SHOT_LANG"] ?? "en"
        let app = XCUIApplication()
        app.launchArguments = ["-FLUITest", "-AppleLanguages", "(\(lang))",
                               "-AppleLocale", lang == "en" ? "en_US" : "zh_CN"]
        app.launch()

        let agree = app.buttons["consent-agree"]
        XCTAssertTrue(agree.waitForExistence(timeout: 20))
        shot("05-privacy")
        agree.tap()

        let code = app.textFields["enterprise-code"]
        XCTAssertTrue(code.waitForExistence(timeout: 10))
        code.tap()
        code.typeText("DEMO")
        app.buttons["onboarding-next"].tap()
        let user = app.textFields["username"]
        XCTAssertTrue(user.waitForExistence(timeout: 10))
        user.tap()
        user.typeText("alice")
        let password = app.secureTextFields.firstMatch
        password.tap()
        password.typeText("secret")
        app.buttons["onboarding-finish"].tap()

        XCTAssertTrue(app.buttons["node-hk"].waitForExistence(timeout: 10))
        app.buttons["node-hk"].tap()
        app.buttons["primary-action"].tap()
        // Connected, with the traffic chart filled for a while.
        sleep(25)
        shot("01-connected")

        // iPad shows the tabs at the top, not as a tab bar: find them by label.
        func tab(_ en: String, _ zh: String) {
            let label = lang == "en" ? en : zh
            let inBar = app.tabBars.buttons[label]
            (inBar.exists ? inBar : app.buttons[label].firstMatch).tap()
            sleep(2)
        }
        tab("Diagnostics", "诊断")
        shot("02-diagnostics")
        tab("Settings", "设置")
        shot("03-settings")
        tab("Logs", "日志")
        shot("04-logs")
    }

    private func shot(_ name: String) {
        let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }
}
