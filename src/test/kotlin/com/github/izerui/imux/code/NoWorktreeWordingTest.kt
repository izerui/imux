package com.github.izerui.imux.code

import com.github.izerui.imux.SourceCode
import java.io.File
import com.github.izerui.imux.code.design.DesignHit
import com.github.izerui.imux.code.design.designNudgeText
import com.github.izerui.imux.settings.GuidanceRole
import com.github.izerui.imux.settings.agentGuidance
import org.junit.Assert.assertFalse
import org.junit.Test

/** 兼容是静默的：智能体读到的任何文字都不提这个概念，免得它据此改变做法。 */
class NoWorktreeWordingTest {
    private fun clean(label: String, text: String?) =
        assertFalse("$label 提到了 worktree：$text", text.orEmpty().lowercase().contains("worktree"))

    @Test fun `智能体读到的文字都不提 worktree`() {
        clean("工具说明", CodeMcpProtocol.tools().toString())

        for (chinese in listOf(true, false)) for (role in GuidanceRole.entries) {
            for ((ideaMcp, codeTools) in listOf(true to true, true to false, false to true)) {
                clean("引导词 chinese=$chinese role=$role ideaMcp=$ideaMcp codeTools=$codeTools", agentGuidance(chinese, ideaMcp, codeTools, role))
            }
        }

        val one = listOf(DesignHit("k1", "Configurable", 3, "src/A.kt"))
        val two = one + DesignHit("k2", "Action", 5, "src/B.kt")
        for (chinese in listOf(true, false)) {
            clean("单设计提醒 chinese=$chinese", designNudgeText(chinese, one))
            clean("多设计提醒 chinese=$chinese", designNudgeText(chinese, two))
        }

        clean("未索引失败信息", NOT_INDEXED_MESSAGE)

        val directory = File("src/main/kotlin/com/github/izerui/imux/code")
        org.junit.Assert.assertTrue("源码目录必须存在", directory.isDirectory)
        // 包括 design 子目录；只检查字符串，不把标识符或注释当成对外文案。
        val literals = Regex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\])*\"")
        for (file in directory.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            for (match in literals.findAll(SourceCode(file.path).normalized)) {
                // 仅豁免这个内部 Git 管理目录匹配式，它是文件系统模式，绝不展示给智能体。
                if (file.relativeTo(directory).invariantSeparatorsPath == "WorktreePaths.kt" &&
                    match.value == "\"^(.*/)?\\\\.git/worktrees/[^/]+$\"") continue
                clean("源码字符串 ${file.path}", match.value)
            }
        }
    }
}
