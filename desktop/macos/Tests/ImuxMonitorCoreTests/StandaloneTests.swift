import XCTest
@testable import ImuxMonitorCore

final class StandaloneTests: XCTestCase {
    private var tmp: URL!

    override func setUpWithError() throws {
        tmp = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: tmp)
    }

    // MARK: 进程树

    func testParsesPs() {
        let procs = parsePs("""
            4666     1 /Applications/IntelliJ IDEA.app/Contents/MacOS/idea
            5637  4666 /opt/homebrew/bin/claude
          garbage line
        """)
        XCTAssertEqual(procs.count, 2)
        XCTAssertEqual(procs[1].pid, 5637)
        XCTAssertEqual(procs[1].ppid, 4666)
        XCTAssertEqual(procs[0].path, "/Applications/IntelliJ IDEA.app/Contents/MacOS/idea")
    }

    func testFindsJetBrainsAncestorAndIgnoresTerminalApps() {
        let procs = parsePs("""
            100     1 /Applications/IntelliJ IDEA.app/Contents/MacOS/idea
            101   100 /bin/zsh
            102   101 /opt/homebrew/bin/claude
            200     1 /Applications/iTerm.app/Contents/MacOS/iTerm2
            201   200 /bin/zsh
            202   201 /opt/homebrew/bin/claude
        """)
        let byPid = Dictionary(uniqueKeysWithValues: procs.map { ($0.pid, $0) })
        let isJB: (String) -> String? = { $0.contains("IntelliJ IDEA.app") ? "/Applications/IntelliJ IDEA.app" : nil }
        let hit = ideAncestor(of: 102, procs: byPid, isJetBrainsApp: isJB)
        XCTAssertEqual(hit?.pid, 100)
        XCTAssertEqual(hit?.appPath, "/Applications/IntelliJ IDEA.app")
        XCTAssertNil(ideAncestor(of: 202, procs: byPid, isJetBrainsApp: isJB))
    }

    func testAppBundlePathOfExecutable() {
        XCTAssertEqual(appBundlePath(of: "/Applications/IntelliJ IDEA.app/Contents/MacOS/idea"), "/Applications/IntelliJ IDEA.app")
        XCTAssertNil(appBundlePath(of: "/opt/homebrew/bin/claude"))
    }

    // MARK: Claude

    func testClaudeStatusMapping() {
        XCTAssertEqual(claudeState("waiting"), .waiting)
        XCTAssertEqual(claudeState("busy"), .working)
        XCTAssertEqual(claudeState("shell"), .working)
        XCTAssertEqual(claudeState("idle"), .idle)
        XCTAssertEqual(claudeState(nil), .idle)
    }

    /// 插件自己的审查/轨迹进程是无头的 claude，不是用户的会话。
    func testSkipsHeadlessClaude() throws {
        try #"{"pid":1,"sessionId":"a","cwd":"/p","status":"busy","entrypoint":"cli"}"#
            .write(to: tmp.appendingPathComponent("1.json"), atomically: true, encoding: .utf8)
        try #"{"pid":2,"sessionId":"b","cwd":"/p","status":"busy","entrypoint":"sdk-cli"}"#
            .write(to: tmp.appendingPathComponent("2.json"), atomically: true, encoding: .utf8)
        try "x".write(to: tmp.appendingPathComponent("3.abc.key"), atomically: true, encoding: .utf8)
        let runtimes = loadClaudeRuntimes(dir: tmp)
        XCTAssertEqual(runtimes.map(\.sessionId), ["a"])
    }

    func testTranscriptPathEncoding() {
        let url = claudeTranscriptURL(home: URL(fileURLWithPath: "/h"), cwd: "/Users/a/github/my.proj", sessionId: "s")
        XCTAssertEqual(url.path, "/h/.claude/projects/-Users-a-github-my-proj/s.jsonl")
    }

    // MARK: 进度

    private func writeLines(_ lines: [String], prefix: Data = Data()) throws -> URL {
        let url = tmp.appendingPathComponent("t.jsonl")
        var data = prefix
        data.append(Data((lines.joined(separator: "\n") + "\n").utf8))
        try data.write(to: url)
        return url
    }

    func testLatestProgressClaude() throws {
        let url = try writeLines([
            #"{"type":"assistant","message":{"content":[{"type":"tool_use","name":"mcp__imux_session__report_progress","input":{"percent":10,"message":"旧"}}]}}"#,
            #"{"type":"assistant","message":{"content":[{"type":"tool_use","name":"mcp__imux_session__report_progress","input":{"percent":55,"message":"新"}}]}}"#,
            #"{"type":"user","message":{"content":"hi"}}"#,
        ])
        let p = try XCTUnwrap(latestProgress(in: url))
        XCTAssertEqual(p.percent, 55)
        XCTAssertEqual(p.message, "新")
    }

    func testLatestProgressCodex() throws {
        let url = try writeLines([
            #"{"type":"response_item","payload":{"type":"function_call","name":"report_progress","namespace":"mcp__imux_session","arguments":"{\"percent\":30,\"message\":\"排查\"}"}}"#,
            #"{"type":"response_item","payload":{"type":"function_call","name":"shell","namespace":"x","arguments":"{}"}}"#,
        ])
        let p = try XCTUnwrap(latestProgress(in: url))
        XCTAssertEqual(p.percent, 30)
        XCTAssertEqual(p.message, "排查")
    }

    private let early = #"{"type":"assistant","message":{"content":[{"type":"tool_use","name":"mcp__imux_session__report_progress","input":{"percent":1,"message":"早"}}]}}"#

    private func filler(megabytes: Int) -> String {
        let line = #"{"type":"user","message":{"content":"xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"}}"# + "\n"
        return String(repeating: line, count: megabytes * 1_048_576 / line.utf8.count)
    }

    /// 两次上报之间常隔着几百 KB 的工具输出（本机实测 350 KB）：只看最后 256 KB 会把进度漏掉。
    func testLatestProgressWidensWindowWhenRecentTailHasNone() throws {
        let url = try writeLines([early, filler(megabytes: 1)])
        XCTAssertEqual(latestProgress(in: url)?.percent, 1)
    }

    /// 但也不无限往前翻：超过 4 MB 还没有就当作没有进度，不把整个大文件读进内存。
    func testLatestProgressGivesUpBeyondLimit() throws {
        var url = try writeLines([early, filler(megabytes: 5)])
        XCTAssertNil(latestProgress(in: url))

        let late = early.replacingOccurrences(of: "\"percent\":1", with: "\"percent\":99")
        url = try writeLines([early, filler(megabytes: 5), late])
        XCTAssertEqual(latestProgress(in: url)?.percent, 99)
    }

    /// 文件没变就不重读：每 3 秒刷新一次，十几个会话各读几 MB 会白白耗电。
    func testProgressCacheReusesResultWhileFileUnchanged() throws {
        let url = try writeLines([early])
        let cache = ProgressCache()
        XCTAssertEqual(cache.latest(in: url)?.percent, 1)
        XCTAssertEqual(cache.reads, 1)
        XCTAssertEqual(cache.latest(in: url)?.percent, 1)
        XCTAssertEqual(cache.reads, 1)
        let late = early.replacingOccurrences(of: "\"percent\":1", with: "\"percent\":7")
        _ = try writeLines([early, late])
        XCTAssertEqual(cache.latest(in: url)?.percent, 7)
        XCTAssertEqual(cache.reads, 2)
    }

    func testLatestProgressMissingFile() {
        XCTAssertNil(latestProgress(in: tmp.appendingPathComponent("none.jsonl")))
    }

    // MARK: Codex

    func testCodexStateFromEvents() {
        let started = #"{"type":"event_msg","payload":{"type":"task_started"}}"#
        let complete = #"{"type":"event_msg","payload":{"type":"task_complete"}}"#
        let aborted = #"{"type":"event_msg","payload":{"type":"turn_aborted"}}"#
        let other = #"{"type":"response_item","payload":{"type":"message"}}"#
        XCTAssertEqual(codexState(tail: [started, other]), .working)
        XCTAssertEqual(codexState(tail: [started, other, complete]), .idle)
        XCTAssertEqual(codexState(tail: [started, aborted]), .idle)
        XCTAssertEqual(codexState(tail: [other]), .idle)
    }

    func testRolloutPathFromLsof() {
        let out = """
        p2698
        fcwd
        n/Users/a/proj
        f23
        n/Users/a/.codex/sessions/2026/12/06/rollout-2026-12-06T09-11-30-abc.jsonl
        f24
        n/Users/a/.codex/logs_1.sqlite
        """
        XCTAssertEqual(codexRolloutPath(lsofOutput: out), "/Users/a/.codex/sessions/2026/12/06/rollout-2026-12-06T09-11-30-abc.jsonl")
        XCTAssertEqual(codexCwd(lsofOutput: out), "/Users/a/proj")
        XCTAssertNil(codexRolloutPath(lsofOutput: "p1\nn/tmp/x"))
    }

    // MARK: 组装

    func testScannerGroupsClaudeUnderIdeAndProject() throws {
        let home = tmp!
        let sessions = home.appendingPathComponent(".claude/sessions")
        try FileManager.default.createDirectory(at: sessions, withIntermediateDirectories: true)
        try #"{"pid":102,"sessionId":"s1","cwd":"/Users/a/imux","status":"waiting","name":"imux-1","entrypoint":"cli"}"#
            .write(to: sessions.appendingPathComponent("102.json"), atomically: true, encoding: .utf8)
        try #"{"pid":202,"sessionId":"s2","cwd":"/Users/a/other","status":"busy","entrypoint":"cli"}"#
            .write(to: sessions.appendingPathComponent("202.json"), atomically: true, encoding: .utf8)
        let ps = """
            100     1 /Applications/IntelliJ IDEA.app/Contents/MacOS/idea
            102   100 /opt/homebrew/bin/claude
            200     1 /Applications/iTerm.app/Contents/MacOS/iTerm2
            202   200 /opt/homebrew/bin/claude
        """
        var calls: [String] = []
        let scanner = StandaloneScanner(
            home: home,
            run: { cmd, _ in calls.append(cmd); return cmd == "/bin/ps" ? ps : "" },
            isJetBrainsApp: { $0.contains("IntelliJ IDEA.app") ? "/Applications/IntelliJ IDEA.app" : nil },
            isAlive: { _ in true }
        )
        let result = scanner.scan(excludingIdePids: [])
        XCTAssertEqual(result.count, 1)
        XCTAssertEqual(result[0].id, 100)
        XCTAssertEqual(result[0].name, "IntelliJ IDEA")
        XCTAssertEqual(result[0].mode, .standalone)
        XCTAssertEqual(result[0].projects.map(\.name), ["imux"])
        let session = result[0].projects[0].sessions[0]
        XCTAssertEqual(session.state, .waiting)
        // 没有会话记录时退回会话 id 短码；运行态里的内部代号 imux-1 用户在 IDE 里看不到，不能拿来当标题
        XCTAssertEqual(session.title, "s1")
        XCTAssertNil(session.tabId)
        XCTAssertTrue(calls.contains("/bin/ps"))
    }

    /// 标题取自会话记录（与 IDE 标签同一套取法），不是运行态里的内部代号。
    func testScannerTakesClaudeTitleFromTranscript() throws {
        let sessions = tmp.appendingPathComponent(".claude/sessions")
        try FileManager.default.createDirectory(at: sessions, withIntermediateDirectories: true)
        try #"{"pid":102,"sessionId":"s1","cwd":"/Users/a/imux","status":"idle","name":"imux-1","entrypoint":"cli"}"#
            .write(to: sessions.appendingPathComponent("102.json"), atomically: true, encoding: .utf8)
        let transcript = claudeTranscriptURL(home: tmp, cwd: "/Users/a/imux", sessionId: "s1")
        try FileManager.default.createDirectory(at: transcript.deletingLastPathComponent(), withIntermediateDirectories: true)
        try #"{"type":"ai-title","aiTitle":"修复登录超时","sessionId":"s1"}"#.appending("\n")
            .write(to: transcript, atomically: true, encoding: .utf8)
        let scanner = StandaloneScanner(
            home: tmp,
            run: { cmd, _ in cmd == "/bin/ps" ? "  100 1 /A/IDEA.app/Contents/MacOS/idea\n  102 100 /bin/claude" : "" },
            isJetBrainsApp: { $0.contains("IDEA.app") ? "/A/IDEA.app" : nil },
            isAlive: { _ in true }
        )
        XCTAssertEqual(scanner.scan(excludingIdePids: [])[0].projects[0].sessions[0].title, "修复登录超时")
    }

    /// 已走增强模式的 IDE 不再扫描，也就不会重复列出。
    func testScannerSkipsExcludedIde() throws {
        let sessions = tmp.appendingPathComponent(".claude/sessions")
        try FileManager.default.createDirectory(at: sessions, withIntermediateDirectories: true)
        try #"{"pid":102,"sessionId":"s1","cwd":"/p","status":"busy","entrypoint":"cli"}"#
            .write(to: sessions.appendingPathComponent("102.json"), atomically: true, encoding: .utf8)
        let scanner = StandaloneScanner(
            home: tmp,
            run: { _, _ in "  100 1 /A/IDEA.app/Contents/MacOS/idea\n  102 100 /bin/claude" },
            isJetBrainsApp: { $0.contains("IDEA.app") ? "/A/IDEA.app" : nil },
            isAlive: { _ in true }
        )
        XCTAssertTrue(scanner.scan(excludingIdePids: [100]).isEmpty)
    }

    // MARK: 审阅修复

    /// lsof 不带这些参数会对 codex 的网络连接做 DNS 反查、在失效的网络挂载上阻塞，整个刷新跟着卡住。
    func testLsofIsCalledWithoutNameLookupsOrBlocking() throws {
        var lsofArgs: [String] = []
        let scanner = StandaloneScanner(
            home: tmp,
            run: { cmd, args in
                if cmd == "/bin/ps" { return "  100 1 /A/IDEA.app/Contents/MacOS/idea\n  103 100 /usr/local/bin/codex" }
                if cmd.hasSuffix("lsof") { lsofArgs = args }
                return ""
            },
            isJetBrainsApp: { $0.contains("IDEA.app") ? "/A/IDEA.app" : nil },
            isAlive: { _ in true }
        )
        _ = scanner.scan(excludingIdePids: [])
        for flag in ["-n", "-P", "-b", "-w", "-Fn"] { XCTAssertTrue(lsofArgs.contains(flag), "缺少 \(flag)") }
        XCTAssertEqual(lsofArgs.suffix(2), ["-p", "103"])
    }

    /// 命令卡住时到点就放弃，不能让刷新永远等下去。
    func testRunCommandGivesUpAfterTimeout() {
        let start = Date()
        let out = runCommand("/bin/sleep", ["5"], timeout: 0.5)
        XCTAssertEqual(out, "")
        XCTAssertLessThan(Date().timeIntervalSince(start), 2)
    }

    func testRunCommandReturnsOutput() {
        XCTAssertEqual(runCommand("/bin/echo", ["hi"], timeout: 5), "hi\n")
    }

    /// 在工程子目录里启动的 CLI：把子目录交给 IDE 会被当成新工程打开。
    func testProjectRootWalksUpToIdeaDirectory() throws {
        let root = tmp.appendingPathComponent("repo")
        try FileManager.default.createDirectory(at: root.appendingPathComponent(".idea"), withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: root.appendingPathComponent("backend/api"), withIntermediateDirectories: true)
        XCTAssertEqual(projectRoot(of: root.appendingPathComponent("backend/api").path), root.path)
        XCTAssertEqual(projectRoot(of: root.path), root.path)
        XCTAssertNil(projectRoot(of: tmp.path), "找不到 .idea 就不交给 IDE")
    }
}
