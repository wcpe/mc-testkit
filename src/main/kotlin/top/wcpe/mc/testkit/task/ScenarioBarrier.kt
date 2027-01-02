package top.wcpe.mc.testkit.task

import top.wcpe.mc.testkit.dsl.BarrierSpec
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 轮次由各角色的声明顺序决定，连接代次只能在成功重连时显式更新，不能由迟到的事件推断。 */
internal class ScenarioBarrier(
    private val name: String,
    participants: Set<String>,
    private val defaultTimeoutMs: Long,
) {
    private val expected = participants.toSet()
    private val generations = mutableMapOf<String, Long>()
    private val arrived = mutableSetOf<String>()

    @Volatile
    private var round = 1L
    private var gate = CompletableFuture<Unit>()
    private var failure: Throwable? = null

    fun completed(requiredRound: Long) = round > requiredRound

    /** 在首次出生后绑定。代次只在同一角色内有意义。 */
    @Synchronized
    fun bind(id: String, generation: Long) {
        require(id in expected && generation > 0 && generations.putIfAbsent(id, generation) == null) {
            "屏障 $name 的角色或连接代次无效"
        }
    }

    @Synchronized
    fun rebind(id: String, previous: Long, next: Long) {
        require(generations[id] == previous && next > previous && id !in arrived) { "屏障不允许切换该代次" }
        generations[id] = next
    }

    /** 重复到达共用同一轮信号，只有首次到达才增加计数。 */
    @Synchronized
    fun arrive(id: String, generation: Long, arrivalRound: Long): CompletableFuture<Unit> {
        failure?.let { throw it }
        require(generations[id] == generation && arrivalRound == round) {
            "屏障 $name 的参与者 $id 连接代次或轮次无效"
        }
        val current = gate
        arrived.add(id)
        if (arrived == expected) {
            arrived.clear()
            round++
            gate = CompletableFuture()
            current.complete(Unit)
        }
        return current
    }

    fun await(id: String, generation: Long, arrivalRound: Long, timeoutMs: Long) {
        val limit = minOf(defaultTimeoutMs, timeoutMs)
        require(limit > 0) { "屏障等待时限必须为正数" }
        val current = arrive(id, generation, arrivalRound)
        try {
            current.get(limit, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (_: TimeoutException) {
            synchronized(this) {
                // 超时与最后一个到达者竞争，不能误伤已经开始的下一轮。
                if (gate !== current) return
                failure?.let { throw it }
                val cause = TimeoutException("屏障 $name 第 $arrivalRound 轮等待超时，缺少 ${expected - arrived}")
                fail(cause)
                throw cause
            }
        } catch (e: InterruptedException) {
            fail(CancellationException("屏障 $name 等待被中断"))
            Thread.currentThread().interrupt()
            throw e
        }
    }

    @Synchronized
    fun fail(cause: Throwable) {
        if (failure == null) {
            failure = cause
            gate.completeExceptionally(cause)
        }
    }
}

/** 配置缓存仅保存规范，每次执行单独创建同步状态。 */
internal class ScenarioBarrierRegistry(specs: List<BarrierSpec>) {
    private val barriers = specs.associate { spec ->
        spec.name to ScenarioBarrier(spec.name, spec.participantNames, spec.timeoutMs)
    }
    private val memberships = specs.associate { it.name to it.participantNames }

    fun bind(id: String, generation: Long) {
        memberships.forEach { (name, ids) -> if (id in ids) barriers.getValue(name).bind(id, generation) }
    }

    fun rebind(id: String, previous: Long, next: Long) {
        memberships.forEach { (name, ids) -> if (id in ids) barriers.getValue(name).rebind(id, previous, next) }
    }

    fun await(name: String, id: String, generation: Long, round: Long, timeoutMs: Long) {
        barriers.getValue(name).await(id, generation, round, timeoutMs)
    }

    // 连接回调在 IPC 锁内运行，只读已完成的轮次，不等待屏障，也不缩减参与者。
    fun completed(name: String, round: Long) = barriers.getValue(name).completed(round)

    fun cancelAll() {
        barriers.values.forEach { it.fail(CancellationException("场景已取消")) }
    }
}
