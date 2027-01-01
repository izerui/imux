package com.github.izerui.imux.bridge.control

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.bridge.core.Binding
import com.github.izerui.imux.bridge.core.BindingRegistry
import com.github.izerui.imux.bridge.core.InboundMessage
import com.github.izerui.imux.bridge.core.InputSource
import com.github.izerui.imux.bridge.core.RobotId
import com.github.izerui.imux.bridge.core.SessionTarget
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.PromptCacheEstimate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal class TestMobileOperations(private val target: SessionTarget) : MobileOperations {
    var live = true
    var context: MobileContext? = null
    var result = MobileOperations.Result.CONNECTED
    var onExecute: () -> Unit = {}
    var ready = CompletableDeferred<Unit>().apply { complete(Unit) }
    val commands = mutableListOf<MobileCommand>()
    override suspend fun online(binding: Binding) = live
    var turn: Long? = 17L
    override suspend fun activeTurn(binding: Binding) = turn
    override suspend fun snapshot(binding: Binding?, action: Choice): MobileContext {
        context?.let { return it }
        val tab = MobileTab(target, "First", "65%", live, 17)
        val project = MobileProject(target.projectPath, "Project", listOf(tab), emptyList(),
            listOf(AgentType.CLAUDE, AgentType.CODEX), CloseImpact(mapOf(target to 17L), setOfNotNull(binding), true))
        return MobileContext(listOf(project), emptyMap(), binding, "First")
    }
    override suspend fun execute(id: RobotId, expected: Binding?, command: MobileCommand, current: () -> Boolean): MobileOperations.Result {
        ready.await()
        if (current()) {
            commands += command
            onExecute()
        }
        return result
    }
}

class MobileControlTest {
    private val id = RobotId("r")
    private val target = SessionTarget("/project", "tab", AgentType.CLAUDE, "s")
    private val registry = BindingRegistry()
    private val ops = TestMobileOperations(target)
    private val output = mutableListOf<String>()
    private val ticks = Channel<Unit>(Channel.UNLIMITED)
    private var pending = false
    private var resumed = 0

    private fun CoroutineScope.controller() = MobileController(this, ops, registry::bindingOf, { it },
        { _, text, valid -> valid().also { if (it) output += text } }, { pending }, { resumed++ },
        { fail(it) }, { ticks.receive() })

    private suspend fun MobileController.input(text: String) = route(InboundMessage(id, text, "me", "chat", text), registry.bindingOf(id))

    @Test
    fun `手机会话信息从续缓存时刻倒计时，到期后提示可能失效`() {
        val start = Instant.parse("2026-12-01T12:00:00Z")
        val estimate = PromptCacheEstimate(start, PromptCacheEstimate.CLAUDE_DEFAULT)
        val warmed = start.plusSeconds(240)
        val expiry = warmed.plusSeconds(300)
        val clock = expiry.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
        assertEquals(ImuxBundle.message("cache.timer.tip", "3:45", clock, 5L),
            mobileCacheStatus(estimate, warmed, warmed.plusSeconds(75)))
        assertEquals(ImuxBundle.message("cache.timer.expired.tip", clock), mobileCacheStatus(estimate, warmed, expiry))
        assertNull(mobileCacheStatus(null, null, start))
    }

    @Test
    fun `首条数字只展示未绑定菜单，第二次选定已打开会话才连接`() = runBlocking {
        val controller = controller()
        controller.input("2")
        assertTrue(output.single().contains("【2】Claude"))
        assertTrue(ops.commands.isEmpty())
        controller.input("2")
        yield()
        assertEquals(listOf(MobileCommand.Connect(target, null)), ops.commands)
    }

    @Test
    fun `首页跳号和退出零保持原编号，按显示编号可进详情再退出`() = runBlocking {
        registry.bind(id, target)
        val controller = controller()
        try {
            controller.input("/imux")
            val rows = output.last().lines().filter { it.startsWith("【") }.map { it.trimEnd() }
            assertEquals(listOf("【1】action.new.session.text", "【3】session.info.title", "【4】bridge.action.disconnect",
                "【5】bridge.help.section.stop", "【6】bridge.control.projects", "【0】bridge.control.exit"), rows)
            controller.input("3")
            assertTrue(output.last().contains("【1】bridge.control.viewAgain"))
            val before = output.size
            repeat(2) { controller.input("1") }
            assertEquals(before + 2, output.size)
            assertTrue(output.last().contains("【1】bridge.control.viewAgain"))
            assertTrue(ops.commands.isEmpty())
            controller.input("0")
            assertTrue(output.last().contains("【6】bridge.control.projects"))
            controller.input("0")
            assertEquals(Routing.CHAT, controller.input("继续"))
        } finally {
            controller.forget(id)
        }
    }

