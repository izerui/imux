import AppKit
import Foundation
import ImuxMonitorCore
import Observation

enum JumpOutcome: Equatable {
    case ok, notFound, failed
}

/// 全部 IDE 实例的当前状态与刷新节奏。
///
/// 刷新：面板开着时每 1 秒一次，关着时每 3 秒一次（菜单栏数字要跟得上）；
/// 登记目录有变化（IDE 启动/退出）立即刷新。独立模式的 `ps`/`lsof` 至多每 3 秒一次。
@MainActor
@Observable
final class MonitorStore {
    private(set) var instances: [IdeInstance] = []
    private(set) var lastJumpFailure: String?
    /// 面板开着时按快节奏刷新。
    private var panelVisible = false

    private let registry = InstanceRegistry()
    private let client = PluginClient()
    private let scanner = StandaloneScanner()
    private var standaloneCache: [IdeInstance] = []
    private var enhancedPids: Set<Int32> = []
    private var loop: Task<Void, Never>?
    private var standaloneLoop: Task<Void, Never>?
    private var wake: CheckedContinuation<Void, Never>?
    private var dirSource: DispatchSourceFileSystemObject?
    private var refreshing = false

    var summary: (waiting: Int, working: Int) { menuBarSummary(instances) }

    func setVisible(_ visible: Bool) {
        panelVisible = visible
        if visible { refreshNow() }
    }

    func start() {
        guard loop == nil else { return }
        watchRegistryDir()
        loop = Task { [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                await self.refresh()
                let interval: UInt64 = self.panelVisible ? 1_000_000_000 : 3_000_000_000
                await self.sleep(nanoseconds: interval)
            }
        }
        // 独立模式要跑 ps / lsof，可能慢甚至卡住：单独一条循环，卡住也不拖累增强模式和菜单栏数字
        standaloneLoop = Task { [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                let scanner = self.scanner
                let exclude = self.enhancedPids
                let found = await Task.detached { scanner.scan(excludingIdePids: exclude) }.value
                if found != self.standaloneCache {
                    self.standaloneCache = found
                    self.refreshNow()
                }
                try? await Task.sleep(nanoseconds: 3_000_000_000)
            }
        }
    }

    /// 打断当前等待，立刻刷新一次。
    func refreshNow() {
        wake?.resume()
        wake = nil
    }

    func retry() {
        refreshNow()
    }

    private func sleep(nanoseconds: UInt64) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            wake = continuation
            Task { [weak self] in
                try? await Task.sleep(nanoseconds: nanoseconds)
                await MainActor.run {
                    guard let self, let pending = self.wake else { return }
                    self.wake = nil
                    pending.resume()
                }
            }
        }
    }

    private func refresh() async {
        guard !refreshing else { return }
        refreshing = true
        defer { refreshing = false }

        let registry = self.registry
        let client = self.client
        let entries = await Task.detached { registry.load() }.value
        let enhanced = await withTaskGroup(of: (Int, RegistryEntry, Result<[MonitoredProject], Error>).self) { group in
            for (index, entry) in entries.enumerated() {
                group.addTask {
                    do { return (index, entry, .success(try await client.sessions(entry))) }
                    catch { return (index, entry, .failure(error)) }
                }
            }
            var results: [(Int, RegistryEntry, Result<[MonitoredProject], Error>)] = []
            for await item in group { results.append(item) }
            return results.sorted { $0.0 < $1.0 }.map { ($0.1, $0.2) }
        }

        enhancedPids = Set(entries.map(\.pid))
        let next = aggregate(enhanced: enhanced, standalone: standaloneCache)
        if next != instances { instances = next }
    }

    /// 跳转：先把 IDE 进程拉到前台（macOS 不允许后台进程自己抢前台），再请插件选中标签；
    /// 独立模式只能让 IDE 聚焦那个工程目录的窗口。
    func jump(_ instance: IdeInstance, _ project: MonitoredProject, _ session: MonitoredSession?) async -> JumpOutcome {
        lastJumpFailure = nil
        NSRunningApplication(processIdentifier: instance.id)?.activate()
        switch instance.mode {
        case .enhanced(let port, let token):
            guard let tabId = session?.tabId else { return .ok }
            let entry = RegistryEntry(pid: instance.id, port: port, token: token, ideName: instance.name, pluginVersion: nil, protocol: 1)
            do {
                if try await client.focus(entry, projectId: project.id, tabId: tabId) { return .ok }
                lastJumpFailure = String(localized: "jump.notFound")
                refreshNow()
                return .notFound
            } catch let error as PluginError where error.isBusy {
                lastJumpFailure = String(localized: "jump.busy")
                return .failed
            } catch {
                lastJumpFailure = String(localized: "jump.failed") + " " + error.localizedDescription
                refreshNow()
                return .failed
            }
        case .standalone:
            // 用 IDE 自带的启动器（`<app>/Contents/MacOS/idea` 等）把路径交给正在运行的 IDE，
            // 它会聚焦已打开的那个工程窗口。实测 `open -a <app> <目录>` 在多个工程合并成窗口标签时切不过去。
            // 交给 IDE 的必须是工程根目录：CLI 若在子目录里启动，把子目录交过去会被当成新工程打开。
            // 找不到工程根就只把 IDE 拉到前台（上面已 activate），不调启动器。
            guard let app = instance.appPath, let cwd = project.path, let path = projectRoot(of: cwd),
                  let launcher = Bundle(path: app)?.executableURL else { return .ok }
            let process = Process()
            process.executableURL = launcher
            process.arguments = [path]
            process.standardOutput = FileHandle.nullDevice
            process.standardError = FileHandle.nullDevice
            do { try process.run() } catch {
                lastJumpFailure = String(localized: "jump.failed") + " " + error.localizedDescription
                return .failed
            }
            return .ok
        }
    }

    /// 监听登记目录：IDE 启动或退出时立即刷新，而不是等下一拍。
    private func watchRegistryDir() {
        let dir = registry.dir
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let fd = open(dir.path, O_EVTONLY)
        guard fd >= 0 else { return }
        let source = DispatchSource.makeFileSystemObjectSource(fileDescriptor: fd, eventMask: [.write, .delete, .rename], queue: .main)
        source.setEventHandler { [weak self] in
            MainActor.assumeIsolated { self?.refreshNow() }
        }
        source.setCancelHandler { close(fd) }
        source.resume()
        dirSource = source
    }
}
