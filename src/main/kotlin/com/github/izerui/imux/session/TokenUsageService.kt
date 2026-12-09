package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import java.time.Instant
import java.time.ZoneId

/**
 * 三个 CLI 每天 token 用量的应用级缓存，给「新建会话」启动器用。
 *
 * 首次统计要读最近两周改过的会话文件（实测 Claude Code 约 4 秒），之后 [TokenUsageLedger] 只读追加的部分。
 * 启动器打开时先显示上次的结果（[cached]），同时在后台重新统计（[refresh]），算完再换上新数。
 */
@Service(Service.Level.APP)
internal class TokenUsageService {
    private val ledger = TokenUsageLedger({ tokenUsageRoots(AgentHomes.current(), it) }, TOKEN_USAGE_DAYS)

    @Volatile
    var cached: TokenUsageSnapshot? = null
        private set

    /**
     * 后台统计，完成后在 EDT 上把结果交给 [onResult]；[isAlive] 为假（弹窗已关）就不交。
     * 统计本身抛出意外异常时，所有智能体按失败交回，界面如实显示「读取失败」。
     */
    fun refresh(
        agents: List<AgentType>,
        isAlive: () -> Boolean,
        onResult: (TokenUsageSnapshot) -> Unit,
    ) {
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val snapshot =
                try {
                    ledger.scan(agents, Instant.now(), ZoneId.systemDefault()).also { cached = it }
                } catch (e: Exception) {
                    LOG.warn("统计 token 用量失败", e)
                    TokenUsageSnapshot(emptyList(), emptyMap(), agents.toSet())
                }
            app.invokeLater({ if (isAlive()) onResult(snapshot) }, ModalityState.any())
        }
    }

    companion object {
        private val LOG = logger<TokenUsageService>()

        fun getInstance(): TokenUsageService = ApplicationManager.getApplication().getService(TokenUsageService::class.java)
    }
}

/** 统计最近几天（含今天）。 */
internal const val TOKEN_USAGE_DAYS = 14