    @Test
    fun `翻页后用显示编号选择第六个工程，返回键保留为零`() {
        val projects = (1..6).map {
            MobileProject("/$it", "P$it", emptyList(), emptyList(), emptyList(), CloseImpact(emptyMap(), emptySet(), true))
        }
        val context = MobileContext(projects, emptyMap(), null, "")
        val menus = MobileMenu { it }
        val first = menus.build(context, Choice.Page(Screen.PROJECTS))
        assertTrue(first.render("back").contains("【9】bridge.control.next"))
        val last = menus.build(context, first.options.getValue(9).choice as Choice.Page)
        val rendered = last.render("back")
        assertTrue(rendered.contains("【1】P6"))
        assertTrue(rendered.contains("【6】bridge.control.prev"))
        assertTrue(rendered.endsWith("【0】back"))
        assertEquals(Choice.Page(Screen.PROJECT, "/6"), last.options.getValue(1).choice)
    }

    @Test
    fun `已连接时选中智能体立即新建`() = runBlocking {
        registry.bind(id, target)
        val controller = controller()
        try {
            listOf("/imux", "1", "2").forEach { controller.input(it) }
            yield()
            assertEquals(listOf(MobileCommand.Launch(target.projectPath, AgentType.CODEX)), ops.commands)
        } finally {
            controller.forget(id)
        }
    }

    @Test
    fun `切换空闲会话和恢复历史选中即执行，接管其他机器人时可返回取消`() = runBlocking {
        registry.bind(id, target)
        val mine = registry.bindingOf(id)
        val second = target.copy(tabId = "second", sessionId = "s2")
        val third = target.copy(tabId = "third", sessionId = "s3")
        val occupant = Binding(RobotId("other"), third, 2)
        val project = MobileProject(target.projectPath, "A", listOf(
            MobileTab(target, "First", "idle", true),
            MobileTab(second, "Second", "idle", true),
            MobileTab(third, "Third", "idle", true, occupant = occupant),
        ), listOf(MobileHistory("saved", AgentType.PI, "Saved")), listOf(target.agentType),
            CloseImpact(emptyMap(), setOf(occupant), true))
        ops.context = MobileContext(listOf(project), emptyMap(), mine, "First")
        val controller = controller()
        try {
            listOf("/imux", "2", "3").forEach { controller.input(it) }
            assertTrue(output.last().contains("bridge.control.taken"))
            assertTrue(output.last().contains("【1】bridge.control.connect"))
            controller.input("0")
            yield()
            assertTrue(ops.commands.isEmpty())
            controller.input("2")
            yield()
            assertEquals(listOf(MobileCommand.Connect(second, null)), ops.commands)
            listOf("/imux", "2", "7", "1").forEach { controller.input(it) }
            yield()
            assertEquals(MobileCommand.Launch(target.projectPath, AgentType.PI, "saved"), ops.commands.last())
        } finally {
            controller.forget(id)
        }
    }

    @Test
    fun `切换只列有其他目标的工程，最后一个目标消失后不跳到新建`() {
        val mine = Binding(id, target, 1)
        val first = MobileProject(target.projectPath, "A", listOf(MobileTab(target, "First", "idle", true)),
            emptyList(), listOf(target.agentType), CloseImpact(emptyMap(), setOf(mine), true))
        val second = first.copy(path = "/B", label = "B", tabs = emptyList(),
            history = listOf(MobileHistory("saved", AgentType.PI, "Saved")))
        val third = first.copy(path = "/C", label = "C", tabs = listOf(
            MobileTab(target.copy(projectPath = "/C", tabId = "third"), "Third", "idle", true)))
        val context = MobileContext(listOf(first, second, third), emptyMap(), mine, "First")
        val menus = MobileMenu { it }
        val switch = menus.build(context, Choice.Page(Screen.HOME)).options.getValue(2).choice as Choice.Page
        val choices = menus.build(context, switch)
        assertEquals(listOf("B", "C"), choices.options.values.map { it.text })
        val onlyB = context.copy(projects = listOf(first, second))
        assertEquals(Choice.Page(Screen.SESSIONS, "/B"), menus.build(onlyB, Choice.Page(Screen.HOME)).options[2]?.choice)
        val empty = second.copy(history = emptyList())
        val noOther = context.copy(projects = listOf(first, empty))
        assertFalse(menus.build(noOther, Choice.Page(Screen.HOME)).options.containsKey(2))
        val stale = menus.build(noOther, choices.options.getValue(1).choice as Choice.Page)
        assertTrue(stale.options.values.none { it.choice is Choice.Run })
        assertFalse(stale.heading.contains("action.new.session.text"))
    }

