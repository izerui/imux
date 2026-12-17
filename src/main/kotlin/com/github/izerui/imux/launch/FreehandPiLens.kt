package com.github.izerui.imux.launch

import java.nio.file.Files
import java.nio.file.Path

/**
 * freehand 用的 pi-lens（代码智能）：imux 在自己的目录 `~/.imux/mcp/pi-lens` 里单独装一份，不放进 `~/.freehand`、不改它的配置，
 * 也不和 Pi（`~/.pi/agent/npm`，依赖 Pi 宿主供给两个包）、Codex（`~/.codex/mcp/pi-lens`）那两份混用——理由同 Codex 的隔离安装。
 * 装好以后，freehand 启动时由注入带进它的服务列表，作为常驻服务（不常驻每次调用都要重启语言服务器，实测首次约 1 秒、之后约 0.14 秒）。
 * 安装与状态在设置的代码智能体检页（freehand 一组）。
 */
internal fun freehandPiLensHome(userHome: Path): Path = userHome.resolve(".imux").resolve("mcp").resolve("pi-lens")

/** 隔离安装里 pi-lens MCP 的 Node 入口（交给 node 读，不依赖执行位，理由见 Codex 那一份的说明）。 */
internal fun freehandPiLensServerScript(userHome: Path): Path =
    freehandPiLensHome(userHome).resolve("node_modules/pi-lens/dist/mcp/server.js")

/** 已经装好时，带给 freehand 的那一项服务（命令型、常驻）；没装返回 null。 */
internal fun freehandPiLensServer(userHome: Path = Path.of(System.getProperty("user.home"))): Pair<String, com.google.gson.JsonObject>? {
    val script = freehandPiLensServerScript(userHome).takeIf { Files.isRegularFile(it) } ?: return null
    return "pi-lens" to com.google.gson.JsonObject().apply {
        addProperty("command", "node")
        add("args", com.google.gson.JsonArray().apply { add(script.toString()) })
        addProperty("persistent", true)
    }
}
