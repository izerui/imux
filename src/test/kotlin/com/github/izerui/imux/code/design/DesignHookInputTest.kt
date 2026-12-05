package com.github.izerui.imux.code.design

import com.github.izerui.imux.code.CodeQuery
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DesignHookInputTest {
    private fun json(text: String): JsonObject = JsonParser.parseString(text).asJsonObject

    @Test fun `各编辑类工具都认出改动文件`() {
        assertEquals(DesignHookEvent.Edited("/p/A.kt"), designHookEvent("Edit", json("""{"file_path":"/p/A.kt"}""")))
        assertEquals(DesignHookEvent.Edited("/p/B.kt"), designHookEvent("Write", json("""{"file_path":"/p/B.kt"}""")))
        assertEquals(DesignHookEvent.Edited("/p/C.kt"), designHookEvent("MultiEdit", json("""{"file_path":"/p/C.kt"}""")))
        assertEquals(DesignHookEvent.Edited("/p/D.ipynb"), designHookEvent("NotebookEdit", json("""{"notebook_path":"/p/D.ipynb"}""")))
        assertEquals(DesignHookEvent.Edited("src/E.kt"), designHookEvent("edit", json("""{"path":"src/E.kt"}""")))
        assertEquals(DesignHookEvent.Edited("src/F.kt"), designHookEvent("write", json("""{"path":"src/F.kt"}""")))
    }

    @Test fun `领交底的调用认出定位参数`() {
        assertEquals(
            DesignHookEvent.BriefFetched(CodeQuery("a.kt", 3, null, "Foo")),
            designHookEvent("mcp__imux_code__design_brief", json("""{"file":"a.kt","line":3,"symbol":"Foo"}""")),
        )
        assertNull("缺行号不算", designHookEvent("mcp__imux_code__design_brief", json("""{"file":"a.kt"}""")))
    }

    @Test fun `其他工具不产生事件`() {
        assertNull(designHookEvent("Read", json("""{"file_path":"/p/A.kt"}""")))
        assertNull(designHookEvent("Bash", json("""{"command":"ls"}""")))
    }

    @Test fun `编辑工具缺路径或没有参数时不产生事件`() {
        assertNull(designHookEvent("Edit", json("""{"old_string":"a"}""")))
        assertNull(designHookEvent("Edit", null))
    }
}
