import XCTest
@testable import ImuxMonitorCore

final class SessionAggregatorTests: XCTestCase {
    struct Boom: Error, LocalizedError { var errorDescription: String? { "连接被拒绝" } }

    let entry = RegistryEntry(pid: 10, port: 1, token: "t", ideName: "IDEA", pluginVersion: nil, protocol: 1)

    /// 进程在、端口不通：显示成空列表会让人以为「没有会话」，必须显示失败并可重试。
    func testFailedInstanceIsShownAsFailedNotEmpty() {
        let result = aggregate(enhanced: [(entry, .failure(Boom()))], standalone: [])
        XCTAssertEqual(result.count, 1)
        XCTAssertEqual(result[0].status, .failed("连接被拒绝"))
        XCTAssertEqual(result[0].mode, .enhanced(port: 1, token: "t"))
    }

    func testStandaloneDuplicateOfEnhancedIsDropped() {
        let dup = IdeInstance(id: 10, name: "IDEA", appPath: "/A.app", mode: .standalone, status: .ok, projects: [])
        let other = IdeInstance(id: 11, name: "Another", appPath: "/B.app", mode: .standalone, status: .ok, projects: [])
        let result = aggregate(enhanced: [(entry, .success([]))], standalone: [dup, other])
        XCTAssertEqual(result.map(\.name), ["Another", "IDEA"])
        XCTAssertEqual(result.first { $0.id == 10 }?.mode, .enhanced(port: 1, token: "t"))
    }

    func testProjectsSortedByName() {
        let p = { (n: String) in MonitoredProject(id: n, name: n, path: nil, sessions: []) }
        let result = aggregate(enhanced: [(entry, .success([p("zeta"), p("alpha")]))], standalone: [])
        XCTAssertEqual(result[0].projects.map(\.name), ["alpha", "zeta"])
    }
}

