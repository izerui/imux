import Foundation

/// 把增强模式的回答与独立模式的扫描合成一份列表。
///
/// - 增强模式请求失败的 IDE 显示为「连接失败」，不显示为空列表（用户会误以为没有会话）。
/// - 同一 IDE（pid 相同）已走增强模式时丢弃独立模式的结果，避免重复列出。
public func aggregate(
    enhanced: [(RegistryEntry, Result<[MonitoredProject], Error>)],
    standalone: [IdeInstance]
) -> [IdeInstance] {
    let enhancedInstances = enhanced.map { entry, result -> IdeInstance in
        let mode = InstanceMode.enhanced(port: entry.port, token: entry.token)
        switch result {
        case .success(let projects):
            return IdeInstance(id: entry.pid, name: entry.ideName, appPath: nil, mode: mode, status: .ok, projects: projects)
        case .failure(let error):
            return IdeInstance(id: entry.pid, name: entry.ideName, appPath: nil, mode: mode,
                               status: .failed(error.localizedDescription), projects: [])
        }
    }
    let enhancedPids = Set(enhanced.map { $0.0.pid })
    return (enhancedInstances + standalone.filter { !enhancedPids.contains($0.id) })
        .map { instance in
            var sorted = instance
            sorted.projects.sort { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
            return sorted
        }
        .sorted {
            let order = $0.name.localizedStandardCompare($1.name)
            return order == .orderedSame ? $0.id < $1.id : order == .orderedAscending
        }
}

