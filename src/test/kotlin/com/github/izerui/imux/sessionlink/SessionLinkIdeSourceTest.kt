package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertTrue
import org.junit.Test

/** IDE 里往对方终端写字的那一步要连着 EDT 才能跑，规则在这里按源码钉住。 */
class SessionLinkIdeSourceTest {
    private val ide = SourceCode("src/main/kotlin/com/github/izerui/imux/sessionlink/SessionLinkIde.kt").normalized

    @Test
    fun `每次写入对方终端之前当场核对：对方在等确认、开着菜单都不写`() {
        val submit = ide.substringAfter("submit = { target, text, assignment ->").substringBefore("saveText = {")
        val write = submit.indexOf("submitSessionMessage(file, text)")
        assertTrue("写入就在这一段里", write > 0)
        val waiting = submit.indexOf(".snapshot(file.sessionKey).waiting) return@withContext LinkSubmit.WAITING")
        assertTrue("等确认在写入之前当场看", waiting in 0 until write)
        val menu = submit.indexOf("reviewMenuOpen(screenTail(view))) return@withContext LinkSubmit.MENU_OPEN")
        assertTrue("菜单在写入之前当场看", menu in 0 until write)
        val accepted = submit.indexOf("return@withContext LinkSubmit.NOT_READY")
        assertTrue("提交失败直接返回，只有成功后才按收件编号改角色和标题", accepted > write && submit.indexOf("updateSession(project, key, file") > accepted)
    }
}
