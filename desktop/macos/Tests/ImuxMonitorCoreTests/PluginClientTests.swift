import XCTest
@testable import ImuxMonitorCore

final class FakeTransport: HTTPTransport, @unchecked Sendable {
    var requests: [URLRequest] = []
    var reply: (Data, Int)
    init(_ body: String, status: Int = 200) { reply = (Data(body.utf8), status) }
    func send(_ request: URLRequest) async throws -> (Data, Int) {
        requests.append(request)
        return reply
    }
}

let specSample = #"""
{ "protocol": 1, "ide": {"pid":123, "name":"IntelliJ IDEA 2026.2"},
  "projects": [ { "id": "h1", "name": "imux", "path": "/Users/a/imux",
    "sessions": [
      { "tabId": "t1", "key": "k1", "agent": "claude", "title": "修 bug", "state": "waiting",
        "lastTurn": "interrupted", "progress": {"percent": 40, "message": "跑测试", "reportedAt": 1}, "unread": true },
      { "tabId": "t2", "key": "k2", "agent": "pi", "title": "x", "state": "idle", "lastTurn": null, "progress": null, "unread": false, "future": 1 }
    ] } ] }
"""#

final class PluginClientTests: XCTestCase {
    let entry = RegistryEntry(pid: 123, port: 63342, token: "secret", ideName: "IDE", pluginVersion: nil, protocol: 1)

    func testDecodesSpecSample() throws {
        let projects = try decodeSessions(Data(specSample.utf8))
        XCTAssertEqual(projects.count, 1)
        XCTAssertEqual(projects[0].id, "h1")
        XCTAssertEqual(projects[0].path, "/Users/a/imux")
        let first = projects[0].sessions[0]
        XCTAssertEqual(first.tabId, "t1")
        XCTAssertEqual(first.state, .waiting)
        XCTAssertEqual(first.percent, 40)
        XCTAssertEqual(first.message, "跑测试")
        XCTAssertEqual(first.lastTurn, "interrupted")
        XCTAssertTrue(first.unread)
        let second = projects[0].sessions[1]
        XCTAssertNil(second.percent)
        XCTAssertEqual(second.agent, "pi")
    }

    func testSendsTokenHeader() async throws {
        let transport = FakeTransport(specSample)
        _ = try await PluginClient(transport: transport).sessions(entry)
        let request = try XCTUnwrap(transport.requests.first)
        XCTAssertEqual(request.value(forHTTPHeaderField: "x-imux-token"), "secret")
        XCTAssertEqual(request.url?.absoluteString, "http://127.0.0.1:63342/api/imux/desktop/sessions")
    }

    /// 标签在两次刷新之间被关掉：跳转应如实告诉用户「找不到」，而不是当成成功。
    func testFocus404ReturnsFalse() async throws {
        let transport = FakeTransport("{}", status: 404)
        let ok = try await PluginClient(transport: transport).focus(entry, projectId: "h1", tabId: "t1")
        XCTAssertFalse(ok)
        let request = try XCTUnwrap(transport.requests.first)
        XCTAssertEqual(request.httpMethod, "POST")
        let body = try JSONSerialization.jsonObject(with: try XCTUnwrap(request.httpBody)) as? [String: String]
        XCTAssertEqual(body, ["projectId": "h1", "tabId": "t1"])
    }

    func testFocus200ReturnsTrue() async throws {
        let ok = try await PluginClient(transport: FakeTransport("{}")).focus(entry, projectId: "h1", tabId: "t1")
        XCTAssertTrue(ok)
    }

    func testForbiddenIsAnError() async {
        do {
            _ = try await PluginClient(transport: FakeTransport("{}", status: 403)).sessions(entry)
            XCTFail("403 应抛错")
        } catch {}
    }

    /// IDE 弹着对话框时插件拒绝跳转（409）：要告诉用户「IDE 正忙」，而不是当成标签不在了。
    func testFocus409IsBusy() async {
        do {
            _ = try await PluginClient(transport: FakeTransport("{}", status: 409)).focus(entry, projectId: "h1", tabId: "t1")
            XCTFail("409 应抛错")
        } catch let error as PluginError {
            XCTAssertTrue(error.isBusy)
        } catch {
            XCTFail("应是 PluginError")
        }
    }
}
