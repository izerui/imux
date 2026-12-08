import XCTest
@testable import ImuxMonitorCore

/// 基础模式的会话标题必须与 IDE 标签上的一致（插件 `ClaudeSessionReader` / `CodexSessionReader` 的取法），
/// 不能用 Claude 运行态文件里的内部代号（如 `imux-29`），那个名字用户在任何界面上都看不到。
final class SessionTitlesTests: XCTestCase {
    private var tmp: URL!

    override func setUpWithError() throws {
        tmp = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: tmp)
    }

    private func write(_ lines: [String], to name: String = "s.jsonl") throws -> URL {
        let url = tmp.appendingPathComponent(name)
        try (lines.joined(separator: "\n") + "\n").write(to: url, atomically: true, encoding: .utf8)
        return url
    }

    private func append(_ line: String, to url: URL) throws {
        let handle = try FileHandle(forWritingTo: url)
        try handle.seekToEnd()
        try handle.write(contentsOf: Data((line + "\n").utf8))
        try handle.close()
    }

    private let user = { (text: String) in #"{"type":"user","message":{"role":"user","content":"\#(text)"}}"# }
    private let aiTitle = { (text: String) in #"{"type":"ai-title","aiTitle":"\#(text)","sessionId":"s"}"# }
    private let customTitle = { (text: String) in #"{"type":"custom-title","customTitle":"\#(text)","sessionId":"s"}"# }

    // MARK: Claude

    func testClaudeCustomTitleWinsOverLaterAiTitle() throws {
        let url = try write([user("你好"), customTitle("我起的名字"), aiTitle("自动标题")])
        XCTAssertEqual(ClaudeTitleCache().title(of: url), "我起的名字")
    }

    func testClaudeUsesLastAiTitleWhenNoCustomTitle() throws {
        let url = try write([aiTitle("旧标题"), user("你好"), aiTitle("新标题")])
        XCTAssertEqual(ClaudeTitleCache().title(of: url), "新标题")
    }

    func testClaudeFallsBackToLastRealUserMessage() throws {
        let url = try write([
            user("第一句"),
            #"{"type":"user","message":{"role":"user","content":[{"type":"text","text":"数组里的话"}]}}"#,
            #"{"type":"user","message":{"role":"user","content":[{"type":"tool_result","content":"工具输出"}]}}"#,
            user("<ide_opened_file>注入</ide_opened_file>"),
            user("[Request interrupted by user]"),
        ])
        XCTAssertEqual(ClaudeTitleCache().title(of: url), "数组里的话")
    }

    /// 贴图后 CLI 会自动补一条 `isMeta` 的用户记录（`[Image: source: /private/var/…png]`），那不是用户说的话。
    func testClaudeSkipsMetaUserRecords() throws {
        let url = try write([
            #"{"type":"user","message":{"role":"user","content":[{"type":"text","text":"[Image #5] 这些名字是你随便取的么"}]}}"#,
            #"{"type":"user","isMeta":true,"message":{"role":"user","content":[{"type":"text","text":"[Image: source: /tmp/a.png]"}]}}"#,
        ])
        XCTAssertEqual(ClaudeTitleCache().title(of: url), "[Image #5] 这些名字是你随便取的么")
    }

    func testClaudeTitleIsTruncatedTo60Characters() throws {
        let long = String(repeating: "长", count: 70)
        let url = try write([user(long)])
        XCTAssertEqual(ClaudeTitleCache().title(of: url), String(repeating: "长", count: 60) + "…")
    }

    func testClaudeMissingTranscriptHasNoTitle() {
        XCTAssertNil(ClaudeTitleCache().title(of: tmp.appendingPathComponent("none.jsonl")))
    }

    /// 会话记录动辄十几 MB，每秒刷新不能每次从头读：第二次只读追加的部分，且能读到追加的新标题。
    func testClaudeRereadOnlyScansAppendedBytes() throws {
        let url = try write([user("你好")])
        let cache = ClaudeTitleCache()
        XCTAssertEqual(cache.title(of: url), "你好")
        let firstSize = try XCTUnwrap(try url.resourceValues(forKeys: [.fileSizeKey]).fileSize)
        XCTAssertEqual(cache.bytesRead, UInt64(firstSize))

        let line = aiTitle("后来生成的标题")
        try append(line, to: url)
        XCTAssertEqual(cache.title(of: url), "后来生成的标题")
        XCTAssertEqual(cache.bytesRead, UInt64(firstSize) + UInt64(line.utf8.count + 1))
    }

    /// 还没写完的半行不能当成一条记录解析掉，否则写完后那条标题永远读不到。
    func testClaudeIncompleteTrailingLineIsReadOnceComplete() throws {
        let url = try write([user("你好")])
        let cache = ClaudeTitleCache()
        let line = customTitle("写完才算")
        let half = line.prefix(line.count / 2)
        let handle = try FileHandle(forWritingTo: url)
        try handle.seekToEnd()
        try handle.write(contentsOf: Data(half.utf8))
        XCTAssertEqual(cache.title(of: url), "你好")
        try handle.write(contentsOf: Data((line.dropFirst(half.count) + "\n").utf8))
        try handle.close()
        XCTAssertEqual(cache.title(of: url), "写完才算")
    }

    /// 文件变短说明被重写了（如 /compact 之后换了文件内容），要从头再读，不能沿用旧标题。
    func testClaudeShrunkFileIsReadFromScratch() throws {
        let url = try write([user(String(repeating: "很长的一句话", count: 20)), customTitle("旧名字")])
        let cache = ClaudeTitleCache()
        XCTAssertEqual(cache.title(of: url), "旧名字")
        _ = try write([user("新的")])
        XCTAssertEqual(cache.title(of: url), "新的")
    }

    // MARK: Codex

    private let codexMeta = #"{"type":"session_meta","payload":{"id":"t-1","cwd":"/Users/a/imux"}}"#
    private let codexUser = { (text: String) in
        #"{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"\#(text)"}]}}"#
    }

    func testCodexPrefersThreadTitleFromDatabase() throws {
        let url = try write([codexMeta, codexUser("最后一句")])
        var asked: [String] = []
        let title = codexTitle(rollout: url, lookup: { asked.append($0); return "库里的标题" })
        XCTAssertEqual(title, "库里的标题")
        XCTAssertEqual(asked, ["t-1"])
    }

    func testCodexFallsBackToLastUserMessage() throws {
        let url = try write([codexMeta, codexUser("第一句"), codexUser(#"最后\n一句"#)])
        XCTAssertEqual(codexTitle(rollout: url, lookup: { _ in nil }), "最后 一句")
        XCTAssertEqual(codexTitle(rollout: url, lookup: { _ in "  " }), "最后 一句")
    }

    func testCodexThreadTitleQueriesBothDatabases() throws {
        var queries: [(String, [String])] = []
        let lookup = codexThreadTitleLookup(codexHome: tmp, run: { cmd, args in
            queries.append((cmd, args))
            return args.last!.contains("local_thread_catalog") ? "" : "state 库标题\n"
        })
        try FileManager.default.createDirectory(at: tmp.appendingPathComponent("sqlite"), withIntermediateDirectories: true)
        FileManager.default.createFile(atPath: tmp.appendingPathComponent("sqlite/codex-dev.db").path, contents: Data())
        FileManager.default.createFile(atPath: tmp.appendingPathComponent("state_3.sqlite").path, contents: Data())
        FileManager.default.createFile(atPath: tmp.appendingPathComponent("state_5.sqlite").path, contents: Data())

        XCTAssertEqual(lookup("t-1"), "state 库标题")
        XCTAssertEqual(queries.count, 2)
        XCTAssertTrue(queries.allSatisfy { $0.0 == "/usr/bin/sqlite3" && $0.1.contains("-readonly") })
        XCTAssertTrue(queries[0].1.contains(tmp.appendingPathComponent("sqlite/codex-dev.db").path))
        XCTAssertTrue(queries[1].1.contains(tmp.appendingPathComponent("state_5.sqlite").path))
    }

    /// 每 3 秒扫描一次、每个 Codex 会话最多起 3 个 sqlite3 进程太费：同一线程 30 秒内只查一次，过期再查。
    func testCodexThreadTitleIsCachedFor30Seconds() throws {
        FileManager.default.createFile(atPath: tmp.appendingPathComponent("state_5.sqlite").path, contents: Data())
        var calls = 0
        var now = Date(timeIntervalSince1970: 1_000)
        let lookup = codexThreadTitleLookup(codexHome: tmp, run: { _, _ in calls += 1; return "标题" }, now: { now })
        XCTAssertEqual(lookup("t-1"), "标题")
        XCTAssertEqual(calls, 1)
        now += 29
        XCTAssertEqual(lookup("t-1"), "标题")
        XCTAssertEqual(calls, 1, "30 秒内不再查库")
        XCTAssertEqual(lookup("t-2"), "标题")
        XCTAssertEqual(calls, 2, "别的线程照常查")
        now += 2
        XCTAssertEqual(lookup("t-1"), "标题")
        XCTAssertEqual(calls, 3, "过期后重新查，标题改了能跟上")
    }

    /// 没查到标题也要缓存，否则没标题的会话每次扫描都把几个查询全跑一遍。
    func testCodexMissingThreadTitleIsCachedToo() throws {
        FileManager.default.createFile(atPath: tmp.appendingPathComponent("state_5.sqlite").path, contents: Data())
        var calls = 0
        let lookup = codexThreadTitleLookup(codexHome: tmp, run: { _, _ in calls += 1; return "" }, now: { Date(timeIntervalSince1970: 1_000) })
        XCTAssertNil(lookup("t-1"))
        let first = calls
        XCTAssertNil(lookup("t-1"))
        XCTAssertEqual(calls, first)
    }

    /// thread id 来自会话文件，要拼进 SQL：带引号的 id 不能把查询语句改掉。
    func testCodexThreadIdIsQuotedInQuery() throws {
        var sql = ""
        FileManager.default.createFile(atPath: tmp.appendingPathComponent("state_5.sqlite").path, contents: Data())
        let lookup = codexThreadTitleLookup(codexHome: tmp, run: { _, args in sql = args.last!; return "" })
        _ = lookup("a'b")
        XCTAssertTrue(sql.contains("'a''b'"), sql)
    }
}
