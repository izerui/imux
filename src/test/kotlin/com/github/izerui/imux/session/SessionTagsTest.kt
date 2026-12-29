package com.github.izerui.imux.session

import com.intellij.util.xmlb.XmlSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTagsTest {
    @Test fun `临时标签只在拿到会话编号后保存，重开仍可编辑和清空`() {
        val store = SessionMetadata()
        store.update("pending-1", SessionUpdate("支付接口", listOf("员工", "后端")))
        assertTrue(store.state.tags.isEmpty())
        store.bind("pending-1", "real")
        assertTrue(store["pending-1"].isEmpty())
        store.closed("real")
        val xml = XmlSerializer.serialize(store.state)
        val restored = SessionMetadata().apply { loadState(XmlSerializer.deserialize(xml, SessionMetadata.State::class.java)) }
        assertEquals(listOf("员工", "后端"), restored["real"])
        assertEquals("支付接口", restored.taskTitle("real"))
        restored.update("real", SessionUpdate(tags = listOf("主管")))
        assertEquals("支付接口", restored.taskTitle("real"))
        restored.bind("real", "new")
        assertTrue(restored["new"].isEmpty())
        assertEquals(listOf("主管"), restored["real"])
        restored.update("real", SessionUpdate(tags = emptyList()))
        assertTrue(restored.state.tags.isEmpty())
    }

    @Test fun `临时会话关闭后不继承，标签去重后最多三个`() {
        val store = SessionMetadata()
        store.update("pending-1", SessionUpdate("临时任务", listOf("员工")))
        store.closed("pending-1")
        assertTrue(store["pending-1"].isEmpty())
        assertNull(store.title("pending-1"))
        val original = listOf("员工", "后端", "接口")
        assertEquals(original, normalizeTags(original + " 后端 "))
        assertNull(normalizeTags(original + "前端"))
    }

    @Test fun `旧会话取前三个标签，改角色后只保存新标签`() {
        val store = SessionMetadata()
        store.loadState(SessionMetadata.State(mapOf("s" to "员工,后端,接口,测试")))
        assertEquals(listOf("员工", "后端", "接口"), store["s"])
        assertEquals("员工,后端,接口,测试", store.state.tags["s"])
        store.update("s", SessionUpdate(tags = listOf("审查员")))
        assertEquals("审查员", store.state.tags["s"])
    }
}
