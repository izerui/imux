import Foundation

/// 运行一个命令并返回标准输出；失败或超时返回空字符串。
///
/// 必须有超时：`lsof` 之类遇到失效的网络挂载会一直阻塞，刷新循环不能跟着永远等下去。
public func runCommand(_ path: String, _ args: [String], timeout: TimeInterval = 5) -> String {
    let process = Process()
    process.executableURL = URL(fileURLWithPath: path)
    process.arguments = args
    let pipe = Pipe()
    process.standardOutput = pipe
    process.standardError = FileHandle.nullDevice
    let exited = DispatchSemaphore(value: 0)
    process.terminationHandler = { _ in exited.signal() }
    do { try process.run() } catch { return "" }
    // 边跑边读：输出超过管道缓冲时，不读的话子进程会卡在写上
    let box = OutputBox()
    let reader = DispatchQueue.global(qos: .utility)
    let readDone = DispatchSemaphore(value: 0)
    reader.async {
        box.data = pipe.fileHandleForReading.readDataToEndOfFile()
        readDone.signal()
    }
    if exited.wait(timeout: .now() + timeout) == .timedOut {
        process.terminate()
        kill(process.processIdentifier, SIGKILL)
        _ = readDone.wait(timeout: .now() + 1)
        return ""
    }
    _ = readDone.wait(timeout: .now() + 1)
    return String(decoding: box.data, as: UTF8.self)
}

private final class OutputBox: @unchecked Sendable {
    var data = Data()
}

/// 独立模式跳转时交给 IDE 的工程目录：从 CLI 的工作目录往上找第一个含 `.idea` 的目录。
/// 找不到返回 nil——把子目录交给 IDE 会被当成新工程打开。
public func projectRoot(of cwd: String) -> String? {
    // 按字符串路径往上走，不用 URL.deletingLastPathComponent：macOS 15 及更早的 Foundation 对 "/" 取上一级
    // 得到 "/.."，「上一级等于自己就停」永远不成立，会死循环（CI 的 macOS 15 上测试因此卡死）。
    // NSString 的 deletingLastPathComponent 对 "/" 稳定返回 "/"；另外到 "/" 就直接收手。
    var path = URL(fileURLWithPath: cwd).standardizedFileURL.path
    while true {
        var isDir: ObjCBool = false
        if FileManager.default.fileExists(atPath: (path as NSString).appendingPathComponent(".idea"), isDirectory: &isDir), isDir.boolValue {
            return path
        }
        let parent = (path as NSString).deletingLastPathComponent
        if path == "/" || parent.isEmpty || parent == path { return nil }
        path = parent
    }
}

/// 独立模式：IDE 没装带桌面接口的插件时，直接读 CLI 留在本机的文件。
///
/// 只列祖先进程是 JetBrains IDE 的 CLI；按 IDE（pid）→ 工程（CLI 的工作目录）分组。
/// 会话没有 tabId，跳转只能到工程窗口。Pi 不支持（它只向插件上报）。
public struct StandaloneScanner: @unchecked Sendable {
    let home: URL
    let run: (String, [String]) -> String
    let isJetBrainsApp: (String) -> String?
    let isAlive: (Int32) -> Bool
    let progress: ProgressCache
    let titles: ClaudeTitleCache
    let codexThreadTitle: (String) -> String?

    public init(
        home: URL = FileManager.default.homeDirectoryForCurrentUser,
        run: @escaping (String, [String]) -> String = { runCommand($0, $1) },
        isJetBrainsApp: @escaping (String) -> String? = jetBrainsAppPath,
        isAlive: @escaping (Int32) -> Bool = { kill($0, 0) == 0 },
        progress: ProgressCache = ProgressCache(),
        titles: ClaudeTitleCache = ClaudeTitleCache()
    ) {
        self.home = home; self.run = run; self.isJetBrainsApp = isJetBrainsApp; self.isAlive = isAlive
        self.progress = progress
        self.titles = titles
        self.codexThreadTitle = codexThreadTitleLookup(codexHome: home.appendingPathComponent(".codex"), run: run)
    }

