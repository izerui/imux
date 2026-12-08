import XCTest
@testable import ImuxMonitorCore

final class PanelGroupingTests: XCTestCase {
    private func s(_ id: String, _ state: SessionState) -> MonitoredSession {
        MonitoredSession(id: id, tabId: id, agent: "claude", title: id, state: state, lastTurn: nil, percent: nil, message: nil, unread: false)
    }
    private func ide(_ pid: Int32, _ name: String, _ projects: [MonitoredProject], status: InstanceStatus = .ok) -> IdeInstance {
        IdeInstance(id: pid, name: name, appPath: nil, mode: .standalone, status: status, projects: projects)
    }

    /// 面板按「要不要你管」分组：等你确认的在最上，空闲的在最下，跨工程、跨 IDE 汇总。
    func testGroupsAcrossProjectsAndIdesByState() {
        let a = MonitoredProject(id: "a", name: "alpha", path: nil, sessions: [s("a1", .idle), s("a2", .waiting)])
        let b = MonitoredProject(id: "b", name: "beta", path: nil, sessions: [s("b1", .working)])
        let c = MonitoredProject(id: "c", name: "gamma", path: nil, sessions: [s("c1", .waiting)])
        let groups = groupByState([ide(1, "IDEA", [a, b]), ide(2, "PyCharm", [c])])
        XCTAssertEqual(groups.waiting.map(\.session.id), ["a2", "c1"])
        XCTAssertEqual(groups.working.map(\.session.id), ["b1"])
        XCTAssertEqual(groups.idle.map(\.session.id), ["a1"])
        XCTAssertEqual(groups.waiting[1].project.name, "gamma")
        XCTAssertEqual(groups.waiting[1].instance.name, "PyCharm")
    }

    /// 只有一个 IDE 时不写 IDE 名（没必要）；多个 IDE 都有会话时才写，免得分不清。
    func testIdeNameShownOnlyWhenSessionsSpanSeveralIdes() {
        let p = MonitoredProject(id: "a", name: "alpha", path: nil, sessions: [s("a1", .idle)])
        let empty = MonitoredProject(id: "e", name: "empty", path: nil, sessions: [])
        XCTAssertFalse(showsIdeName([ide(1, "IDEA", [p])]))
        XCTAssertFalse(showsIdeName([ide(1, "IDEA", [p]), ide(2, "Sandbox", [empty])]), "另一个 IDE 没有会话")
        XCTAssertTrue(showsIdeName([ide(1, "IDEA", [p]), ide(2, "PyCharm", [p])]))
    }
}
