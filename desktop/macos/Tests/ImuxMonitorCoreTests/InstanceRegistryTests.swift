import XCTest
@testable import ImuxMonitorCore

final class InstanceRegistryTests: XCTestCase {
    private var dir: URL!

    override func setUpWithError() throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: dir)
    }

    private func write(_ name: String, _ json: String) throws {
        try json.write(to: dir.appendingPathComponent(name), atomically: true, encoding: .utf8)
    }

    func testLoadsValidEntries() throws {
        try write("42.json", #"{"pid":42,"port":63342,"token":"t","ideName":"IntelliJ IDEA 2026.2","pluginVersion":"1.0","protocol":1}"#)
        let entries = InstanceRegistry(dir: dir, isAlive: { _, _ in true }).load()
        XCTAssertEqual(entries, [RegistryEntry(pid: 42, port: 63342, token: "t", ideName: "IntelliJ IDEA 2026.2", pluginVersion: "1.0", protocol: 1)])
    }

    /// IDE 崩溃留下的登记文件：不清掉，菜单栏就一直挂着它的幽灵会话。
    func testDeletesEntriesOfDeadProcesses() throws {
        try write("42.json", #"{"pid":42,"port":1,"token":"t","ideName":"IDE","protocol":1}"#)
        let entries = InstanceRegistry(dir: dir, isAlive: { _, _ in false }).load()
        XCTAssertTrue(entries.isEmpty)
        XCTAssertFalse(FileManager.default.fileExists(atPath: dir.appendingPathComponent("42.json").path))
    }

    func testSkipsUnknownProtocolAndBrokenJson() throws {
        try write("1.json", #"{"pid":1,"port":1,"token":"t","ideName":"IDE","protocol":2}"#)
        try write("2.json", "{not json")
        try write("3.tmp", #"{"pid":3,"port":1,"token":"t","ideName":"IDE","protocol":1}"#)
        let entries = InstanceRegistry(dir: dir, isAlive: { _, _ in true }).load()
        XCTAssertTrue(entries.isEmpty)
    }

    func testMissingDirectoryYieldsNothing() {
        let missing = dir.appendingPathComponent("nope")
        XCTAssertTrue(InstanceRegistry(dir: missing, isAlive: { _, _ in true }).load().isEmpty)
    }

    func testSummaryCountsWaitingAndWorkingSeparately() {
        func s(_ id: String, _ state: SessionState) -> MonitoredSession {
            MonitoredSession(id: id, tabId: id, agent: "claude", title: id, state: state, lastTurn: nil, percent: nil, message: nil, unread: false)
        }
        let project = MonitoredProject(id: "p", name: "p", path: nil, sessions: [s("a", .waiting), s("b", .working), s("c", .working), s("d", .idle)])
        let instance = IdeInstance(id: 1, name: "IDE", appPath: nil, mode: .standalone, status: .ok, projects: [project])
        let summary = menuBarSummary([instance])
        XCTAssertEqual(summary.waiting, 1)
        XCTAssertEqual(summary.working, 2)
    }

    /// IDE 崩溃后 pid 被别的长期进程复用：只看「进程在不在」会让一个永远连不上的幽灵 IDE 一直挂着。
    func testRegistryOfReusedPidIsStale() {
        let written = Date(timeIntervalSince1970: 1_000)
        XCTAssertTrue(registryStillValid(pidAlive: true, processStart: written.addingTimeInterval(-60), fileModified: written), "IDE 先启动、后写登记")
        XCTAssertFalse(registryStillValid(pidAlive: true, processStart: written.addingTimeInterval(60), fileModified: written), "进程比登记还晚启动 = pid 被复用")
        XCTAssertFalse(registryStillValid(pidAlive: false, processStart: nil, fileModified: written), "进程不在")
        XCTAssertTrue(registryStillValid(pidAlive: true, processStart: nil, fileModified: written), "取不到启动时间时不误删")
    }

    func testLoaderPassesFileModificationTime() throws {
        try write("42.json", #"{"pid":42,"port":1,"token":"t","ideName":"IDE","protocol":1}"#)
        var seen: Date?
        _ = InstanceRegistry(dir: dir, isAlive: { _, modified in seen = modified; return true }).load()
        XCTAssertNotNil(seen)
    }

    func testProcessStartTimeOfCurrentProcessIsInThePast() throws {
        let start = try XCTUnwrap(processStartTime(getpid()))
        XCTAssertLessThan(start, Date())
    }
}
