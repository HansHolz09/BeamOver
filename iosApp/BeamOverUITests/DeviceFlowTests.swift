import XCTest

/// Device diagnostics, not unit tests: each one drives BeamOver through one flow while the other device is operated by hand, and prints
/// `BEAMOVERTEST …` lines instead of asserting. Run them one at a time on a connected device:
///
///     TEST_RUNNER_BEAMOVER_TARGET="Pixel" xcodebuild test -project iosApp/BeamOver.xcodeproj -scheme BeamOver \
///         -destination 'platform=iOS,name=<device>' -only-testing:BeamOverUITests/DeviceFlowTests/testSendText
///
/// Environment (passed with the `TEST_RUNNER_` prefix):
/// - `BEAMOVER_TARGET`: part of the name of the device to send to (required for the send tests).
/// - `BEAMOVER_TEXT`: the text to send, or the one `testAutoCopyReceived` waits for.
/// - `BEAMOVER_URL`: the page the Safari tests share.
/// - `BEAMOVER_BYTES`, `BEAMOVER_REPEAT`: size and number of sends of `testSendFileHook` (5 MB, 3).
///
/// The tests attach to BeamOver if it is already running, so its state is kept.
final class DeviceFlowTests: XCTestCase {
    private let beamOver = XCUIApplication()
    private let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
    private let safari = XCUIApplication(bundleIdentifier: "com.apple.mobilesafari")
    private let environment = ProcessInfo.processInfo.environment

    /// Labels that end a send with an error, for a device set to English or German.
    private static let sendFailures = ["Declined", "failed", "Failed", "Busy", "busy", "Cancelled", "cancelled", "Not found", "isn't", "can't", "Can't",
                                       "Abgelehnt", "fehlgeschlagen", "beschäftigt", "abgebrochen", "Fehler", "Nicht gefunden"]

    override func setUp() { continueAfterFailure = true }

    func testDumpState() throws {
        log("state=\(beamOver.state.rawValue)") // 4 = foreground, 3 = background, 1 = not running
        guard beamOver.state == .runningForeground else { return }
        log("texts=\(beamOver.staticTexts.allElementsBoundByIndex.prefix(40).map(\.label))")
        log("buttons=\(beamOver.buttons.allElementsBoundByIndex.prefix(40).map(\.label))")
    }

    /// Accepts the incoming offer and confirms the iOS "join Wi-Fi" prompt. Start the send on the other device while this runs.
    func testReceiveFiles() throws {
        beamOver.activate()
        let started = Date()
        var joins = 0
        while Date().timeIntervalSince(started) < 240 {
            let accept = beamOver.buttons.matching(NSPredicate(format: "label == 'Accept' OR label == 'Annehmen'")).firstMatch
            if accept.exists { log("offer shown -> \(accept.label)"); accept.tap() }
            for title in ["Verbinden", "Join", "Beitreten"] where springboard.buttons[title].exists {
                joins += 1
                log("system prompt -> \(title) (#\(joins)) text: \(alertText())")
                springboard.buttons[title].tap()
            }
            if springboard.alerts.firstMatch.exists, springboard.buttons["OK"].exists {
                log("system alert: \(alertText()) -> OK")
                springboard.buttons["OK"].tap()
            }
            // Predicate queries: enumerating elements races with the UI changing underneath.
            let done = beamOver.staticTexts.matching(NSPredicate(format: "label CONTAINS 'Saved' OR label CONTAINS 'Gespeichert'")).firstMatch
            if done.exists { log("DONE after \(seconds(since: started)) s: \(done.label)"); return }
            let failure = beamOver.staticTexts.matching(NSPredicate(format: "label CONTAINS 'not reachable' OR label CONTAINS 'failed' OR label CONTAINS 'Connection lost' OR label CONTAINS 'declined' OR label CONTAINS 'Cancelled' OR label CONTAINS 'nicht erreichbar' OR label CONTAINS 'fehlgeschlagen' OR label CONTAINS 'Verbindung verloren' OR label CONTAINS 'abgelehnt' OR label CONTAINS 'Abgebrochen'")).firstMatch
            if failure.exists { log("FAILED: \(failure.label)"); return }
            Thread.sleep(forTimeInterval: 0.25)
        }
        log("TIMEOUT")
    }

