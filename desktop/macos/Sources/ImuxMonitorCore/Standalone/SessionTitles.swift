import Foundation

/// 基础模式下的会话标题，取法与 IDE 标签一致（插件 `ClaudeSessionReader` / `CodexSessionReader`）。
///
/// 不能用 `~/.claude/sessions/<pid>.json` 里的 `name`：那是 Claude Code 给进程起的内部代号
/// （工程名加两位随机字符，如 `imux-29`），用户在 IDE 和 CLI 里都看不到，拿来当标题只会让人对不上号。

let sessionTitleMaxLength = 60

func truncatedTitle(_ text: String) -> String {
    text.count <= sessionTitleMaxLength ? text : String(text.prefix(sessionTitleMaxLength)) + "…"
}

private func jsonObject(_ line: Substring) -> [String: Any]? {
    (try? JSONSerialization.jsonObject(with: Data(line.utf8))) as? [String: Any]
}

/// Claude 会话标题：`/rename` 起的名字 → Claude 自动生成的标题 → 最后一句真实的用户消息。
///
/// 会话记录常有十几 MB，面板每秒刷新一次：每个文件记住读到哪里，之后只读新追加的部分。
public final class ClaudeTitleCache: @unchecked Sendable {
    private struct Entry {
        var offset: UInt64 = 0
        var custom: String?
        var generated: String?
        var lastUser: String?
    }

    private var entries: [String: Entry] = [:]
    private let lock = NSLock()
    /// 累计读过的字节数（供测试确认只读追加部分）。
    public private(set) var bytesRead: UInt64 = 0

    public init() {}

    public func title(of url: URL) -> String? {
        lock.lock(); defer { lock.unlock() }
        guard let handle = try? FileHandle(forReadingFrom: url) else {
            entries[url.path] = nil
            return nil
        }
        defer { try? handle.close() }
        guard let size = try? handle.seekToEnd() else { return nil }
        var entry = entries[url.path] ?? Entry()
        if size < entry.offset { entry = Entry() } // 文件被重写过，从头再读
        if size > entry.offset {
            try? handle.seek(toOffset: entry.offset)
            let data = (try? handle.readToEnd()) ?? Data()
            bytesRead += UInt64(data.count)
            // 只处理到最后一个换行：末尾那半行可能还没写完，留到下次连同后半截一起读
            if let lastNewline = data.lastIndex(of: newline) {
                let complete = data[data.startIndex...lastNewline]
                absorb(complete, into: &entry)
                entry.offset += UInt64(complete.count)
            }
        }
        entries[url.path] = entry
        return (entry.custom ?? entry.generated ?? entry.lastUser).map(truncatedTitle)
    }

    /// 每种记录只要这段里最后一条，所以从后往前在字节里找标记，不逐行解析——
    /// 十几 MB 的记录逐行转成字符串再解析要一秒多，第一次打开时所有会话加起来要等好几秒。
    private func absorb(_ data: Data, into entry: inout Entry) {
        if let title = lastRecord(in: data, marker: customTitleMarker, { $0["customTitle"] as? String }) {
            entry.custom = title
        }
        if let title = lastRecord(in: data, marker: aiTitleMarker, { $0["aiTitle"] as? String }) {
            entry.generated = title
        }
        let text = lastRecord(in: data, marker: userMarker, skippingLinesWith: toolResultMarker) { record -> String? in
            // isMeta 是 CLI 自动补的记录（如贴图的文件路径），不是用户说的话
            guard record["isMeta"] as? Bool != true, let text = claudeUserText(record),
                  !text.isEmpty, !text.hasPrefix("<"), text != "[Request interrupted by user]" else { return nil }
            return text
        }
        if let text { entry.lastUser = text }
    }
}

