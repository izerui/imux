package com.github.izerui.imux.lsp

import com.github.izerui.imux.launch.freehandPiLensServer
import com.github.izerui.imux.launch.freehandPiLensServerScript
import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/** freehand 的代码智能：imux 在 `~/.imux/mcp/pi-lens` 单独装一份，装好了启动时带上；体检页给安装命令或语言状态。 */
class FreehandLspProbeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val binaries = mapOf(NPM_BIN to "/usr/bin/npm", NODE_BIN to "/usr/bin/node")

    private fun install() = Files.createDirectories(freehandPiLensServerScript(tmp.root.toPath()).parent).let {
        Files.writeString(freehandPiLensServerScript(tmp.root.toPath()), "// server")
    }

    @Test
    fun `没装时给一条装到 imux 自己目录的命令`() {
        val report = freehandReport(binaries, cliInstalled = true, userHome = tmp.root.toPath()) { true }
        assertEquals(AgentType.FREEHAND, report.agentType)
        val command = report.groupRemedy!!.commands.single()
        assertTrue(command, command.startsWith("npm --prefix '${tmp.root.toPath().resolve(".imux/mcp/pi-lens")}' i pi-lens typebox @earendil-works/pi-tui"))
    }

    @Test
    fun `装好且起得来时显示各语言状态`() {
        install()
        var asked: List<String>? = null
        val report = freehandReport(binaries, cliInstalled = true, userHome = tmp.root.toPath()) { asked = it; true }
        assertNull(report.groupRemedy)
        assertTrue(report.findings.isNotEmpty())
        assertEquals("装了能撤：删掉 imux 装的那份", listOf("rm -rf '${tmp.root.toPath().resolve(".imux/mcp/pi-lens")}'"), report.removal?.commands)
        assertEquals(listOf("/usr/bin/node", freehandPiLensServerScript(tmp.root.toPath()).toString()), asked)
    }

    @Test
    fun `装了却起不来时仍给安装命令`() {
        install()
        val broken = freehandReport(binaries, cliInstalled = true, userHome = tmp.root.toPath()) { false }
        assertTrue(broken.groupRemedy != null)
        assertNull("没就绪时不给移除，先给安装", broken.removal)
    }

    @Test
    fun `npm 确认不在时先提示装 npm`() {
        val report = freehandReport(mapOf(NPM_BIN to null, NODE_BIN to "/usr/bin/node"), cliInstalled = true, userHome = tmp.root.toPath()) { true }
        assertEquals("npm", report.groupRemedy!!.blockingTool)
    }

    @Test
    fun `没装 freehand 时这一组只说未安装`() {
        val report = freehandReport(binaries, cliInstalled = false, userHome = tmp.root.toPath()) { true }
        assertTrue(!report.installed && report.findings.isEmpty())
    }

    @Test
    fun `装好了启动时带上常驻的 pi-lens，没装不带`() {
        assertNull(freehandPiLensServer(tmp.root.toPath()))
        install()
        val (name, spec) = freehandPiLensServer(tmp.root.toPath())!!
        assertEquals("pi-lens", name)
        assertEquals("node", spec.get("command").asString)
        assertTrue(spec.get("persistent").asBoolean)
    }
}
