import XCTest

/// 两种语言的文案键必须一一对应：少一个键，那种语言下界面就显示成键名。
final class LocalizationTests: XCTestCase {
    private func keys(_ lang: String) throws -> Set<String> {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("Resources/\(lang).lproj/Localizable.strings")
        let dict = try XCTUnwrap(NSDictionary(contentsOf: url) as? [String: String], "\(lang) 文案文件解析失败")
        return Set(dict.keys)
    }

    func testLocalizationKeysMatch() throws {
        let en = try keys("en")
        let zh = try keys("zh-Hans")
        XCTAssertFalse(en.isEmpty)
        XCTAssertEqual(en.subtracting(zh), [], "中文缺少的键")
        XCTAssertEqual(zh.subtracting(en), [], "英文缺少的键")
    }

    /// 源码里用到的文案键都要在文案文件里，否则界面显示键名。
    func testEveryKeyUsedInSourcesExists() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let sources = root.appendingPathComponent("Sources/ImuxMonitor")
        let files = FileManager.default.enumerator(at: sources, includingPropertiesForKeys: nil)!
            .compactMap { $0 as? URL }.filter { $0.pathExtension == "swift" }
        let pattern = try NSRegularExpression(pattern: #""((?:state|session|lastTurn|panel|mode|instance|jump|footer)\.[A-Za-z.]+)"#)
        var used = Set<String>()
        for file in files {
            let text = try String(contentsOf: file, encoding: .utf8)
            for m in pattern.matches(in: text, range: NSRange(text.startIndex..., in: text)) {
                used.insert(String(text[Range(m.range(at: 1), in: text)!]))
            }
        }
        XCTAssertFalse(used.isEmpty)
        let known = try keys("en").map { $0.replacingOccurrences(of: " %@", with: "").replacingOccurrences(of: " %lld", with: "").replacingOccurrences(of: " %@", with: "") }
        XCTAssertEqual(used.subtracting(known), [])
    }
}
