import AppKit
import ImuxMonitorCore
import SwiftUI

extension EnvironmentValues {
    /// 收起面板（Esc、跳转之后）。
    @Entry var closePanel: () -> Void = {}
}

/// 菜单栏图标与弹出面板。
///
/// 不用 SwiftUI 的 `MenuBarExtra`：它的面板总是左边对齐图标、往右展开，位置改不了。
/// 这里自己放图标、自己弹面板，面板居中对准图标，靠近屏幕边缘时自动往里收；
/// 面板高度随内容变化时顶部始终贴着菜单栏。系统原来替我们管的几件事在这里补齐：
/// 点图标开关、点面板外面 / 按 Esc / 切到别的应用（如跳转到 IDE）时收起、打开期间图标保持按下、
/// 弹出后键盘直接可用。
@MainActor
final class StatusBarController: NSObject, NSWindowDelegate {
    private let store: MonitorStore
    private let item = StatusBarController.makeStatusItem()
    private let panel = AnchoredPanel()
    private var outsideClickMonitor: Any?
    private var appActivationObserver: NSObjectProtocol?
    /// 第几次打开面板。跳转结束后只收起发起跳转的那一次：跳转期间面板已收起、用户又打开看失败原因时，不能把新面板关掉。
    private var generation = 0

    init(store: MonitorStore) {
        self.store = store
        super.init()
        installLabel()
        panel.delegate = self
    }

    // MARK: 菜单栏图标

    /// 菜单栏图标存位置用的名字。系统按「离屏幕右边多远」记在本应用的偏好设置里，
    /// 键名是 `NSStatusItem Preferred Position <名字>`；用户按住 ⌘ 拖动图标后系统会改写它。
    /// （早先试过的名字 `ImuxMonitor` 写的是「贴着控制中心」，已弃用，启动时清掉。）
    static let autosaveName = "ImuxMonitorStatusItem"
    private static let retiredAutosaveNames = ["ImuxMonitor"]

    /// 建菜单栏图标。还没记过位置时，放到所有系统图标的左边、其他应用图标的右边
    /// （不这样做，系统会把新启动的图标放在最左边，带刘海的屏幕上一旦多出勿扰「月牙」等图标，
    /// 它就被挤到刘海后面看不见了）。用户自己拖过之后就尊重用户的摆放。
    static func makeStatusItem(defaults: UserDefaults = .standard) -> NSStatusItem {
        for name in retiredAutosaveNames {
            defaults.removeObject(forKey: MenuBarPlacement.positionKeyPrefix + name)
        }
        let key = MenuBarPlacement.positionKeyPrefix + autosaveName
        if defaults.object(forKey: key) == nil,
           let position = MenuBarPlacement.initialPosition(preferences: systemStatusItemPreferences()) {
            defaults.set(position, forKey: key)
        }
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        item.autosaveName = autosaveName
        return item
    }

    /// 读出系统自带应用（`com.apple.` 开头）偏好设置里记的菜单栏图标位置。只在第一次放图标时读一次。
    private static func systemStatusItemPreferences() -> [String: [String: Any]] {
        let folder = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Preferences")
        let files = (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []
        var result: [String: [String: Any]] = [:]
        for file in files where file.hasPrefix("com.apple.") && file.hasSuffix(".plist") {
            let domain = String(file.dropLast(".plist".count)) as CFString
            guard let keys = CFPreferencesCopyKeyList(domain, kCFPreferencesCurrentUser, kCFPreferencesAnyHost) as? [String]
            else { continue }
            let positionKeys = keys.filter { $0.hasPrefix(MenuBarPlacement.positionKeyPrefix) }
            guard !positionKeys.isEmpty,
                  let values = CFPreferencesCopyMultiple(positionKeys as CFArray, domain, kCFPreferencesCurrentUser, kCFPreferencesAnyHost) as? [String: Any]
            else { continue }
            result[domain as String] = values
        }
        return result
    }

    private func installLabel() {
        guard let button = item.button else { return }
        button.target = self
        button.action = #selector(toggle)
        button.sendAction(on: [.leftMouseDown])
        let label = PassThroughHostingView(rootView: AnyView(
            MenuBarLabel(onWidth: { [weak self] width in self?.item.length = ceil(width) + 8 })
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .environment(store)))
        label.frame = button.bounds
        label.autoresizingMask = [.width, .height]
        button.addSubview(label)
        item.length = 30
    }

    // MARK: 面板

    @objc private func toggle() {
        panel.isVisible ? close() : open()
    }

    private func open() {
        guard let button = item.button, let buttonWindow = button.window else { return }
        let rect = buttonWindow.convertToScreen(button.convert(button.bounds, to: nil))
        // 面板顶边与菜单栏底边之间留一点缝，与系统菜单栏弹窗一致
        panel.anchor = NSPoint(x: rect.midX, y: rect.minY - 4)
        panel.anchorScreen = buttonWindow.screen ?? NSScreen.main
        // 每次打开都换一份新的界面：选中项、焦点从头开始，打开 / 关闭的回调也都会触发
        generation += 1
        let opened = generation
        let host = NSHostingController(rootView: AnyView(
            PanelChrome { PanelView() }
                .environment(store)
                .environment(\.closePanel, { [weak self] in
                    guard let self, self.generation == opened else { return }
                    self.close()
                })))
        host.sizingOptions = [.preferredContentSize]
        panel.contentViewController = host
        panel.setContentSize(host.view.fittingSize)
        panel.makeKeyAndOrderFront(nil)
        // 按钮在鼠标抬起时会复原高亮，放到下一轮再设，面板开着期间才一直保持按下
        DispatchQueue.main.async { [weak self] in
            if self?.panel.isVisible == true { button.highlight(true) }
        }
        // ⌘Tab、调度中心切到别的应用时收起：面板不激活本应用，那种切换不一定让它失去焦点
        appActivationObserver = NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.didActivateApplicationNotification, object: nil, queue: .main
        ) { [weak self] note in
            let app = note.userInfo?[NSWorkspace.applicationUserInfoKey] as? NSRunningApplication
            guard app?.processIdentifier != ProcessInfo.processInfo.processIdentifier else { return }
            MainActor.assumeIsolated { self?.close() }
        }
        outsideClickMonitor = NSEvent.addGlobalMonitorForEvents(matching: [.leftMouseDown, .rightMouseDown]) { [weak self] _ in
            MainActor.assumeIsolated { self?.close() }
        }
    }

