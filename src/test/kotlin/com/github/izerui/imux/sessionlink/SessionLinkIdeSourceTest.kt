package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertTrue
import org.junit.Test

/** IDE 里往对方终端写字的那一步要连着 EDT 才能跑，规则在这里按源码钉住。 */
class SessionLinkIdeSourceTest {
    private val ide = SourceCode("src/main/kotlin/com/github/izerui/imux/sessionlink/SessionLinkIde.kt").normalized

    @Test
    fun `传话由目标终端暂存，实际送达后才更新身份`() {
        val submit = ide.substringAfter("submit = { target, text, assignment ->").substringBefore("saveText = {")
        assertTrue(submit.contains("file.enqueuePrompt(project, sender, text, senderTabId = tabId)"))
        assertTrue(submit.contains("if (outcome == PromptSubmission.SENT) { delivered = updateSession(project, file.tagKey, file"))
        assertTrue(submit.contains("null -> { ticket.onDeliveryFailure"))
        assertTrue(submit.contains("LinkSubmit.Queued(ticket.messageId)"))
        assertTrue(submit.contains("it.tabId == tabId && it.sessionId == senderId"))
        assertTrue(submit.contains("original.enqueuePrompt(project, \"imux\","))
        assertTrue(submit.contains("PromptSubmission.SENT -> LinkSubmit.Submitted(delivered ?: target.identity)"))
    }
}
