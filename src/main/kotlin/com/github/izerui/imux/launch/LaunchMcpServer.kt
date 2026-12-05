package com.github.izerui.imux.launch

/** 随 CLI 启动一起挂上的一个 MCP 服务：服务名、地址、令牌所在的环境变量、工具超时。 */
data class TerminalMcpServer(val name: String, val url: String, val tokenEnvironment: String, val timeoutSeconds: Int = 180)
