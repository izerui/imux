import Foundation

public let defaultTailBytes = 262_144

/// 文件末尾 `tailBytes` 字节里的完整行（从中间截断的第一行丢弃）。文件不在返回空。
public func tailLines(of url: URL, tailBytes: Int = defaultTailBytes) -> [String] {
    guard let handle = try? FileHandle(forReadingFrom: url) else { return [] }
    defer { try? handle.close() }
    guard let size = try? handle.seekToEnd() else { return [] }
    let start = size > UInt64(tailBytes) ? size - UInt64(tailBytes) : 0
    try? handle.seek(toOffset: start)
    guard let data = try? handle.readToEnd() else { return [] }
    var lines = String(decoding: data, as: UTF8.self).split(separator: "\n", omittingEmptySubsequences: true).map(String.init)
    if start > 0, !lines.isEmpty { lines.removeFirst() }
    return lines
}

/// 依次放大的读取窗口。两次上报之间常隔着几百 KB 的工具输出（本机实测 350 KB），
/// 只看最后 256 KB 会漏；但也不无限往前翻，4 MB 内没有就当作没有进度。
public let progressWindows = [262_144, 1_048_576, 4_194_304]

/// 会话记录里最近一次 imux `report_progress` 调用的百分比与说明；只看尾部，找不到为 nil。
///
/// - Claude：`tool_use` 块，`name == "mcp__imux_session__report_progress"`，参数在 `input`。
/// - Codex：`payload.type == "function_call"`、`name == "report_progress"`、`namespace == "mcp__imux_session"`，
///   参数是 JSON 字符串 `arguments`。
public func latestProgress(in url: URL) -> (percent: Int, message: String)? {
    let size = ((try? FileManager.default.attributesOfItem(atPath: url.path))?[.size] as? NSNumber)?.intValue ?? 0
    for window in progressWindows {
        if let found = latestProgress(in: url, tailBytes: window) { return found }
        if window >= size { break }
    }
    return nil
}

public func latestProgress(in url: URL, tailBytes: Int) -> (percent: Int, message: String)? {
    for line in tailLines(of: url, tailBytes: tailBytes).reversed() where line.contains("report_progress") {
        guard let obj = try? JSONSerialization.jsonObject(with: Data(line.utf8)) as? [String: Any] else { continue }
        if let found = claudeProgress(obj) ?? codexProgress(obj) { return found }
    }
    return nil
}

private func progressOf(_ args: [String: Any]) -> (percent: Int, message: String)? {
    guard let percent = (args["percent"] as? NSNumber)?.intValue else { return nil }
    return (percent, args["message"] as? String ?? "")
}

private func claudeProgress(_ obj: [String: Any]) -> (percent: Int, message: String)? {
    guard let content = (obj["message"] as? [String: Any])?["content"] as? [[String: Any]] else { return nil }
    for block in content.reversed()
    where block["type"] as? String == "tool_use" && block["name"] as? String == "mcp__imux_session__report_progress" {
        if let input = block["input"] as? [String: Any], let p = progressOf(input) { return p }
    }
    return nil
}

private func codexProgress(_ obj: [String: Any]) -> (percent: Int, message: String)? {
    guard let payload = obj["payload"] as? [String: Any],
          payload["type"] as? String == "function_call",
          payload["name"] as? String == "report_progress",
          payload["namespace"] as? String == "mcp__imux_session",
          let raw = payload["arguments"] as? String,
          let args = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any] else { return nil }
    return progressOf(args)
}

/// 按文件大小与修改时间缓存 [latestProgress] 的结果：文件没变就不重读。
public final class ProgressCache: @unchecked Sendable {
    private var entries: [String: (size: UInt64, modified: Date, value: (percent: Int, message: String)?)] = [:]
    private let lock = NSLock()
    /// 实际读文件的次数（供测试确认缓存生效）。
    public private(set) var reads = 0

    public init() {}

    public func latest(in url: URL) -> (percent: Int, message: String)? {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = (attrs[.size] as? NSNumber)?.uint64Value,
              let modified = attrs[.modificationDate] as? Date else { return nil }
        lock.lock(); defer { lock.unlock() }
        if let hit = entries[url.path], hit.size == size, hit.modified == modified { return hit.value }
        reads += 1
        let value = latestProgress(in: url)
        entries[url.path] = (size, modified, value)
        return value
    }
}
