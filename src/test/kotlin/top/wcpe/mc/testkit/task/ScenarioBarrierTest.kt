package top.wcpe.mc.testkit.task

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Timeout(15)
class ScenarioBarrierTest {
    @Test
    @DisplayName("同一连接多轮汇合时拒绝过期轮次和旧代次，不能用迟到事件填下一轮")
    fun rejectsStaleGenerationsAcrossRounds() {
        val barrier = ScenarioBarrier("ready", setOf("admin", "target"), 5000)
        barrier.bind("admin", 2)
        barrier.bind("target", 1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val first = pool.submit { barrier.await("admin", 2, 1, 5000) }
            barrier.await("target", 1, 1, 5000)
            first.get()
            assertFailsWith<IllegalArgumentException> { barrier.await("admin", 2, 1, 100) }
            assertFailsWith<IllegalArgumentException> { barrier.await("admin", 1, 2, 100) }
            val next = pool.submit { barrier.await("target", 1, 2, 5000) }
            barrier.await("admin", 2, 2, 5000)
            next.get()
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @DisplayName("三个副本中同一身份重复到达不能放行，第三个身份到达后释放全部等待者")
    fun duplicatesDoNotReplaceMissingWorkers() {
        val names = setOf("worker-1", "worker-2", "worker-3")
        val barrier = ScenarioBarrier("round", names, 5000)
        names.forEach { barrier.bind(it, 1) }
        val first = barrier.arrive("worker-1", 1, 1)
        assertSame(first, barrier.arrive("worker-1", 1, 1))
        val second = barrier.arrive("worker-2", 1, 1)
        assertFalse(first.isDone)
        assertFalse(second.isDone)
        barrier.await("worker-3", 1, 1, 5000)
        first.get(1, TimeUnit.SECONDS)
        second.get(1, TimeUnit.SECONDS)
    }

    @Test
    @DisplayName("屏障自身时限短于步骤时限时保留超时主因和缺席者信息")
    fun respectsBarrierTimeoutAndFirstFailure() {
        val gate = ScenarioBarrier("phase", setOf("a", "b"), 100)
        gate.bind("a", 1)
        gate.bind("b", 1)
        val first = assertFailsWith<TimeoutException> { gate.await("a", 1, 1, 60_000) }
        assertTrue("缺少 [b]" in first.message.orEmpty())
        gate.fail(CancellationException())
        assertSame(first, assertFailsWith<TimeoutException> { gate.await("b", 1, 1, 100) })
    }

    @Test
    @DisplayName("取消会唤醒已到达的角色并拒绝后续等待")
    fun cancellationWakesPendingParticipants() {
        val barrier = ScenarioBarrier("cancel", setOf("a", "b"), 5000)
        barrier.bind("a", 1)
        barrier.bind("b", 1)
        val waiting = barrier.arrive("a", 1, 1)
        barrier.fail(CancellationException())
        assertFailsWith<CancellationException> { waiting.get(1, TimeUnit.SECONDS) }
        assertFailsWith<CancellationException> { barrier.await("b", 1, 1, 5000) }
    }

    @Test
    @DisplayName("场景声明保存稳定的参与者集合并拒绝重复或单人屏障")
    fun validatesBarrierDeclaration() {
        val scenario = ScenarioSpec("team")
        scenario.barrier("ready") {
            participants("admin", "target")
            timeoutMs = 3_000
        }
        assertEquals(listOf("ready"), scenario.barriers.map { it.name })
        assertEquals(setOf("admin", "target"), scenario.barriers.single().participantNames)
        assertEquals(3_000L, scenario.barriers.single().timeoutMs)
        assertFailsWith<IllegalArgumentException> {
            scenario.barrier("ready") { participants("a", "b") }
        }
        assertFailsWith<IllegalArgumentException> {
            scenario.barrier("single") { participants("a") }
        }
    }
}
