package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertTrue
import org.junit.Test

/** IDE 里往对方终端写字的那一步要连着 EDT 才能跑，规则在这里按源码钉住。 */
class SessionLinkIdeSourceTest {
    private val ide = SourceCode("src/main/kotlin/com/github/izerui/imux/sessionlink/SessionLinkIde.kt").normalized

    @Test
    fun `传话直接交给后台，实际接收后才更新身份`() {
        val submit = ide.substringAfter("submit = { target, text, assignment ->").substringBefore("saveText = {")
        assertTrue(submit.contains("when (host.sendBackground(file, text))"))
        assertTrue(submit.contains("BackgroundDelivery.UNKNOWN -> LinkSubmit.Failed"))
        assertTrue(submit.contains("BackgroundDelivery.UNAVAILABLE -> LinkSubmit.Unavailable"))
        assertTrue(submit.contains("BackgroundDelivery.ACCEPTED -> {"))
        assertTrue(submit.indexOf("updateSession(") > submit.indexOf("BackgroundDelivery.ACCEPTED"))
        assertTrue(!submit.contains("enqueuePrompt") && !submit.contains("awaitLinkSlot"))
    }
}
