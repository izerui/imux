import XCTest
@testable import ImuxMonitorCore

final class TabStripScrollTests: XCTestCase {
    /// 6 个工程排开 1000 宽，面板里只看得见 400。
    private let strip = TabStripScroll(contentWidth: 1000, viewWidth: 400)

    func testFitsInOneRowNeverScrollsOrShowsArrows() {
        let fits = TabStripScroll(contentWidth: 300, viewWidth: 400)
        XCTAssertFalse(fits.overflows)
        XCTAssertEqual(fits.scrolled(0, deltaX: 0, deltaY: -5, precise: false), 0)
        XCTAssertFalse(fits.canScrollLeft(0))
        XCTAssertFalse(fits.canScrollRight(0))
    }

    func testArrowsShowOnlyTowardHiddenTabs() {
        XCTAssertFalse(strip.canScrollLeft(0), "在最左端不该有 ‹")
        XCTAssertTrue(strip.canScrollRight(0), "右边有被挡住的工程要有 ›")
        XCTAssertTrue(strip.canScrollLeft(300))
        XCTAssertTrue(strip.canScrollRight(300))
        XCTAssertTrue(strip.canScrollLeft(600))
        XCTAssertFalse(strip.canScrollRight(600), "滚到最右端不该再有 ›")
    }

    func testPageMovesMostOfAScreenAndStopsAtEnds() {
        XCTAssertEqual(strip.page(0, forward: true), 320)
        XCTAssertEqual(strip.page(320, forward: true), 600, "翻过头停在最右端")
        XCTAssertEqual(strip.page(600, forward: false), 280)
        XCTAssertEqual(strip.page(100, forward: false), 0, "翻过头停在最左端")
    }

    /// 普通鼠标只有竖向滚轮：往下滚（deltaY 为负）要能看到右边的工程，往上滚回到左边。
    func testVerticalMouseWheelScrollsSideways() {
        XCTAssertEqual(strip.scrolled(0, deltaX: 0, deltaY: -1, precise: false), 24)
        XCTAssertEqual(strip.scrolled(100, deltaX: 0, deltaY: 1, precise: false), 76)
    }

    func testTrackpadUsesTheDominantAxisInPoints() {
        XCTAssertEqual(strip.scrolled(100, deltaX: -30, deltaY: 2, precise: true), 130, "左右扫动走横向分量")
        XCTAssertEqual(strip.scrolled(100, deltaX: 1, deltaY: -10, precise: true), 110, "上下扫动也能滚")
        XCTAssertEqual(strip.scrolled(590, deltaX: -50, deltaY: 0, precise: true), 600, "滚不过最右端")
        XCTAssertEqual(strip.scrolled(10, deltaX: 50, deltaY: 0, precise: true), 0, "滚不过最左端")
    }

    func testRevealLeavesVisibleTabsAlone() {
        XCTAssertEqual(strip.reveal(100, minX: 200, maxX: 300, margin: 28), 100, "整个看得见的标签，点它不挪")
    }

    func testRevealScrollsHiddenTabIntoViewWithMargin() {
        XCTAssertEqual(strip.reveal(0, minX: 500, maxX: 580, margin: 28), 208, "右边被挡住：挪到刚好露出并留出边距")
        XCTAssertEqual(strip.reveal(400, minX: 300, maxX: 380, margin: 28), 272, "左边被挡住：同理")
        XCTAssertEqual(strip.reveal(300, minX: 8, maxX: 80, margin: 28), 0, "第一个标签：回到最左端")
        XCTAssertEqual(strip.reveal(0, minX: 900, maxX: 992, margin: 28), 600, "最后一个标签：不超过最右端")
    }

    func testSpanAddsUpPreviousWidthsAndSpacing() {
        let widths: [Double?] = [50, 100, 80]
        XCTAssertEqual(TabStripScroll.span(of: 0, widths: widths, leading: 8, spacing: 4)?.minX, 8)
        XCTAssertEqual(TabStripScroll.span(of: 0, widths: widths, leading: 8, spacing: 4)?.maxX, 58)
        XCTAssertEqual(TabStripScroll.span(of: 2, widths: widths, leading: 8, spacing: 4)?.minX, 166)
        XCTAssertEqual(TabStripScroll.span(of: 2, widths: widths, leading: 8, spacing: 4)?.maxX, 246)
    }

    func testSpanRefusesUnmeasuredOrMissingTabs() {
        XCTAssertNil(TabStripScroll.span(of: 2, widths: [50, nil, 80], leading: 8, spacing: 4), "前面有标签没量出宽度")
        XCTAssertNil(TabStripScroll.span(of: 1, widths: [50, nil], leading: 8, spacing: 4), "自己没量出宽度")
        XCTAssertNil(TabStripScroll.span(of: 3, widths: [50], leading: 8, spacing: 4), "下标越界（工程刚关掉）")
    }

    func testShrinkingContentClampsOffset() {
        let shrunk = TabStripScroll(contentWidth: 500, viewWidth: 400)
        XCTAssertEqual(shrunk.clamp(600), 100, "关掉几个工程后不能停在空白处")
    }
}
