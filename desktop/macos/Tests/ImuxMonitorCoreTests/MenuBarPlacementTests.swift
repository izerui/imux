import XCTest
@testable import ImuxMonitorCore

final class MenuBarPlacementTests: XCTestCase {
    private let key = MenuBarPlacement.positionKeyPrefix

    func testPlacedJustLeftOfLeftmostSystemItem() {
        let prefs: [String: [String: Any]] = [
            "com.apple.controlcenter": ["\(key)Clock": 84.5, "\(key)WiFi": 193, "\(key)DoNotDisturb": 281],
            "com.apple.TextInputMenuAgent": ["\(key)Item-0": 311],
        ]
        XCTAssertEqual(MenuBarPlacement.initialPosition(preferences: prefs), 312)
    }

    func testThirdPartyItemsDoNotPushItLeft() {
        let prefs: [String: [String: Any]] = [
            "com.apple.controlcenter": ["\(key)Battery": 231],
            "com.west2online.ClashX": ["\(key)Item-0": 311],
            "com.tencent.meeting": ["\(key)Item-0": 824],
        ]
        XCTAssertEqual(MenuBarPlacement.initialPosition(preferences: prefs), 232)
    }

    func testIgnoresUnrelatedKeys() {
        let prefs: [String: [String: Any]] = [
            "com.apple.controlcenter": ["\(key)Sound": 273, "NSWindow Frame x": 9999, "\(key)Bad": "abc"],
        ]
        XCTAssertEqual(MenuBarPlacement.initialPosition(preferences: prefs), 274)
    }

    func testNoSystemItemsLeavesItToSystem() {
        XCTAssertNil(MenuBarPlacement.initialPosition(preferences: [:]))
        XCTAssertNil(MenuBarPlacement.initialPosition(preferences: ["com.foo": ["\(key)Item-0": 100]]))
    }
}
