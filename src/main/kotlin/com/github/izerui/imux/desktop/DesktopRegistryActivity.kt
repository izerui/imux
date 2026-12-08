package com.github.izerui.imux.desktop

import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationNamesInfo
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.jetbrains.ide.BuiltInServerManager
import kotlin.coroutines.cancellation.CancellationException

/**
 * 工程打开后把本 IDE 登记给桌面监视器。
 *
 * 挂在工程启动上而不是应用启动：内置服务器要等它起来才有端口，而 `ProjectActivity`
 * 本就在后台协程里跑，等端口不拖慢任何东西。每个工程都会调一次，发布本身是幂等的；
 * 这也顺带兜住了「内置服务器换了端口」的极少数情形。
 * 任何失败只记日志：桌面监视器是旁路功能，不能影响工程打开。
 */
internal class DesktopRegistryActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        try {
            val port = runInterruptible(Dispatchers.IO) { BuiltInServerManager.getInstance().waitForStart().port }
            if (port <= 0) return
            val ideName = "${ApplicationNamesInfo.getInstance().fullProductNameWithEdition} " +
                ApplicationInfo.getInstance().fullVersion
            runInterruptible(Dispatchers.IO) { service<DesktopRegistry>().publish(port, ideName) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            LOG.warn("登记桌面监视器失败", e)
        }
    }
}

private val LOG = logger<DesktopRegistryActivity>()
