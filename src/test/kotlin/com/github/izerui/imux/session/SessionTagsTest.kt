package com.github.izerui.imux.session

import com.intellij.util.xmlb.XmlSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTagsTest {
    @Test fun `临时标签只在拿到会话编号后保存，重开仍可编辑和清空`() {
        val store = SessionMetadata()
        store.edit("pending-1", TagOperation.ADD, listOf("员工", "后端", "员工"))
        assertTrue(store.state.tags.isEmpty())
        store.bind("pending-1", "real")
        assertTrue(store["pending-1"].isEmpty())
        store.closed("real")
        val xml = XmlSerializer.serialize(store.state)
        val restored = SessionMetadata().apply { loadState(XmlSerializer.deserialize(xml, SessionMetadata.State::class.java)) }
        assertEquals(listOf("员工", "后端"), restored["real"])
        assertEquals(listOf("员工"), restored.edit("real", TagOperation.REMOVE, listOf("后端")))
        assertEquals(listOf("主管"), restored.edit("real", TagOperation.REPLACE, listOf("主管")))
        restored.bind("real", "new")
        assertTrue(restored["new"].isEmpty())
        assertEquals(listOf("主管"), restored["real"])
        restored.edit("real", TagOperation.CLEAR, emptyList())
        assertTrue(restored.state.tags.isEmpty())
    }

    @Test fun `临时会话关闭后不继承，追加超限保留原值`() {
        val store = SessionMetadata()
        store.edit("pending-1", TagOperation.ADD, listOf("员工"))
        store.closed("pending-1")
        assertTrue(store["pending-1"].isEmpty())
        val original = listOf("员工", "后端", "接口")
        assertEquals(original, store.edit("s", TagOperation.ADD, original + " 后端 "))
        assertNull(store.edit("s", TagOperation.ADD, listOf("前端")))
        assertNull(store.edit("s", TagOperation.REPLACE, original + "前端"))
        assertEquals(original, store["s"])
        assertEquals(listOf("前端"), store.edit("s", TagOperation.REPLACE, listOf("前端")))
    }

    @Test fun `旧会话取前三个标签，改角色后只保存新标签`() {
        val store = SessionMetadata()
        store.loadState(SessionMetadata.State(mapOf("s" to "员工,后端,接口,测试")))
        assertEquals(listOf("员工", "后端", "接口"), store["s"])
        assertEquals("员工,后端,接口,测试", store.state.tags["s"])
        store.edit("s", TagOperation.REPLACE, listOf("审查员"))
        assertEquals("审查员", store.state.tags["s"])
    }
}
