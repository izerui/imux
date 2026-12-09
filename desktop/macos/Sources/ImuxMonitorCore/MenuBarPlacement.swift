import Foundation

/// 菜单栏图标第一次出现时放在哪里。
///
/// 系统把每个菜单栏图标「离屏幕右边多远」记在各自应用的偏好设置里，键名是
/// `NSStatusItem Preferred Position <名字>`，数越小越靠右。系统自带的图标（控制中心、Wi‑Fi、电池、
/// 声音、勿扰月牙、输入法……）都来自 `com.apple.` 开头的应用。监视器的图标要排在它们左边、
/// 其他第三方应用的右边：这样系统图标保持原位，月牙出现时被挤走的是别的应用，不是监视器。
public enum MenuBarPlacement {
    public static let positionKeyPrefix = "NSStatusItem Preferred Position "

    /// 比所有系统图标都再靠左一点。没读到任何系统图标时返回 nil，交给系统按默认方式放。
    /// - Parameter preferences: 应用标识 → 该应用偏好设置里的「图标位置」键值。
    public static func initialPosition(preferences: [String: [String: Any]]) -> Double? {
        let system = preferences
            .filter { $0.key.hasPrefix("com.apple.") }
            .flatMap { $0.value }
            .filter { $0.key.hasPrefix(positionKeyPrefix) }
            .compactMap { ($0.value as? NSNumber)?.doubleValue }
        guard let leftmost = system.max() else { return nil }
        return leftmost + 1
    }
}