    /// Waits for a received text containing `BEAMOVER_TEXT` with "Copy Received Items" on, then pastes it into the composer. Send the text from
    /// the other device while this runs.
    func testAutoCopyReceived() throws {
        let marker = environment["BEAMOVER_TEXT"] ?? "BeamOver Auto-Copy"
        beamOver.launchArguments = ["-autoCopyReceived", "YES", "-skipNameQuestion", "YES"]
        beamOver.launch()
        log("waiting for a text containing \(marker)")
        let received = beamOver.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", marker)).firstMatch
        guard received.waitForExistence(timeout: 120) else { log("TIMEOUT: nothing received"); return }
        log("received: \(received.label)")
        for title in ["Done", "Fertig", "Schließen", "Close"] where beamOver.buttons[title].exists { beamOver.buttons[title].tap() }
        let paste = beamOver.buttons.matching(NSPredicate(format: "label == 'Paste' OR label == 'Einsetzen'")).firstMatch
        guard paste.waitForExistence(timeout: 5) else { log("FAILED: no paste button; buttons=\(beamOver.buttons.allElementsBoundByIndex.prefix(30).map(\.label))"); return }
        paste.tap()
        Thread.sleep(forTimeInterval: 1)
        let editor = beamOver.textViews.firstMatch
        let value = editor.value as? String ?? ""
        log(value.contains(marker) ? "OK: clipboard held the received text: \(value)" : "FAILED: composer holds \(value)")
    }

    func testSendText() throws {
        let target = try requiredTarget()
        beamOver.activate()
        if beamOver.buttons["Text"].exists { beamOver.buttons["Text"].tap() }
        let editor = beamOver.textViews.firstMatch
        guard editor.waitForExistence(timeout: 10) else { log("FAILED: no editor"); return }
        editor.tap()
        editor.typeText(environment["BEAMOVER_TEXT"] ?? "Hallo von BeamOver")
        let bubble = beamOver.buttons.matching(NSPredicate(format: "label CONTAINS %@", target)).firstMatch
        guard bubble.waitForExistence(timeout: 30) else { log("FAILED: no device matching \(target)"); return }
        log("tapping \(bubble.label)")
        bubble.tap()
        follow(bubble, seconds: 120)
    }

    /// Lets the debug build send pattern bytes by itself (`TestSend`) and follows the device's bubble. The file's SHA-256 is in BeamOver's log.
    func testSendFileHook() throws {
        let target = try requiredTarget()
        let bytes = environment["BEAMOVER_BYTES"] ?? "5000000"
        let repeats = Int(environment["BEAMOVER_REPEAT"] ?? "3") ?? 3
        beamOver.terminate()
        beamOver.launchArguments = ["-testSendBytes", bytes, "-testSendTo", target, "-testSendRepeat", String(repeats), "-testSendGap", "3"]
        beamOver.launch()
        let bubble = beamOver.buttons.matching(NSPredicate(format: "label CONTAINS %@", target)).firstMatch
        guard bubble.waitForExistence(timeout: 60) else { log("FAILED: no device matching \(target)"); return }
        let started = Date()
        var results: [Bool] = []
        var busy = false // the bubble shows a state after the name
        var failed = false
        var last = ""
        // "Sent" is shown only briefly and a query takes a moment, so a run counts as ok when its state goes away without a failure.
        while results.count < repeats, Date().timeIntervalSince(started) < Double(repeats) * 90 {
            let label = bubble.exists ? bubble.label : ""
            if label != last { log(String(format: "t=%.1f ", Date().timeIntervalSince(started)) + "bubble: \(label)"); last = label }
            let parts = label.components(separatedBy: ", ")
            let state = parts.count > 2 ? parts[2...].joined(separator: ", ") : ""
            if !state.isEmpty {
                busy = true
                if Self.sendFailures.contains(where: { state.contains($0) }) { failed = true }
            } else if busy {
                busy = false
                results.append(!failed)
                log("send #\(results.count): \(failed ? "FAILED" : "ok")")
                failed = false
            }
            Thread.sleep(forTimeInterval: 0.1)
        }
        log("result \(results.filter { $0 }.count)/\(repeats) ok")
    }

    /// Layout stability: neither the bubble nor the mode switch below the row may move while ring, status and Cancel come and go.
    func testBubbleFrames() throws {
        let target = try requiredTarget()
        beamOver.activate()
        let tab = beamOver.buttons["Text"]
        if tab.exists { tab.tap() }
        let editor = beamOver.textViews.firstMatch
        guard editor.waitForExistence(timeout: 10) else { log("FAILED: no editor"); return }
        editor.tap()
        editor.typeText(environment["BEAMOVER_TEXT"] ?? "Hallo von BeamOver")
        let bubble = beamOver.buttons.matching(NSPredicate(format: "label CONTAINS %@", target)).firstMatch
        guard bubble.waitForExistence(timeout: 30) else { log("FAILED: no device matching \(target)"); return }
        func frames() -> String {
            func text(_ r: CGRect) -> String { "(\(Int(r.minX)),\(Int(r.minY)) \(Int(r.width))x\(Int(r.height)))" }
            return "bubble=\(text(bubble.frame)) tab=\(text(tab.frame)) label=\(bubble.label)"
        }
        log("before \(frames())")
        bubble.tap()
        let started = Date()
        while Date().timeIntervalSince(started) < 15 {
            log(String(format: "t=%.1f ", Date().timeIntervalSince(started)) + frames())
            Thread.sleep(forTimeInterval: 0.2)
        }
    }

