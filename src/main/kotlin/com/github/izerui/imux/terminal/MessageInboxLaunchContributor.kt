package com.github.izerui.imux.terminal

import com.github.izerui.imux.launch.bundledClaudeModDir
import com.github.izerui.imux.model.AgentType
import com.intellij.openapi.project.Project

/**
 * 启动时给收件端要的东西（见 [com.github.izerui.imux.model.MessageDelivery]）：
 * - Claude Code：`--plugin-dir` 带上打包的 `imux-inbox` mod；找不到打包的 mod 时什么都不加（照旧粘贴）。更旧的、不加载 mod 的版本
 *   带上也只是被忽略，mod 自己在没有提交接口的版本里也不取信。启动前不查版本（查要起进程，会拖慢打开）。
 * - Freehand：给注入脚本一个变量 [FREEHAND_INBOX_ENV]，它读到才装收件（后台调用不经终端、不带这个变量，就不装）。
 * - Pi：会话工具扩展本来就带（`pi-imux-mcp.js`，有会话工具的地址与令牌就取信），这里不加。
 * - Codex：imux 起 `codex queue` 进程送进去，不用启动时带什么。
 */
class MessageInboxLaunchContributor : TerminalLaunchContributor {
    override suspend fun prepare(project: Project, tabId: String, agentType: AgentType): TerminalLaunchContribution =
        messageInboxLaunch(agentType.messageDelivery, ::bundledClaudeModDir)
}