    @Test
    fun `菜单打开后任务换轮拒绝停止并提示任务已变化`() = runBlocking {
        registry.bind(id, target)
        val controller = controller()
        controller.input("/imux")
        ops.turn = 18L
        assertEquals(Routing.HANDLED, controller.input("5"))
        assertTrue(output.last().endsWith("bridge.control.turnChanged"))
        assertTrue(ops.commands.isEmpty())
    }

    @Test
    fun `菜单打开后任务结束提示没有任务`() = runBlocking {
        registry.bind(id, target)
        val controller = controller()
        controller.input("/imux")
        ops.turn = null
        assertEquals(Routing.HANDLED, controller.input("5"))
        assertTrue(output.last().endsWith("bridge.reply.nothingToStop"))
    }

    @Test
    fun `首页停止立即交给终端，断开立即提交解绑`() = runBlocking {
        registry.bind(id, target)
        val controller = controller()
        try {
            controller.input("/imux")
            assertEquals(Routing.STOP, controller.input("5"))
            controller.input("/imux")
            controller.input("4")
            yield()
            assertEquals(listOf(MobileCommand.Disconnect), ops.commands)
        } finally {
            controller.forget(id)
        }
    }

    @Test
    fun `选择智能体前超时只退出菜单，下一句正常聊天`() = runBlocking {
        registry.bind(id, target)
        val controller = controller()
        controller.input("/imux")
        controller.input("1")
        assertTrue(output.last().contains("Codex"))
        controller.input("hello")
        assertTrue(output.last().contains("invalid"))
        ticks.send(Unit)
        yield()
        assertTrue(output.last().endsWith("bridge.control.expired"))
        assertEquals(Routing.CHAT, controller.input("hello"))
        assertTrue(ops.commands.isEmpty())
        assertEquals(target, registry.bindingOf(id)?.target)
    }

    @Test
    fun `异步启动时发话不提交，退出后迟到的结果不能抢绑`() = runBlocking {
        registry.bind(id, target)
        ops.ready = CompletableDeferred()
        val controller = controller()
        listOf("/imux", "1", "2").forEach { controller.input(it) }
        yield()
        assertEquals(Routing.HANDLED, controller.input("do it"))
        assertTrue(output.last().contains("busy"))
        controller.input("0")
        ops.ready.complete(Unit)
        yield()
        assertTrue(ops.commands.isEmpty())
        assertEquals(Routing.CHAT, controller.input("hello"))
    }

    @Test
    fun `待确认时超时拦住迟到数字，回零才重新展示问题`() = runBlocking {
        registry.bind(id, target)
        pending = true
        val controller = controller()
        controller.input("/imux")
        ticks.send(Unit)
        yield()
        assertEquals(Routing.HANDLED, controller.input("1"))
        assertTrue(output.last().endsWith("bridge.control.expiredPrompt"))
        assertEquals(0, resumed)
        assertEquals(Routing.HANDLED, controller.input("0"))
        assertEquals(1, resumed)
        assertEquals(Routing.CHAT, controller.input("1"))
    }

    @Test
    fun `电脑处理完超时问题后普通消息恢复聊天`() = runBlocking {
        registry.bind(id, target)
        pending = true
        val controller = controller()
        controller.input("/imux")
        ticks.send(Unit)
        yield()
        pending = false
        controller.promptEnded(registry.bindingOf(id)!!)
        assertEquals(Routing.CHAT, controller.input("hello"))
    }

    @Test
    fun `目标被接管时旧确认不能断开新占用者`() {
        val b = RobotId("b")
        val second = target.copy(tabId = "second")
        registry.bind(id, target)
        val expected = registry.bindingOf(id)
        registry.bind(b, second)
        val before = registry.snapshot()
        assertNull(registry.replace(id, second, expected, null))
        assertEquals(before, registry.snapshot())
        var changes = 0
        registry.onChanged = { changes++ }
        assertNotNull(registry.replace(id, second, expected, registry.bindingOf(b)))
        assertEquals(1, changes)
        assertNull(registry.bindingOf(b))
        assertEquals(second, registry.bindingOf(id)?.target)
    }

    @Test
    fun `同标签已换原生会话时拒绝旧的换绑和解绑确认`() {
        registry.bind(id, target)
        val old = registry.bindingOf(id)!!
        registry.migrateSession(target.tabId, "s2")
        assertNull(registry.replace(id, target.copy(tabId = "other"), old, null))
        assertFalse(registry.removeCurrent(old))
        assertEquals("s2", registry.bindingOf(id)?.target?.sessionId)
    }

