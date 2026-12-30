package com.github.izerui.imux.clarification

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClarificationServiceSourceTest {
    private val source = SourceCode("src/main/kotlin/com/github/izerui/imux/clarification/ClarificationService.kt")

    @Test
    fun `对话进度接到独立文案而非时间线进度`() {
        val open = source.bodyAfter("private fun openConversation(", '{')
        assertTrue(open.contains("conversation.send(message) { event -> clarificationProgressText(event)?.let(onProgress) }"))
        assertFalse(source.normalized.contains("overviewProgressText"))
    }

    @Test
    fun `澄清用一段持续对话，按只查不改的配置挂 IDE 工具，对话关闭或没建起来时收回凭证，每轮超时 600 秒`() {
        val open = source.bodyAfter("private fun openConversation(", '{')
        assertTrue("持续对话的命令", open.contains("conversationInvocation(shell, agentType, projectPath, mcp, resumeId)"))
        assertTrue("按智能体选对话方式", open.contains("agentConversation("))
        assertTrue("按只查不改的配置挂工具", open.contains("AgentMcpConfig.investigator(project, projectPath, agentType)"))
        assertTrue("对话关闭时先停进程再收回凭证", open.contains("try { unexited.addAll(conversation.close()) } finally { mcp.release() }"))
        assertTrue("对话没建起来时收回凭证", open.contains("catch (e: Throwable) { mcp.release() throw e }"))
        assertTrue(source.normalized.contains("AGENT_TIMEOUT_SECONDS = 600L"))
        assertFalse("不再每轮新起单次调用", source.normalized.contains("runOneShotAgent("))
        assertFalse("不再每轮新起单次调用", source.normalized.contains("oneShotAgentInvocation("))
    }

    @Test
    fun `结束对话交给后台线程，关窗与取消不在 EDT 上等进程退出`() {
        val flow = source.bodyAfter("private fun newFlow(", '{')
        assertTrue(flow.contains("closeConversation = { conversation -> ApplicationManager.getApplication().executeOnPooledThread { conversation.close() } }"))
    }

    @Test
    fun `关窗即结束澄清`() {
        val closed = source.bodyAfter("internal fun dialogClosed(", '{')
        val remove = closed.indexOf("dialogs.remove(sessionKey)")
        assertTrue("先摘掉正在关闭的窗口，免得再关它一次", remove >= 0)
        assertTrue("再结束澄清", closed.indexOf("discard(sessionKey)") > remove)
    }

    @Test
    fun `项目关闭时结束全部对话再取消任务`() {
        val dispose = source.bodyAfter("override fun dispose()", '{')
        val end = dispose.indexOf("flows.values.forEach { it.end() }")
        assertTrue("结束全部对话", end >= 0)
        assertTrue("先结束对话再取消任务", end < dispose.indexOf("jobs.values.forEach { it.cancel() }"))
    }

    @Test
    fun `重试时重新检查输入框，仅在送达后丢弃方案`() {
        val send = source.bodyAfter("internal fun send(", '{')
        assertTrue(send.contains("valid = { isActive && currentKeyOf(flow) != null }"))
        assertTrue(send.contains("if (outcome == PromptSubmission.SENT) { discard(current) } else { flow.sendCancelled()"))
        assertTrue(send.contains("if (outcome != PromptSubmission.CANCELLED) notifyUndelivered(text, outcome)"))
        val notify = source.bodyAfter("private fun notifyUndelivered(", '{')
        assertTrue(notify.contains("if (outcome == PromptSubmission.UNKNOWN) ImuxBundle.message(\"delivery.check\")"))
    }

    @Test
    fun `发送在启动后台投递前核对文本并经过流程的可发送判定`() {
        val send = source.bodyAfter("internal fun send(", '{')
        val guard = send.indexOf("if (text != result.requirement || !flow.sending(")
        assertTrue("调用方绕过界面也不能发送原始材料", guard >= 0)
        assertTrue("校验在登记投递任务之前", guard < send.indexOf("register("))
    }
    @Test
    fun `点击发送直接投递终端而不读取主会话运行状态`() {
        val send = source.bodyAfter("internal fun send(", '{')
        assertTrue(send.contains("file?.enqueuePrompt(project,"))
        assertFalse(source.normalized.contains("SessionMonitor"))
        assertFalse(send.contains("isMainSessionBusy"))
    }

    @Test
    fun `开始澄清直接使用输入需求而不读取主会话记录`() {
        val start = source.bodyAfter("internal fun start(", '{')
        assertTrue(start.contains("flow.begin(requirement, agentType)"))
        assertTrue(start.contains("launch(sessionKey, flow) { flow.run(runId) }"))
        assertFalse("不读取主会话对话", source.normalized.contains("latestConversationOf"))
        assertFalse("不再检查会话记录文件", source.normalized.contains("checkBackground"))
    }

    @Test
    fun `项目关闭时服务关闭打开的窗口`() {
        val dispose = source.bodyAfter("override fun dispose()", '{')
        assertTrue(dispose.contains(".close("))
    }

    @Test
    fun `会话 key 迁移时移动状态而不取消在途一轮`() {
        val migrate = source.normalized.substringAfter("private fun migrate(").substringBefore("override fun dispose")
        assertTrue(migrate.contains("flows.remove(from)"))
        assertFalse(migrate.contains(".cancel("))
    }

    @Test
    fun `取消与结束澄清都先作废本轮再取消任务`() {
        val cancel = source.bodyAfter("internal fun cancel(", '{')
        val cancelledIdx = cancel.indexOf(".cancelled()")
        val cancelJobIdx = cancel.indexOf("?.cancel()")
        assertTrue("cancel() 必须先调 cancelled()", cancelledIdx >= 0 && cancelledIdx < cancelJobIdx)

        val discard = source.bodyAfter("private fun discard(", '{')
        val endIdx = discard.indexOf("flows.remove(sessionKey)?.end()")
        assertTrue("discard() 必须先结束流程的对话再取消任务", endIdx >= 0 && endIdx < discard.indexOf("jobs.remove(sessionKey)?.cancel()"))
        assertTrue("标签页关闭经 discard 清理", source.bodyAfter("internal fun releaseOwner(", '{').contains("discard(key)"))
    }

    @Test
    fun `launch 助手在 IO 调度器上运行`() {
        val launchBody = source.bodyAfter("private fun launch(", '{')
        assertTrue(launchBody.contains("Dispatchers.IO"))
    }

    @Test
    fun `关闭标签页时结果页与发送中的需求先通知再丢弃`() {
        val release = source.bodyAfter("internal fun releaseOwner(", '{')
        val read = release.indexOf("flow?.undeliveredPlan()")
        val discard = release.indexOf("discard(")
        val notify = release.indexOf("notifyUndelivered")
        assertTrue("丢弃之前读出尚未送达的需求", read >= 0 && read < discard)
        assertTrue("丢弃后通知并提供复制", notify > discard)
    }

    @Test
    fun `任务登记在流程当前的 key 下且与迁移同锁`() {
        val register = source.bodyAfter("private fun register(", '{')
        assertTrue("取流程当前所在的 key", register.contains("currentKeyOf(flow) ?: sessionKey"))
        assertTrue("登记与迁移同锁", register.contains("synchronized(jobs)"))
        val migrate = source.bodyAfter("private fun migrate(", '{')
        assertTrue("迁移在同一把锁内移动任务", migrate.contains("synchronized(jobs) {") && migrate.substringAfter("synchronized(jobs) {").contains("jobs.remove(from)"))
        assertTrue("IO 任务经 register 登记", source.bodyAfter("private fun launch(", '{').contains("register(sessionKey, flow)"))
        assertTrue("发送任务经 register 登记", source.bodyAfter("internal fun send(", '{').contains("register(sessionKey, flow)"))
    }

    @Test
    fun `提交一批只发起一次调查`() {
        val submit = source.bodyAfter("internal fun submit(", '{')
        assertTrue(submit.contains("flow.submitBatch(answers)"))
        assertEquals("只登记一个调查任务", 1, Regex("launch\\(").findAll(submit).count())
        assertTrue(submit.contains("flow.run(runId)"))
    }

    @Test
    fun `删掉的方向操作、重新开始、够了与每轮单次调用不再出现`() {
        for (gone in listOf("fun answer(", "fun skip(", "fun pin(", "fun reopen(", "fun addDirection(", "fun restart(", "agentTypes", "runAgent(", "advance(", "generateResult(", "fun finish(", "beginResult(")) {
            assertFalse("不再有 $gone", source.normalized.contains(gone))
        }
    }

    @Test
    fun `通知里的复制使用 CopyPasteManager`() {
        val notify = source.bodyAfter("private fun notifyUndelivered(", '{')
        assertTrue(notify.contains("CopyPasteManager.getInstance().setContents("))
        assertFalse(source.normalized.contains("systemClipboard"))
    }

    @Test
    fun `结果页的需求尚未送达`() {
        assertEquals("REQ", undeliveredRequirement(ClarificationState.Result("REQ")))
    }

    @Test
    fun `发送中的需求尚未送达`() {
        assertEquals("REQ", undeliveredRequirement(ClarificationState.Sending("REQ")))
    }

    @Test
    fun `调查中与提问页没有待送达的需求`() {
        assertNull(undeliveredRequirement(ClarificationState.Investigating(null, 0)))
        assertNull(undeliveredRequirement(ClarificationState.Asking(listOf(Question("d1", "H", "Q", false, emptyList())))))
    }
}
