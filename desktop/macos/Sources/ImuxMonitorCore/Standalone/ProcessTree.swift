import Foundation

public struct ProcInfo: Equatable, Sendable {
    public var pid: Int32
    public var ppid: Int32
    /// 可执行文件路径（`ps -o comm=`）。
    public var path: String
}

/// 解析 `ps -axo pid=,ppid=,comm=` 的输出；解析不了的行跳过。路径里可以有空格。
public func parsePs(_ output: String) -> [ProcInfo] {
    output.split(separator: "\n").compactMap { line in
        let parts = line.split(separator: " ", maxSplits: 2, omittingEmptySubsequences: true)
        guard parts.count == 3, let pid = Int32(parts[0]), let ppid = Int32(parts[1]) else { return nil }
        return ProcInfo(pid: pid, ppid: ppid, path: String(parts[2]).trimmingCharacters(in: .whitespaces))
    }
}

/// 可执行文件所在的 `.app` 包路径；不在包里返回 nil。
public func appBundlePath(of executable: String) -> String? {
    guard let range = executable.range(of: ".app/") else { return nil }
    return String(executable[..<range.lowerBound]) + ".app"
}

/// 读 `.app` 的 `Info.plist`，`CFBundleIdentifier` 以 `com.jetbrains.` 开头就是 JetBrains IDE。返回 `.app` 路径。
public func jetBrainsAppPath(of executable: String) -> String? {
    guard let app = appBundlePath(of: executable),
          let plist = NSDictionary(contentsOfFile: app + "/Contents/Info.plist"),
          let id = plist["CFBundleIdentifier"] as? String,
          id.hasPrefix("com.jetbrains.") else { return nil }
    return app
}

/// 沿父进程链往上找第一个 JetBrains IDE 进程。系统终端里跑的 CLI 找不到，返回 nil。
public func ideAncestor(
    of pid: Int32,
    procs: [Int32: ProcInfo],
    isJetBrainsApp: (String) -> String?
) -> (pid: Int32, appPath: String)? {
    var current = procs[pid]?.ppid
    var hops = 0
    while let p = current, p > 1, hops < 32, let info = procs[p] {
        if let app = isJetBrainsApp(info.path) { return (p, app) }
        current = info.ppid
        hops += 1
    }
    return nil
}