private let newline = UInt8(ascii: "\n")
private let customTitleMarker = Data(#""type":"custom-title""#.utf8)
private let aiTitleMarker = Data(#""type":"ai-title""#.utf8)
private let userMarker = Data(#""type":"user""#.utf8)
private let toolResultMarker = Data("tool_result".utf8)

/// 从后往前找含 `marker` 的行，返回第一条能被 `accept` 接受的结果。
private func lastRecord<T>(in data: Data, marker: Data, skippingLinesWith skip: Data? = nil,
                           _ accept: ([String: Any]) -> T?) -> T? {
    var upper = data.endIndex
    while upper > data.startIndex,
          let hit = data.range(of: marker, options: .backwards, in: data.startIndex..<upper) {
        let lineStart = data[data.startIndex..<hit.lowerBound].lastIndex(of: newline).map { $0 + 1 } ?? data.startIndex
        let lineEnd = data[hit.upperBound...].firstIndex(of: newline) ?? data.endIndex
        let line = data[lineStart..<lineEnd]
        if skip.map({ line.range(of: $0) == nil }) ?? true,
           let record = (try? JSONSerialization.jsonObject(with: line)) as? [String: Any],
           let value = accept(record) {
            return value
        }
        upper = lineStart
    }
    return nil
}

/// 用户记录的文字：`content` 是字符串，或内容块数组里第一个 text 块。
private func claudeUserText(_ record: [String: Any]) -> String? {
    guard let message = record["message"] as? [String: Any] else { return nil }
    let raw: String?
    if let text = message["content"] as? String {
        raw = text
    } else if let blocks = message["content"] as? [[String: Any]] {
        raw = blocks.first { $0["type"] as? String == "text" }?["text"] as? String
    } else {
        raw = nil
    }
    return raw?.replacingOccurrences(of: "\n", with: " ").trimmingCharacters(in: .whitespaces)
}

/// Codex 会话标题：Codex 自己库里的线程标题 → 会话记录里最后一句用户消息。
public func codexTitle(rollout: URL, lookup: (String) -> String?) -> String? {
    if let threadId = codexThreadId(rollout: rollout),
       let title = lookup(threadId)?.trimmingCharacters(in: .whitespacesAndNewlines), !title.isEmpty {
        return truncatedTitle(title)
    }
    for line in tailLines(of: rollout).reversed() where line.contains(#""role":"user""#) {
        guard let payload = jsonObject(Substring(line))?["payload"] as? [String: Any],
              let blocks = payload["content"] as? [[String: Any]] else { continue }
        let text = blocks.lazy.compactMap { $0["text"] as? String }.first?
            .replacingOccurrences(of: "\n", with: " ").replacingOccurrences(of: "\t", with: " ")
            .trimmingCharacters(in: .whitespaces)
        if let text, !text.isEmpty { return truncatedTitle(text) }
    }
    return nil
}

/// 会话记录第一行 `session_meta` 里的线程 id。
func codexThreadId(rollout: URL) -> String? {
    guard let handle = try? FileHandle(forReadingFrom: rollout) else { return nil }
    defer { try? handle.close() }
    var data = Data()
    while data.count < 1_048_576, let chunk = try? handle.read(upToCount: 65_536), !chunk.isEmpty {
        data.append(chunk)
        if chunk.contains(UInt8(ascii: "\n")) { break }
    }
    guard let first = String(decoding: data, as: UTF8.self).split(separator: "\n").first,
          let payload = jsonObject(first)?["payload"] as? [String: Any] else { return nil }
    return payload["id"] as? String
}

/// 按线程 id 查 Codex 库里的标题（与插件 `CodexThreadIndex` 读同样的两张表）：
/// 先查新版的 `codex-dev.db`，再查版本号最大的 `state_<n>.sqlite`，取第一个非空的。
///
/// 用系统自带的 `sqlite3` 只读查询，库正被 Codex 写着也不影响它。
/// 已知简化：不读 `config.toml` 里自定义的 `sqlite_home`，也不像插件那样比较两套库谁更新。
public func codexThreadTitleLookup(
    codexHome: URL,
    run: @escaping (String, [String]) -> String = { runCommand($0, $1) },
    now: @escaping () -> Date = Date.init
) -> (String) -> String? {
    // 扫描每 3 秒一次：同一线程 30 秒内只查一次库（查不到也记下），过期再查，用户改的名字最多晚半分钟跟上
    let cache = TitleLookupCache()
    return { threadId in
        if let hit = cache.get(threadId, now: now()) { return hit }
        let title = queryCodexThreadTitle(codexHome: codexHome, threadId: threadId, run: run)
        cache.set(threadId, title: title, now: now())
        return title
    }
}

private final class TitleLookupCache: @unchecked Sendable {
    private var entries: [String: (title: String?, at: Date)] = [:]
    private let lock = NSLock()
    private let ttl: TimeInterval = 30

    /// 外层 nil = 没缓存或已过期；里层 nil = 查过、确实没有标题。
    func get(_ key: String, now: Date) -> String?? {
        lock.lock(); defer { lock.unlock() }
        guard let entry = entries[key], now.timeIntervalSince(entry.at) < ttl else { return nil }
        return .some(entry.title)
    }

    func set(_ key: String, title: String?, now: Date) {
        lock.lock(); defer { lock.unlock() }
        // 只留未过期的，扫描不再出现的线程不会一直攒着
        entries = entries.filter { now.timeIntervalSince($0.value.at) < ttl }
        entries[key] = (title, now)
    }
}

private func queryCodexThreadTitle(codexHome: URL, threadId: String, run: (String, [String]) -> String) -> String? {
    let fm = FileManager.default
    let id = "'" + threadId.replacingOccurrences(of: "'", with: "''") + "'"
    var queries: [(URL, String)] = []
    if let dev = [codexHome.appendingPathComponent("sqlite/codex-dev.db"), codexHome.appendingPathComponent("codex-dev.db")]
        .first(where: { fm.fileExists(atPath: $0.path) }) {
        queries.append((dev, "SELECT display_title FROM local_thread_catalog WHERE thread_id = \(id);"))
    }
    if let state = latestStateDb(in: codexHome) {
        // name 是用户改过的名字，旧版库没有这一列，查询出错时退回只查 title
        queries.append((state, "SELECT COALESCE(NULLIF(TRIM(name), ''), title) FROM threads WHERE id = \(id);"))
        queries.append((state, "SELECT title FROM threads WHERE id = \(id);"))
    }
    for (db, sql) in queries {
        let title = run("/usr/bin/sqlite3", ["-readonly", db.path, sql])
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if !title.isEmpty { return title }
    }
    return nil
}

private func latestStateDb(in dir: URL) -> URL? {
    let names = (try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []
    let best = names.compactMap { name -> (Int, String)? in
        guard name.hasPrefix("state_"), name.hasSuffix(".sqlite"),
              let n = Int(name.dropFirst("state_".count).dropLast(".sqlite".count)) else { return nil }
        return (n, name)
    }.max { $0.0 < $1.0 }
    return best.map { dir.appendingPathComponent($0.1) }
}
