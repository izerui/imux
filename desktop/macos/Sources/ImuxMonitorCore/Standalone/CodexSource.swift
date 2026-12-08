import Foundation

/// 从会话记录尾部推断 Codex 是否在干活：最近一个回合事件是 `task_started` 就是干活中，
/// `task_complete` / `turn_aborted` 或都没有就是空闲。认不出「等你确认」（已知局限，见设计文档）。
public func codexState(tail lines: [String]) -> SessionState {
    for line in lines.reversed() where line.contains("\"event_msg\"") {
        guard let obj = try? JSONSerialization.jsonObject(with: Data(line.utf8)) as? [String: Any],
              let type = (obj["payload"] as? [String: Any])?["type"] as? String else { continue }
        switch type {
        case "task_started": return .working
        case "task_complete", "turn_aborted": return .idle
        default: continue
        }
    }
    return .idle
}

/// `lsof -Fn -p <pid>` 输出里 Codex 正在写的会话记录（`~/.codex/sessions/**/*.jsonl`）。
public func codexRolloutPath(lsofOutput: String) -> String? {
    lsofOutput.split(separator: "\n")
        .filter { $0.hasPrefix("n") }
        .map { String($0.dropFirst()) }
        .first { $0.contains("/.codex/sessions/") && $0.hasSuffix(".jsonl") }
}

/// `lsof -Fn` 输出里 `fcwd` 紧跟的 `n` 行就是进程的工作目录。
public func codexCwd(lsofOutput: String) -> String? {
    let lines = lsofOutput.split(separator: "\n").map(String.init)
    guard let i = lines.firstIndex(of: "fcwd"), i + 1 < lines.count, lines[i + 1].hasPrefix("n") else { return nil }
    return String(lines[i + 1].dropFirst())
}
