import Foundation

/// 插件写的登记文件 `~/.imux/desktop/instances/<pid>.json`。字段见插件 `DesktopRegistry.kt`。
public struct RegistryEntry: Codable, Equatable, Sendable {
    public var pid: Int32
    public var port: Int
    public var token: String
    public var ideName: String
    public var pluginVersion: String?
    public var `protocol`: Int

    public init(pid: Int32, port: Int, token: String, ideName: String, pluginVersion: String?, protocol: Int) {
        self.pid = pid; self.port = port; self.token = token; self.ideName = ideName
        self.pluginVersion = pluginVersion; self.protocol = `protocol`
    }
}

public let supportedProtocol = 1

public func defaultInstancesDir() -> URL {
    FileManager.default.homeDirectoryForCurrentUser
        .appendingPathComponent(".imux/desktop/instances", isDirectory: true)
}

/// 登记是否仍然属于一个活着的 IDE。
///
/// 只看「进程在不在」不够：IDE 崩溃后 pid 可能被别的长期进程复用，那样会一直挂着一个永远连不上、
/// 点重试也没用的幽灵 IDE。插件总是在 IDE 启动之后才写登记，所以进程若比登记文件还晚启动，
/// 就说明 pid 已被复用。取不到启动时间时不误删。
public func registryStillValid(pidAlive: Bool, processStart: Date?, fileModified: Date) -> Bool {
    guard pidAlive else { return false }
    guard let processStart else { return true }
    return processStart <= fileModified.addingTimeInterval(2)
}

/// 进程的启动时刻（`sysctl` 的 `kp_proc.p_starttime`）；进程不在或取不到时为 nil。
public func processStartTime(_ pid: Int32) -> Date? {
    var info = kinfo_proc()
    var size = MemoryLayout<kinfo_proc>.stride
    var mib: [Int32] = [CTL_KERN, KERN_PROC, KERN_PROC_PID, pid]
    guard sysctl(&mib, 4, &info, &size, nil, 0) == 0, size > 0 else { return nil }
    let tv = info.kp_proc.p_un.__p_starttime
    guard tv.tv_sec > 0 else { return nil }
    return Date(timeIntervalSince1970: TimeInterval(tv.tv_sec) + TimeInterval(tv.tv_usec) / 1_000_000)
}

public struct InstanceRegistry: Sendable {
    public let dir: URL
    private let isAlive: @Sendable (Int32, Date) -> Bool

    public init(
        dir: URL = defaultInstancesDir(),
        isAlive: @escaping @Sendable (Int32, Date) -> Bool = { pid, modified in
            registryStillValid(pidAlive: kill(pid, 0) == 0, processStart: processStartTime(pid), fileModified: modified)
        }
    ) {
        self.dir = dir
        self.isAlive = isAlive
    }

    /// 读出全部有效登记。进程已不在（或 pid 已被复用）的登记文件顺手删掉（IDE 崩溃时来不及自己删）。
    public func load() -> [RegistryEntry] {
        let files = (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
        return files
            .filter { $0.pathExtension == "json" }
            .compactMap { url -> RegistryEntry? in
                guard let data = try? Data(contentsOf: url),
                      let entry = try? JSONDecoder().decode(RegistryEntry.self, from: data),
                      entry.protocol == supportedProtocol else { return nil }
                let modified = (try? url.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate ?? Date()
                guard isAlive(entry.pid, modified) else {
                    try? FileManager.default.removeItem(at: url)
                    return nil
                }
                return entry
            }
            .sorted { $0.pid < $1.pid }
    }
}