    private func close() {
        guard panel.isVisible else { return }
        panel.orderOut(nil)
        panel.contentViewController = nil
        item.button?.highlight(false)
        if let monitor = outsideClickMonitor {
            NSEvent.removeMonitor(monitor)
            outsideClickMonitor = nil
        }
        if let observer = appActivationObserver {
            NSWorkspace.shared.notificationCenter.removeObserver(observer)
            appActivationObserver = nil
        }
    }

    /// 面板失去焦点（切到别的应用，比如跳转把 IDE 拉到了前台）就收起，与系统菜单栏弹窗一致。
    func windowDidResignKey(_ notification: Notification) {
        // 点菜单栏图标本身也会让面板失去焦点；这时交给按钮去开关，否则会「先收起、按钮又打开」
        if let event = NSApp.currentEvent, event.type == .leftMouseDown, event.window === item.button?.window { return }
        close()
    }

    #if DEBUG
    /// 仅调试版：不经点击直接弹出面板（脚本点不了菜单栏图标），用来截图检查位置。
    func debugOpen() { open() }
    #endif
}

/// 居中对准菜单栏图标的面板：不管内容怎么变高变矮，顶边贴着 `anchor.y`、水平中心对准 `anchor.x`，
/// 超出屏幕就往里收。
final class AnchoredPanel: NSPanel {
    var anchor = NSPoint.zero
    var anchorScreen: NSScreen?

    init() {
        super.init(contentRect: NSRect(x: 0, y: 0, width: 400, height: 300),
                   styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: true)
        level = .popUpMenu
        isOpaque = false
        backgroundColor = .clear
        hasShadow = true
        hidesOnDeactivate = false
        isReleasedWhenClosed = false
        collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .transient]
    }

    // 无边框面板默认不能成为键盘焦点窗口，那样 ↑↓、回车、Esc 都收不到
    override var canBecomeKey: Bool { true }


    override func setContentSize(_ size: NSSize) {
        setFrame(frameRect(forContentRect: NSRect(origin: .zero, size: size)), display: true)
    }

    override func setFrame(_ frameRect: NSRect, display flag: Bool) {
        super.setFrame(placed(frameRect), display: flag)
        invalidateShadow()
    }

    override func setFrame(_ frameRect: NSRect, display displayFlag: Bool, animate animateFlag: Bool) {
        super.setFrame(placed(frameRect), display: displayFlag, animate: animateFlag)
        invalidateShadow()
    }

    private func placed(_ rect: NSRect) -> NSRect {
        var frame = rect
        frame.origin.y = anchor.y - frame.height
        frame.origin.x = anchor.x - frame.width / 2
        if let visible = (anchorScreen ?? screen ?? NSScreen.main)?.visibleFrame {
            let margin: CGFloat = 6
            frame.origin.x = min(max(frame.origin.x, visible.minX + margin), visible.maxX - margin - frame.width)
        }
        return frame
    }
}

/// 面板的外观：系统弹窗的毛玻璃底、圆角、一圈细边。
struct PanelChrome<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: 12, style: .continuous)
        content()
            .background(VisualEffectBackground())
            .clipShape(shape)
            .overlay(shape.strokeBorder(Color.primary.opacity(0.1), lineWidth: 0.5))
    }
}

private struct VisualEffectBackground: NSViewRepresentable {
    func makeNSView(context: Context) -> NSVisualEffectView {
        let view = NSVisualEffectView()
        view.material = .popover
        view.blendingMode = .behindWindow
        view.state = .active
        return view
    }

    func updateNSView(_ nsView: NSVisualEffectView, context: Context) {}
}

/// 放在菜单栏按钮里的 SwiftUI 图标：自己不接鼠标，点击交给按钮。
private final class PassThroughHostingView: NSHostingView<AnyView> {
    override func hitTest(_ point: NSPoint) -> NSView? { nil }
}
