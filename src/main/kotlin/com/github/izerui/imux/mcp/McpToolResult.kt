package com.github.izerui.imux.mcp

import com.google.gson.JsonObject

/** 一次工具调用的结果；[failed] 对应 MCP 的 isError。 */
data class McpToolResult(val value: JsonObject, val failed: Boolean = false)