    private struct Found {
        var ide: (pid: Int32, appPath: String)
        var cwd: String
        var session: MonitoredSession
    }

    public func scan(excludingIdePids: Set<Int32>) -> [IdeInstance] {
        let procs = parsePs(run("/bin/ps", ["-axo", "pid=,ppid=,comm="]))
        let byPid = Dictionary(procs.map { ($0.pid, $0) }, uniquingKeysWith: { a, _ in a })
        var appCache: [String: String?] = [:]
        let jetBrains: (String) -> String? = { path in
            if let cached = appCache[path] { return cached }
            let value = isJetBrainsApp(path)
            appCache[path] = value
            return value
        }
        func ide(of pid: Int32) -> (pid: Int32, appPath: String)? {
            guard let hit = ideAncestor(of: pid, procs: byPid, isJetBrainsApp: jetBrains),
                  !excludingIdePids.contains(hit.pid) else { return nil }
            return hit
        }

        var found: [Found] = []
        for runtime in loadClaudeRuntimes(dir: home.appendingPathComponent(".claude/sessions"))
        where isAlive(runtime.pid) && byPid[runtime.pid] != nil {
            guard let cwd = runtime.cwd, let hit = ide(of: runtime.pid) else { continue }
            let transcript = claudeTranscriptURL(home: home, cwd: cwd, sessionId: runtime.sessionId)
            let progress = self.progress.latest(in: transcript)
            found.append(Found(ide: hit, cwd: cwd, session: MonitoredSession(
                id: "claude:\(runtime.sessionId)", tabId: nil, agent: "claude",
                // 不用 runtime.name：那是 CLI 的内部代号，界面上看不到（见 SessionTitles.swift）
                title: titles.title(of: transcript) ?? String(runtime.sessionId.prefix(8)),
                state: claudeState(runtime.status), lastTurn: nil,
                percent: progress?.percent, message: progress?.message, unread: false)))
        }
        for proc in procs where (proc.path as NSString).lastPathComponent == "codex" {
            guard let hit = ide(of: proc.pid) else { continue }
            // -n -P 不做 DNS/端口名反查，-b -w 不在失效的网络挂载上阻塞（codex 开着 HTTPS 连接）
            let lsof = run("/usr/sbin/lsof", ["-n", "-P", "-b", "-w", "-Fn", "-p", String(proc.pid)])
            guard let rollout = codexRolloutPath(lsofOutput: lsof), let cwd = codexCwd(lsofOutput: lsof) else { continue }
            let url = URL(fileURLWithPath: rollout)
            let progress = self.progress.latest(in: url)
            let name = url.deletingPathExtension().lastPathComponent
            found.append(Found(ide: hit, cwd: cwd, session: MonitoredSession(
                id: "codex:\(rollout)", tabId: nil, agent: "codex",
                title: codexTitle(rollout: url, lookup: codexThreadTitle) ?? "Codex " + String(name.suffix(8)),
                state: codexState(tail: tailLines(of: url)), lastTurn: nil,
                percent: progress?.percent, message: progress?.message, unread: false)))
        }

        return Dictionary(grouping: found, by: { $0.ide.pid }).map { pid, items in
            let appPath = items[0].ide.appPath
            let projects = Dictionary(grouping: items, by: \.cwd).map { cwd, group in
                MonitoredProject(id: cwd, name: (cwd as NSString).lastPathComponent, path: cwd,
                                 sessions: group.map(\.session).sorted { $0.title < $1.title })
            }
            return IdeInstance(id: pid, name: ((appPath as NSString).lastPathComponent as NSString).deletingPathExtension,
                               appPath: appPath, mode: .standalone, status: .ok, projects: projects)
        }
    }
}