    func testShareFromSafari() throws {
        let target = try requiredTarget()
        guard openShareSheetInSafari() else { return }
        let beamOverIcon = safari.descendants(matching: .any).matching(NSPredicate(format: "label == 'BeamOver'")).firstMatch
        guard beamOverIcon.waitForExistence(timeout: 15) else { log("FAILED: BeamOver not in share sheet; row: \(shareSheetApps())"); return }
        beamOverIcon.tap()
        log("BeamOver share sheet opened")
        let bubble = safari.buttons.matching(NSPredicate(format: "label CONTAINS %@", target)).firstMatch
        guard bubble.waitForExistence(timeout: 30) else {
            log("FAILED: no device matching \(target); buttons: \(safari.buttons.allElementsBoundByIndex.prefix(20).map(\.label))")
            return
        }
        log("tapping \(bubble.label)")
        bubble.tap()
        follow(bubble, seconds: 90, closedMeansDone: true)
    }

    /// Whether the share sheet offers BeamOver for the Safari page `BEAMOVER_URL`, with each of Safari's "Send As" options.
    func testShareSheetOptions() throws {
        guard openShareSheetInSafari() else { return }
        log("default: BeamOver offered = \(shareSheetApps().contains("BeamOver")); apps: \(shareSheetApps().prefix(30))")
        let options = safari.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Optionen' OR label BEGINSWITH 'Options'")).firstMatch
        guard options.exists else { log("no options button"); return }
        options.tap()
        Thread.sleep(forTimeInterval: 2)
        let choices = safari.cells.allElementsBoundByIndex.map(\.label).filter { !$0.isEmpty }
        log("options: \(choices)")
        for choice in choices.prefix(6) {
            let cell = safari.cells[choice]
            guard cell.exists else { continue }
            cell.tap()
            Thread.sleep(forTimeInterval: 1)
            let back = safari.buttons.matching(NSPredicate(format: "label == 'Fertig' OR label == 'Zurück' OR label == 'Done'")).firstMatch
            if back.exists { back.tap() }
            Thread.sleep(forTimeInterval: 2)
            log("after '\(choice)': BeamOver offered = \(shareSheetApps().contains("BeamOver"))")
            guard options.exists else { break }
            options.tap()
            Thread.sleep(forTimeInterval: 2)
        }
    }

    private func requiredTarget() throws -> String {
        guard let target = environment["BEAMOVER_TARGET"], !target.isEmpty else {
            throw XCTSkip("Set TEST_RUNNER_BEAMOVER_TARGET to (part of) the name of the receiving device.")
        }
        return target
    }

    private func openShareSheetInSafari() -> Bool {
        let url = environment["BEAMOVER_URL"] ?? "https://localsend.org"
        XCUIDevice.shared.system.open(URL(string: url)!)
        guard safari.wait(for: .runningForeground, timeout: 15) else { log("FAILED: Safari not in front"); return false }
        Thread.sleep(forTimeInterval: 3)
        let share = safari.buttons.matching(NSPredicate(format: "label == 'Teilen' OR label == 'Share'")).firstMatch
        guard share.waitForExistence(timeout: 15) else { log("FAILED: no share button"); return false }
        share.tap()
        Thread.sleep(forTimeInterval: 3)
        return true
    }

    /// Logs every change of a device bubble's label until the send is done, failed or timed out.
    private func follow(_ bubble: XCUIElement, seconds limit: Double, closedMeansDone: Bool = false) {
        let started = Date()
        var last = ""
        while Date().timeIntervalSince(started) < limit {
            let label = bubble.exists ? bubble.label : "(gone)"
            let frame = bubble.exists ? bubble.frame.integral : .zero
            let state = "\(label) frame=(\(Int(frame.minX)),\(Int(frame.minY)) \(Int(frame.width))x\(Int(frame.height)))"
            if state != last { log("bubble: \(state)"); last = state }
            if label.contains("Sent") || label.contains("sent") || label.contains("Gesendet") || label.contains("gesendet") || (closedMeansDone && !bubble.exists) {
                log("DONE after \(seconds(since: started)) s")
                return
            }
            if Self.sendFailures.contains(where: label.contains) || label.contains("PIN") {
                log("FAILED: \(label)")
                return
            }
            Thread.sleep(forTimeInterval: 0.25)
        }
        log("TIMEOUT")
    }

    private func shareSheetApps() -> [String] {
        safari.cells.allElementsBoundByIndex.prefix(40).map(\.label).filter { !$0.isEmpty }
    }

    private func alertText() -> String {
        springboard.alerts.firstMatch.staticTexts.allElementsBoundByIndex.map(\.label).joined(separator: " | ")
    }

    private func seconds(since start: Date) -> Int { Int(Date().timeIntervalSince(start)) }

    private func log(_ message: String) { print("BEAMOVERTEST \(Date().formatted(.dateTime.hour().minute().second())) \(message)") }
}
