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
    /// 跳转失败的原因。跳转时 IDE 会抢到前台、面板随之收起，所以提示要留到下次打开面板还看得到；
    /// 但一分钟后自动清掉，免得几小时后打开面板还挂着一条早已无关的失败。
    private(set) var lastJumpFailure: String? {
        didSet {
            failureExpiry?.cancel()
            guard lastJumpFailure != nil else { return }
            failureExpiry = Task { [weak self] in
                try? await Task.sleep(nanoseconds: 60_000_000_000)
                if !Task.isCancelled { self?.lastJumpFailure = nil }
            }
        }
    }
    @ObservationIgnored private var failureExpiry: Task<Void, Never>?
    /// 最近一次刷新完成的时刻，面板底部显示「几秒前更新」。
    private(set) var lastUpdated: Date?
    /// 用户点了刷新（⌘R）、还没刷完：刷新图标转圈。
    private(set) var manualRefreshing = false
    /// 等你确认的会话变多时加一，菜单栏小脸借此晃一下提醒。
    private(set) var waitingBumps = 0
    /// 面板顶部选中的工程标签（`projectKey`）；nil 为全部。工程没了自动回到全部。
    var selectedProject: String?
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
    /// 刷新进行中有人要求再刷一次。
    private var refreshRequested = false
    private var sleepToken = 0
    /// 最近一次完成的刷新是什么时候开始的（手动刷新据此判断数据是不是按下之后取的）。
    private var lastRefreshStarted: Date?
    private var standaloneScanned = false
    private var baselineReady = false

    var summary: MenuBarSummary { menuBarSummary(instances) }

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
                self.standaloneScanned = true
                if found != self.standaloneCache {
                    self.standaloneCache = found
                    self.refreshNow()
                }
                try? await Task.sleep(nanoseconds: 3_000_000_000)
            }
        }
    }

    /// 打断当前等待，立刻刷新一次。正在刷新时记下来，这次刷完不再等、马上再刷一次——
    /// 否则正在跑的那次用的是请求之前的数据。
    func refreshNow() {
        if let pending = wake {
            wake = nil
            pending.resume()
        } else {
            refreshRequested = true
        }
    }

    func retry() {
        refreshNow()
    }

    /// 手动刷新：图标至少转半秒，太快了用户看不出「刷过了」。
    func manualRefresh() {
        guard !manualRefreshing else { return }
        manualRefreshing = true
        let started = Date()
        refreshNow()
        Task { [weak self] in
            // 等一次「按下之后才开始」的刷新完成，不拿正在跑的那次充数
            while let self, self.lastRefreshStarted.map({ $0 < started }) ?? true {
                try? await Task.sleep(nanoseconds: 50_000_000)
            }
            try? await Task.sleep(nanoseconds: 500_000_000)
            self?.manualRefreshing = false
        }
    }

    private func sleep(nanoseconds: UInt64) async {
        if refreshRequested {
            refreshRequested = false
            return
        }
        sleepToken &+= 1
        let token = sleepToken
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            wake = continuation
            Task { [weak self] in
                try? await Task.sleep(nanoseconds: nanoseconds)
                await MainActor.run {
                    // 只叫醒自己这一次等待：被提前叫醒后，这个计时器不能去叫醒下一次等待
                    guard let self, self.sleepToken == token, let pending = self.wake else { return }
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
        let began = Date()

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
        // 两路数据（增强接口、基础模式扫描）都到齐之前不算「新来了等待」：
        // 基础扫描比增强接口晚几秒出结果，那时等待数变多只是数据刚到，不能让小脸一启动就晃一下
        if baselineReady, menuBarSummary(next).waiting > menuBarSummary(instances).waiting { waitingBumps += 1 }
        if standaloneScanned { baselineReady = true }
        if next != instances { instances = next }
        if let selected = selectedProject, !projectTabs(next).contains(where: { $0.id == selected }) { selectedProject = nil }
        lastUpdated = Date()
        lastRefreshStarted = began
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
