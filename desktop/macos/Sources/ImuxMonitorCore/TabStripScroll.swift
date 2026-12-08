import Foundation

/// 顶部工程标签条放不下时的横向滚动计算，与界面无关，便于单测。
///
/// `offset` 是内容向左移出去的距离：0 表示最左端在视口里，`maxOffset` 表示最右端在视口里。
public struct TabStripScroll: Equatable, Sendable {
    /// 所有标签排成一行的总宽度。
    public var contentWidth: Double
    /// 标签条可见区域的宽度。
    public var viewWidth: Double

    public init(contentWidth: Double, viewWidth: Double) {
        self.contentWidth = contentWidth
        self.viewWidth = viewWidth
    }

    public var maxOffset: Double { max(0, contentWidth - viewWidth) }
    /// 一行放得下就不滚，也不出箭头。
    public var overflows: Bool { maxOffset > 0.5 }

    public func clamp(_ offset: Double) -> Double { min(max(offset, 0), maxOffset) }

    /// 左边还有被挡住的标签（显示 ‹）。
    public func canScrollLeft(_ offset: Double) -> Bool { clamp(offset) > 0.5 }
    /// 右边还有被挡住的标签（显示 ›）。
    public func canScrollRight(_ offset: Double) -> Bool { clamp(offset) < maxOffset - 0.5 }

    /// 点 ‹ › 翻一屏：挪可见宽度的 80%，留一截上一屏的标签，看得出接在哪。
    public func page(_ offset: Double, forward: Bool) -> Double {
        clamp(offset + (forward ? 1 : -1) * viewWidth * 0.8)
    }

    /// 滚轮 / 触控板：横向手势直接用横向分量；普通鼠标只有竖向滚轮，竖向也当横向用（同按住 Shift 滚动的方向）。
    /// `precise` 为 false 时增量是「行」，乘一个行高换成点。
    public func scrolled(_ offset: Double, deltaX: Double, deltaY: Double, precise: Bool) -> Double {
        let delta = abs(deltaX) > abs(deltaY) ? deltaX : deltaY
        return clamp(offset - delta * (precise ? 1 : Self.lineStep))
    }

    static let lineStep: Double = 24

    /// 第 `index` 个标签在整行里的左右边界：行首留白 + 前面各标签宽度 + 间距。
    /// 有标签还没量出宽度（nil）时返回 nil，不拿残缺的数去挪。
    public static func span(of index: Int, widths: [Double?], leading: Double, spacing: Double) -> (minX: Double, maxX: Double)? {
        guard widths.indices.contains(index) else { return nil }
        var x = leading
        for i in 0..<index {
            guard let w = widths[i] else { return nil }
            x += w + spacing
        }
        guard let w = widths[index] else { return nil }
        return (x, x + w)
    }

    /// 让选中的标签完整露出来：已经整个看得见就不动（点可见的标签时标签条不乱跑）；
    /// 被挡住时只挪到刚好露出，并在那一侧多留 `margin`（盖在边上的箭头与渐隐占的宽度），让下一个标签也露个头。
    public func reveal(_ offset: Double, minX: Double, maxX: Double, margin: Double) -> Double {
        let current = clamp(offset)
        if minX - current < margin { return clamp(minX - margin) }
        if maxX - current > viewWidth - margin { return clamp(maxX - viewWidth + margin) }
        return current
    }
}
