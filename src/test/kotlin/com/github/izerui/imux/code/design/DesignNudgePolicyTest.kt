package com.github.izerui.imux.code.design

import org.junit.Assert.assertEquals
import org.junit.Test

class DesignNudgePolicyTest {
    private val policy = DesignNudgePolicy()
    private val a = DesignHit("contract:A", "A", 3, "src/Example.kt")
    private val b = DesignHit("suffix:B", "*B", 4, a.file)
    private val none = emptyList<DesignHit>()

    @Test fun `识别出未领过的设计时挂起并在下次工具完成时送出`() {
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
        policy.designsResolved(MAIN_AGENT, listOf(a))
        assertEquals(listOf(a), policy.takePending(MAIN_AGENT, false))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
    }

    @Test fun `每个代理每套设计只提醒一次`() {
        for (agent in listOf(MAIN_AGENT, "child")) {
            for (hit in listOf(a, b)) {
                policy.designsResolved(agent, listOf(hit))
                assertEquals(listOf(hit), policy.takePending(agent, false))
                policy.designsResolved(agent, listOf(hit))
                assertEquals(none, policy.takePending(agent, false))
            }
        }
    }

    @Test fun `领过的设计不再提醒`() {
        policy.briefFetched(MAIN_AGENT, listOf(a.key))
        policy.designsResolved(MAIN_AGENT, listOf(a))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
    }

    @Test fun `领交底作废已挂起的同设计提醒`() {
        policy.designsResolved(MAIN_AGENT, listOf(a))
        policy.briefFetched(MAIN_AGENT, listOf(a.key))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
    }

    @Test fun `识别结果晚于领单到达时不再挂起`() {
        policy.briefFetched(MAIN_AGENT, listOf(a.key))
        policy.designsResolved(MAIN_AGENT, listOf(a))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
    }

    @Test fun `领过一套设计不压住同一文件所属的另一套`() {
        policy.designsResolved(MAIN_AGENT, listOf(a, b))
        policy.briefFetched(MAIN_AGENT, listOf(a.key))
        assertEquals(listOf(b), policy.takePending(MAIN_AGENT, false))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
    }

    @Test fun `工具出错那次不送出而留到下一次`() {
        policy.designsResolved(MAIN_AGENT, listOf(a))
        assertEquals(none, policy.takePending(MAIN_AGENT, true))
        assertEquals(listOf(a), policy.takePending(MAIN_AGENT, false))
    }

    @Test fun `一轮结束时挂起的提醒作废`() {
        policy.designsResolved(MAIN_AGENT, listOf(a))
        policy.designsResolved("child", listOf(b))
        policy.turnEnded()
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
        assertEquals(none, policy.takePending("child", false))
        policy.designsResolved(MAIN_AGENT, listOf(a))
        assertEquals(listOf(a), policy.takePending(MAIN_AGENT, false))
    }

    @Test fun `轮次结束保留已领和已提醒的记录`() {
        policy.briefFetched(MAIN_AGENT, listOf(a.key))
        policy.designsResolved(MAIN_AGENT, listOf(b))
        assertEquals(listOf(b), policy.takePending(MAIN_AGENT, false))
        policy.turnEnded()
        policy.designsResolved(MAIN_AGENT, listOf(a))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
        policy.designsResolved(MAIN_AGENT, listOf(b))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
    }

    @Test fun `主会话与子代理分开记账`() {
        policy.briefFetched(MAIN_AGENT, listOf(a.key))
        policy.designsResolved("child", listOf(a))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
        assertEquals(listOf(a), policy.takePending("child", false))
        policy.designsResolved(MAIN_AGENT, listOf(b))
        assertEquals(none, policy.takePending("child", false))
        assertEquals(listOf(b), policy.takePending(MAIN_AGENT, false))
    }

    @Test fun `子代理结束清掉它的状态`() {
        val c = a.copy(key = "contract:C", label = "C")
        policy.briefFetched("child", listOf(a.key))
        policy.designsResolved("child", listOf(b, c))
        assertEquals(listOf(b, c), policy.takePending("child", false))
        policy.designsResolved(MAIN_AGENT, listOf(a))
        policy.agentEnded("child")
        assertEquals(none, policy.takePending("child", false))
        assertEquals(listOf(a), policy.takePending(MAIN_AGENT, false))
        policy.designsResolved("child", listOf(a, b, c))
        assertEquals(listOf(a, b, c), policy.takePending("child", false))
    }

    @Test fun `挂起的多套设计按识别顺序一次交出并合并重复`() {
        policy.designsResolved(MAIN_AGENT, listOf(a, b, a))
        assertEquals(listOf(a, b), policy.takePending(MAIN_AGENT, false))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
        policy.designsResolved(MAIN_AGENT, listOf(a, b))
        assertEquals("一次交出的每套都记为已提醒", none, policy.takePending(MAIN_AGENT, false))
    }

    @Test fun `一次领取多套设计会作废对应提醒`() {
        policy.designsResolved(MAIN_AGENT, listOf(a, b))
        policy.briefFetched(MAIN_AGENT, listOf(a.key, b.key))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
        policy.designsResolved(MAIN_AGENT, listOf(a, b))
        assertEquals(none, policy.takePending(MAIN_AGENT, false))
    }
}
