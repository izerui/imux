package com.github.izerui.imux.speech

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.peer.mcp.SpeechToolAction
import com.intellij.openapi.project.Project
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class SpeechSessionToolsTest {
    private val project = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Project::class.java)) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.get(0)
            "hashCode" -> 1
            "toString" -> "project"
            else -> null
        }
    } as Project
    private val self = SpeechTarget(project, "tab-1", AgentType.CLAUDE)
    private val other = SpeechTarget(project, "tab-2", AgentType.CODEX)

    private class FakeControl(
        var target: SpeechTarget? = null,
        override var featureEnabled: Boolean = true,
        var held: Boolean = false,
    ) : SpeechControl {
        override val snapshot get() = SpeechSnapshot(target, speaking = target != null && !held, error = null, heldForUser = held)

        override fun isTarget(target: SpeechTarget) = this.target == target

        override fun enable(target: SpeechTarget): Boolean {
            if (!featureEnabled) return false
            this.target = target
            return true
        }

        override fun disable(): Boolean = (target != null).also { target = null }
    }

    private fun tools(
        control: FakeControl,
        target: SpeechTarget? = self,
    ) = SpeechSessionTools({ target }, control)

    @Test
    fun `开、关都只作用于调用方自己这个会话`() {
        val control = FakeControl()
        val tools = tools(control)
        assertEquals("enabled", tools.run(SpeechToolAction.ENABLE).value["outcome"].asString)
        assertEquals(self, control.target)
        assertEquals("already_enabled", tools.run(SpeechToolAction.ENABLE).value["outcome"].asString)
        assertEquals("disabled", tools.run(SpeechToolAction.DISABLE).value["outcome"].asString)
        assertEquals(null, control.target)
        assertEquals("already_disabled", tools.run(SpeechToolAction.DISABLE).value["outcome"].asString)
    }

    @Test
    fun `别的会话开着时，开启会转过来；关闭不动别的会话`() {
        val control = FakeControl(target = other)
        val tools = tools(control)
        assertEquals("already_disabled", tools.run(SpeechToolAction.DISABLE).value["outcome"].asString)
        assertEquals("关闭只关自己，不关别的会话", other, control.target)
        val status = tools.run(SpeechToolAction.STATUS).value
        assertFalse(status["enabled"].asBoolean)
        assertTrue(status["reading_other_session"].asBoolean)
        assertEquals("switched_from_other_session", tools.run(SpeechToolAction.ENABLE).value["outcome"].asString)
        assertEquals(self, control.target)
    }

    @Test
    fun `总开关关着时开启失败，会话关了一律报告session_closed`() {
        val disabled = tools(FakeControl(featureEnabled = false)).run(SpeechToolAction.ENABLE)
        assertTrue(disabled.failed)
        assertEquals("feature_disabled", disabled.value["reason"].asString)
        for (action in SpeechToolAction.entries) {
            val closed = tools(FakeControl(), target = null).run(action)
            assertTrue(closed.failed)
            assertEquals("$action", "session_closed", closed.value["reason"].asString)
        }
    }

    @Test
    fun `状态如实报告是否开着、是否正在念`() {
        val status = tools(FakeControl(target = self)).run(SpeechToolAction.STATUS).value
        assertTrue(status["enabled"].asBoolean)
        assertTrue(status["speaking"].asBoolean)
        assertTrue(status["feature_enabled"].asBoolean)
        assertFalse(status["reading_other_session"].asBoolean)
        assertFalse(status["stopped_for_user"].asBoolean)
    }

    @Test
    fun `用户说了停止口令时状态报告已为用户停下`() {
        val status = tools(FakeControl(target = self, held = true)).run(SpeechToolAction.STATUS).value
        assertTrue(status["enabled"].asBoolean)
        assertFalse(status["speaking"].asBoolean)
        assertTrue(status["stopped_for_user"].asBoolean)
    }
}
