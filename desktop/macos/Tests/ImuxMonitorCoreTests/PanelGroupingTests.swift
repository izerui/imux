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

    private func sp(_ id: String, _ state: SessionState, _ percent: Int?) -> MonitoredSession {
        var x = s(id, state); x.percent = percent; return x
    }

    // MARK: 工程标签

    /// 标签按工程汇总：同一工程开在两个 IDE 里算一个标签；颜色取最急的状态，迷你进度条取有进度会话的平均值。
    func testProjectTabsMergeSameProjectAcrossIdesAndTakeMostUrgentState() {
        let a1 = MonitoredProject(id: "a", name: "alpha", path: "/w/alpha", sessions: [sp("a1", .idle, 100), sp("a2", .working, 40)])
        let a2 = MonitoredProject(id: "a", name: "alpha", path: "/w/alpha", sessions: [sp("a3", .waiting, nil)])
        let b = MonitoredProject(id: "b", name: "beta", path: "/w/beta", sessions: [sp("b1", .idle, nil)])
        let tabs = projectTabs([ide(1, "IDEA", [a1, b]), ide(2, "PyCharm", [a2])])
        XCTAssertEqual(tabs.map(\.name), ["alpha", "beta"])
        XCTAssertEqual(tabs[0].count, 3)
        XCTAssertEqual(tabs[0].attention, .waiting)
        XCTAssertEqual(tabs[0].percent, 70)
        XCTAssertEqual(tabs[1].attention, .idle)
        XCTAssertNil(tabs[1].percent, "没有会话报过进度")
    }

    /// 干活中压过空闲：标签颜色要说出「这个工程里还有在跑的」。
    func testProjectTabWorkingBeatsIdle() {
        let p = MonitoredProject(id: "a", name: "alpha", path: nil, sessions: [s("a1", .idle), s("a2", .working)])
        XCTAssertEqual(projectTabs([ide(1, "IDEA", [p])])[0].attention, .working)
    }

    /// 「全部」标签也有迷你进度条：颜色取所有工程里最急的状态，长短取所有报过进度的会话的平均值。
    func testAllTabSummarizesEveryProject() {
        let a = MonitoredProject(id: "a", name: "alpha", path: nil, sessions: [sp("a1", .idle, 100), sp("a2", .working, 20)])
        let b = MonitoredProject(id: "b", name: "beta", path: nil, sessions: [sp("b1", .waiting, 60)])
        let all = allTab([ide(1, "IDEA", [a]), ide(2, "PyCharm", [b])])
        XCTAssertEqual(all.attention, .waiting)
        XCTAssertEqual(all.percent, 60)
        XCTAssertEqual(all.count, 3)
        let idleOnly = allTab([ide(1, "IDEA", [MonitoredProject(id: "c", name: "c", path: nil, sessions: [s("c1", .idle)])])])
        XCTAssertEqual(idleOnly.attention, .idle)
        XCTAssertNil(idleOnly.percent)
    }

    /// 没有会话的工程不出标签。
    func testProjectWithoutSessionsHasNoTab() {
        let empty = MonitoredProject(id: "e", name: "empty", path: nil, sessions: [])
        XCTAssertTrue(projectTabs([ide(1, "IDEA", [empty])]).isEmpty)
    }

    /// 选了某个工程标签，分组里只剩这个工程的会话（两个 IDE 里的都算）；不选则全部。
    func testGroupingFiltersBySelectedProject() {
        let a1 = MonitoredProject(id: "a", name: "alpha", path: "/w/alpha", sessions: [s("a1", .waiting)])
        let a2 = MonitoredProject(id: "a", name: "alpha", path: "/w/alpha", sessions: [s("a2", .idle)])
        let b = MonitoredProject(id: "b", name: "beta", path: "/w/beta", sessions: [s("b1", .waiting)])
        let instances = [ide(1, "IDEA", [a1, b]), ide(2, "PyCharm", [a2])]
        let key = projectTabs(instances)[0].id
        let filtered = groupByState(instances, project: key)
        XCTAssertEqual(filtered.waiting.map(\.session.id), ["a1"])
        XCTAssertEqual(filtered.idle.map(\.session.id), ["a2"])
        XCTAssertEqual(groupByState(instances, project: nil).waiting.map(\.session.id), ["a1", "b1"])
    }

    // MARK: 做完待看

    private func unread(_ id: String, _ state: SessionState) -> MonitoredSession {
        var x = s(id, state); x.unread = true; return x
    }

    /// 做完了还没看的（空闲 + 未读）单独成组，排在「等你确认」之后、「干活中」之前；
    /// 等确认、干活中的会话即使带着未读标记，也仍归它们本来的组。
    func testDoneUnreadGetsItsOwnGroupAfterWaiting() {
        let p = MonitoredProject(id: "a", name: "alpha", path: nil, sessions: [
            s("idle", .idle), unread("done", .idle), s("work", .working),
            unread("workUnread", .working), unread("waitUnread", .waiting),
        ])
        let groups = groupByState([ide(1, "IDEA", [p])])
        XCTAssertEqual(groups.done.map(\.session.id), ["done"])
        XCTAssertEqual(groups.idle.map(\.session.id), ["idle"])
        XCTAssertEqual(groups.working.map(\.session.id), ["work", "workUnread"])
        XCTAssertEqual(groups.waiting.map(\.session.id), ["waitUnread"])
        XCTAssertEqual(groups.ordered.map(\.session.id), ["waitUnread", "done", "work", "workUnread", "idle"])
    }

    /// 只有做完待看的分组也不算空。
    func testGroupsWithOnlyDoneAreNotEmpty() {
        let p = MonitoredProject(id: "a", name: "alpha", path: nil, sessions: [unread("done", .idle)])
        XCTAssertFalse(groupByState([ide(1, "IDEA", [p])]).isEmpty)
    }

    /// 标签颜色的优先级：等你确认 > 做完待看 > 干活中 > 空闲。
    func testTabAttentionPriority() {
        func attention(_ sessions: [MonitoredSession]) -> Attention {
            projectTabs([ide(1, "IDEA", [MonitoredProject(id: "a", name: "a", path: nil, sessions: sessions)])])[0].attention
        }
        XCTAssertEqual(attention([s("w", .waiting), unread("d", .idle), s("r", .working)]), .waiting)
        XCTAssertEqual(attention([unread("d", .idle), s("r", .working), s("i", .idle)]), .done)
        XCTAssertEqual(attention([s("r", .working), s("i", .idle)]), .working)
        XCTAssertEqual(attention([s("i", .idle)]), .idle)
    }

    /// 菜单栏要的三个数：等你确认、做完待看、干活中。
    func testMenuBarSummaryCountsDone() {
        let p = MonitoredProject(id: "a", name: "a", path: nil, sessions: [
            s("w", .waiting), unread("d1", .idle), unread("d2", .idle), s("r", .working), s("i", .idle),
        ])
        let summary = menuBarSummary([ide(1, "IDEA", [p])])
        XCTAssertEqual(summary.waiting, 1)
        XCTAssertEqual(summary.done, 2)
        XCTAssertEqual(summary.working, 1)
    }

    // MARK: 键盘

    /// 面板里从上到下的顺序：等你确认 → 干活中 → 空闲，上下键按这个顺序走。
    func testPanelOrderFollowsGroups() {
        let p = MonitoredProject(id: "a", name: "alpha", path: nil, sessions: [s("i", .idle), s("w", .working), s("q", .waiting)])
        XCTAssertEqual(groupByState([ide(1, "IDEA", [p])]).ordered.map(\.session.id), ["q", "w", "i"])
    }

    /// 上下键：没选中时下键选第一个、上键选最后一个；到头停住不绕回；选中的会话没了就从头选。
    func testMoveSelection() {
        let ids = ["a", "b", "c"]
        XCTAssertEqual(moveSelection(nil, in: ids, by: 1), "a")
        XCTAssertEqual(moveSelection(nil, in: ids, by: -1), "c")
        XCTAssertEqual(moveSelection("a", in: ids, by: 1), "b")
        XCTAssertEqual(moveSelection("c", in: ids, by: 1), "c")
        XCTAssertEqual(moveSelection("a", in: ids, by: -1), "a")
        XCTAssertEqual(moveSelection("gone", in: ids, by: 1), "a")
        XCTAssertNil(moveSelection(nil, in: [], by: 1))
    }
}
