package com.github.izerui.imux.terminal

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「压缩上下文」只对有 `/compact` 的家可用：没有的家（名单上 hasCompactCommand 为否）按钮置灰、点了也不发，提示写明原因。
 * 现有三家都有这条命令，没有一家能走到置灰那条路，这里钉住三处都看了名单。
 */
class CompactCommandSourceTest {
    @Test
    fun `按钮可用、真正发送、提示文字三处都看名单上有没有压缩命令`() {
        val tool = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/SessionInfoTool.kt")
        val code = tool.compact(tool.normalized)
        assertTrue("按钮可用", code.contains(tool.compact("compactable = file.agentType.hasCompactCommand && terminalRunning()")))
        // 弹窗和图标组的按钮都经 sendCompact 发出，挡在那里两处都管得到
        assertTrue("弹窗经共用的发送函数发出", tool.compact(tool.bodyAfter("fun compact(): Boolean", '{')).contains(tool.compact("!sendCompact(project, file)")))
        assertTrue("真正发送前再挡一次", tool.compact(tool.bodyAfter("internal fun sendCompact(project: Project, file: AgentTerminalVirtualFile): Boolean", '{')).contains(tool.compact("if (!file.agentType.hasCompactCommand) return false")))
        val editor = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt")
        assertTrue("图标组的按钮只给有压缩命令的家", editor.compact(editor.normalized).contains(editor.compact("compact = if (virtualFile.agentType.hasCompactCommand) { { sendCompact(project, virtualFile) } } else null")))
        val panel = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/SessionInfoPanel.kt")
        assertTrue("提示写明原因", panel.normalized.contains("session.info.compact.unsupported"))
    }
}
