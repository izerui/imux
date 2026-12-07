package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/**
 * 消息导航用的对话轮次：每行记录先按 CLI 格式解析成消息（[parseNavigatorTranscriptMessage]），
 * 再按「一条用户消息开一轮、其后第一条助手回复作为该轮回复」配对（[pairExchanges]）。
 * 增量读取、分支切换等由 `NavigationTranscriptIndexTest` 覆盖；这里只管单条记录的解析与配对规则。
 */
class NavigatorTranscriptParsingTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun exchangesOf(type: AgentType, file: Path): List<SessionExchange> =
        pairExchanges(Files.readAllLines(file).mapNotNull { parseNavigatorTranscriptMessage(it, type, 1_000) })

    @Test
    fun `用户消息与紧随其后的助手回复配成一轮`() {
        val file = temp.newFile("exchange-pair.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":"帮我看下这个 bug"}}
            {"type":"assistant","message":{"role":"assistant","content":"我先读一下 CodexLspProbe"}}
            """.trimIndent(),
        )

        val exchanges = exchangesOf(AgentType.CLAUDE, file)

        assertEquals(1, exchanges.size)
        assertEquals("帮我看下这个 bug", exchanges.single().userText)
        assertEquals("我先读一下 CodexLspProbe", exchanges.single().assistantReply)
    }

    @Test
    fun `一轮里的多条助手回复只取第一条`() {
        val file = temp.newFile("exchange-multi-reply.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":"支持多语言吧"}}
            {"type":"assistant","message":{"role":"assistant","content":"支持，我先补资源文件"}}
            {"type":"assistant","message":{"role":"assistant","content":"已经跑完测试了"}}
            """.trimIndent(),
        )

        val exchanges = exchangesOf(AgentType.CLAUDE, file)

        assertEquals("支持，我先补资源文件", exchanges.single().assistantReply)
    }

    @Test
    fun `末轮尚无助手回复时回复为空`() {
        val file = temp.newFile("exchange-pending.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":"先问的一轮"}}
            {"type":"assistant","message":{"role":"assistant","content":"这轮答完了"}}
            {"type":"user","message":{"role":"user","content":"正在生成的一轮"}}
            """.trimIndent(),
        )

        val exchanges = exchangesOf(AgentType.CLAUDE, file)

        assertEquals(listOf("这轮答完了", ""), exchanges.map(SessionExchange::assistantReply))
    }

    @Test
    fun `三种 CLI 的对话轮次都可用于会话内导航`() {
        val claudeFile = temp.newFile("navigator-claude.jsonl").toPath()
        Files.writeString(
            claudeFile,
            """
            {"type":"user","message":{"role":"user","content":"Claude 用户消息"}}
            {"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"Claude 助手回复"}]}}
            """.trimIndent(),
        )
        val codexFile = temp.newFile("navigator-codex.jsonl").toPath()
        Files.writeString(
            codexFile,
            """
            {"type":"response_item","payload":{"role":"user","content":[{"type":"input_text","text":"Codex 用户消息"}]}}
            {"type":"response_item","payload":{"role":"assistant","content":[{"type":"output_text","text":"Codex 助手回复"}]}}
            """.trimIndent(),
        )
        val piFile = temp.newFile("navigator-pi.jsonl").toPath()
        Files.writeString(
            piFile,
            """
            {"type":"message","message":{"role":"user","content":[{"type":"text","text":"Pi 用户消息"}]}}
            {"type":"message","message":{"role":"assistant","content":[{"type":"text","text":"Pi 助手回复"}]}}
            """.trimIndent(),
        )

        assertEquals(
            listOf(SessionExchange("Claude 用户消息", "Claude 助手回复")),
            exchangesOf(AgentType.CLAUDE, claudeFile),
        )
        assertEquals(
            listOf(SessionExchange("Codex 用户消息", "Codex 助手回复")),
            exchangesOf(AgentType.CODEX, codexFile),
        )
        assertEquals(
            listOf(SessionExchange("Pi 用户消息", "Pi 助手回复")),
            exchangesOf(AgentType.PI, piFile),
        )
    }

    @Test
    fun `Claude 大图片记录保留可见提示词`() {
        val file = temp.newFile("navigator-claude-image.jsonl").toPath()
        val image = "A".repeat(140_000)
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":[{"type":"text","text":"[Image #1] 帮我检查截图"},{"type":"image","source":{"type":"base64","data":"$image"}}]}}
            {"type":"assistant","message":{"role":"assistant","content":"我先检查截图中的报错"}}
            """.trimIndent(),
        )

        val exchanges = exchangesOf(AgentType.CLAUDE, file)

        assertEquals("[Image #1] 帮我检查截图", exchanges.single().userText)
        assertEquals("我先检查截图中的报错", exchanges.single().assistantReply)
    }

    @Test
    fun `Codex 大图片记录过滤包装文本并保留可见提示词`() {
        val file = temp.newFile("navigator-codex-image.jsonl").toPath()
        val image = "A".repeat(140_000)
        Files.writeString(
            file,
            """
            {"type":"response_item","payload":{"role":"user","content":[{"type":"input_text","text":"<image name=[Image #1] path=\"/tmp/screenshot.png\">"},{"type":"input_image","image_url":"data:image/png;base64,$image"},{"type":"input_text","text":"</image>"},{"type":"input_text","text":"[Image #1] 为什么会失败"}]}}
            {"type":"response_item","payload":{"role":"assistant","content":[{"type":"output_text","text":"我先检查失败原因"}]}}
            """.trimIndent(),
        )

        val exchanges = exchangesOf(AgentType.CODEX, file)

        assertEquals("[Image #1] 为什么会失败", exchanges.single().userText)
        assertEquals("我先检查失败原因", exchanges.single().assistantReply)
    }

    @Test
    fun `Claude 图片来源合成记录不新开轮次`() {
        val file = temp.newFile("navigator-claude-image-source.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","promptId":"prompt-1","message":{"role":"user","content":[{"type":"text","text":"[Image #2] 这个界面哪里有问题"}]}}
            {"type":"user","promptId":"prompt-1","isMeta":true,"message":{"role":"user","content":[{"type":"text","text":"[Image: source: /tmp/screenshot.png]"}]}}
            {"type":"assistant","message":{"role":"assistant","content":"按钮的对比度不足"}}
            """.trimIndent(),
        )

        val exchanges = exchangesOf(AgentType.CLAUDE, file)

        assertEquals(1, exchanges.size)
        assertEquals("[Image #2] 这个界面哪里有问题", exchanges.single().userText)
        assertEquals("按钮的对比度不足", exchanges.single().assistantReply)
    }

    @Test
    fun `Claude 隐藏 Meta 用户记录不新开轮次`() {
        val file = temp.newFile("navigator-claude-meta.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":"继续修复导航器"}}
            {"type":"user","isMeta":true,"message":{"role":"user","content":"Skill contents: internal instructions"}}
            {"type":"assistant","message":{"role":"assistant","content":"我会继续处理导航器"}}
            """.trimIndent(),
        )

        val exchanges = exchangesOf(AgentType.CLAUDE, file)

        assertEquals(1, exchanges.size)
        assertEquals("继续修复导航器", exchanges.single().userText)
        assertEquals("我会继续处理导航器", exchanges.single().assistantReply)
    }
}