    @Test
    fun `另一台手机有未保存绑定时仍能恢复自己的记录但不能关工程`() {
        val mine = Binding(id, target, 1)
        val other = Binding(RobotId("other"), target.copy(tabId = "other", sessionId = null), 2)
        val p = MobileProject(target.projectPath, "A", emptyList(), emptyList(), listOf(target.agentType),
            CloseImpact(emptyMap(), setOf(mine, other), false), canRestoreCurrent = true)
        val context = MobileContext(listOf(p, p.copy(path = "/B")), emptyMap(), mine, "A")
        val menu = MobileMenu { it }
        val home = menu.build(context, Choice.Page(Screen.HOME))
        assertEquals(Choice.Run(MobileCommand.Launch(p.path, target.agentType, target.sessionId)), home.options[1]?.choice)
        assertFalse(menu.build(context, Choice.Page(Screen.PROJECT, p.path)).options.containsKey(4))
    }

    @Test
    fun `语音和引用数字都不能确认关闭工程，单发数字才关闭选中的工程`() = runBlocking {
        val p = MobileProject(target.projectPath, "A", emptyList(), emptyList(), listOf(target.agentType),
            CloseImpact(emptyMap(), emptySet(), true))
        ops.context = MobileContext(listOf(p, p.copy(path = "/B", label = "B")), emptyMap(), null, "")
        val controller = controller()
        listOf("/imux", "7", "2", "4").forEach { controller.input(it) }
        assertTrue(output.last().contains("bridge.control.close · B"))
        assertTrue(output.last().contains("【1】bridge.control.close"))
        controller.route(InboundMessage(id, "voice", "me", "chat", "1", source = InputSource.OTHER), null)
        yield()
        assertTrue(ops.commands.isEmpty())
        controller.route(InboundMessage(id, "ref", "me", "chat", "1", source = InputSource.REPLY), null)
        yield()
        assertTrue(ops.commands.isEmpty())
        controller.input("1")
        yield()
        assertEquals(listOf(MobileCommand.Close("/B", p.impact)), ops.commands)
    }

    @Test
    fun `重连后旧编号不执行关闭工程`() = runBlocking {
        val p = MobileProject(target.projectPath, "A", emptyList(), emptyList(), listOf(target.agentType),
            CloseImpact(emptyMap(), emptySet(), true))
        ops.context = MobileContext(listOf(p, p.copy(path = "/B")), emptyMap(), null, "")
        val controller = controller()
        listOf("/imux", "7", "1", "4").forEach { controller.input(it) }
        assertTrue(output.last().contains("bridge.control.interrupt"))
        controller.connectionLost(id)
        controller.input("1")
        yield()
        assertTrue(ops.commands.isEmpty())
        assertTrue(output.last().contains("bridge.control.unbound"))
        controller.forget(id)
    }

    @Test
    fun `打开原工程时先恢复标签但尚未启动，手机收到离线恢复提示`() = runBlocking {
        registry.bind(id, target.copy(tabId = "restored:s"))
        val controller = controller()
        registry.onChanged = controller::bindingsChanged
        ops.live = false
        ops.context = MobileContext(emptyList(), mapOf(target.projectPath to "A"), registry.bindingOf(id), "A")
        ops.result = MobileOperations.Result.PROJECTS
        ops.onExecute = { registry.reattach(id, "restored-tab") }
        controller.input("/imux")
        controller.input("1")
        yield()
        assertEquals("restored-tab", registry.bindingOf(id)?.target?.tabId)
        assertTrue(output.last().endsWith("bridge.control.dormant"))
        ops.live = true
        assertEquals(Routing.CHAT, controller.input("继续"))
    }

    @Test
    fun `原工程打开成功后不再拦截恢复会话的任务`() = runBlocking {
        registry.bind(id, target)
        ops.live = false
        ops.context = MobileContext(emptyList(), mapOf(target.projectPath to "A"), registry.bindingOf(id), "A")
        ops.result = MobileOperations.Result.PROJECTS
        val controller = controller()
        controller.input("/imux")
        controller.input("1")
        yield()
        assertEquals(listOf(MobileCommand.Open(target.projectPath)), ops.commands)
        ops.live = true
        assertEquals(Routing.CHAT, controller.input("继续"))
    }

    @Test
    fun `新会话已经接管手机时旧弹窗不能再换绑`() {
        registry.bind(id, target)
        val before = registry.bindingOf(id)
        val newer = target.copy(tabId = "new")
        registry.bind(id, newer)
        assertNull(registry.replace(id, target.copy(tabId = "another"), before, null))
        assertEquals(newer, registry.bindingOf(id)?.target)
    }

    @Test
    fun `同名工程按目录区分`() {
        val labels = distinctProjectLabels(mapOf("/a/project" to "project", "/b/project" to "project"))
        assertTrue(labels.getValue("/a/project").contains("a/project"))
        assertTrue(labels.getValue("/b/project").contains("b/project"))
    }
}
