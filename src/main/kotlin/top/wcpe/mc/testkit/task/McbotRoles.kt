package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import top.wcpe.mc.testkit.bot.BotConnectionDefaults
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotClient
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotConnectException
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotRoleFailure
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotSession
import top.wcpe.mc.testkit.dsl.BarrierSpec
import top.wcpe.mc.testkit.dsl.McbotFailurePolicy
import top.wcpe.mc.testkit.dsl.McbotSpec
import top.wcpe.mc.testkit.dsl.McbotStep
import java.io.Serializable
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** 配置缓存只保留展开后的身份和声明，副本各自创建执行状态。 */
internal class NativeRole(val id: String, val username: String, val spec: McbotSpec) : Serializable

/** 一次直连场景共用一个 IPC 客户端和一份场景时间预算。 */
internal class McbotRoles(
    private val client: McbotClient,
    private val scenario: String,
    private val port: Int,
    private val protocol: Int,
    specs: List<BarrierSpec>,
    timeoutSeconds: Long,
    private val commandToken: String = "",
    private val info: (String) -> Unit,
) {
    private val barriers = ScenarioBarrierRegistry(specs)
    private val start = System.nanoTime()
    private val budget = TimeUnit.SECONDS.toMillis(timeoutSeconds)
    private val outcome = CompletableFuture<Unit>()
    private val isolated = ConcurrentHashMap<String, String>()

    private fun remaining(limit: Long = budget): Long {
        val left = minOf(budget, limit) - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        if (left <= 0) throw TimeoutException("mcbot 场景 $scenario 执行超时")
        return left
    }

    fun run(roles: List<NativeRole>, exit: ClusterExit? = null) {
        val pending = AtomicInteger(roles.size)
        // 角色可能同时阻塞在同一屏障上，线程数须容纳全部参与者，配置期按 IPC 上限约束。
        val pool = Executors.newFixedThreadPool(roles.size) { job ->
            Thread(job, "mc-testkit-mcbot-$scenario").apply { isDaemon = true }
        }
        var failure: Throwable? = null
        try {
            for (role in roles) {
                pool.execute {
                    try {
                        if (!outcome.isDone) runRole(role, exit)
                        if (pending.decrementAndGet() == 0) outcome.complete(Unit)
                    } catch (e: Throwable) {
                        outcome.completeExceptionally(GradleException("mcbot 场景 $scenario 角色 ${role.id} 执行失败", e))
                    }
                }
            }
            outcome.get(remaining(), TimeUnit.MILLISECONDS)
        } catch (e: Throwable) {
            failure = if (e is ExecutionException) e.cause ?: e else e
            outcome.cancel(false)
            barriers.cancelAll()
            throw failure
        } finally {
            pool.shutdownNow()
            try {
                if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                    throw TimeoutException("mcbot 场景 $scenario 的角色线程未按时退出")
                }
            } catch (cleanup: Exception) {
                if (cleanup is InterruptedException) Thread.currentThread().interrupt()
                if (failure == null) throw cleanup
                failure.addSuppressed(cleanup)
            } finally {
                // 不在 IPC 读线程中调用日志回调。每个展开身份至多保留一条脱敏原因。
                isolated.toSortedMap().forEach { (id, detail) ->
                    info("mcbot 场景 $scenario 角色 $id 已隔离 $detail")
                }
                if (failure is InterruptedException) Thread.currentThread().interrupt()
            }
        }
    }

    private fun runRole(role: NativeRole, exit: ClusterExit?) {
        val gates = role.spec.actions.filterIsInstance<McbotStep.Barrier>()
        fun canIsolate() = role.spec.failurePolicy == McbotFailurePolicy.ISOLATE &&
            gates.all { barriers.completed(it.name, it.round) }

        var current: McbotSession? = null
        try {
            execute(role, exit) { session ->
                current = session
                session.ended.whenComplete { _, cause ->
                    if (outcome.isDone) return@whenComplete
                    if (cause != null) {
                        outcome.completeExceptionally(GradleException("mcbot 场景 $scenario 进程连接终止", cause))
                    } else if (!session.disconnecting) {
                        if (canIsolate()) {
                            isolated.putIfAbsent(role.id, "generation=${session.generation} reason=DISCONNECTED")
                        } else {
                            outcome.completeExceptionally(GradleException("mcbot 场景 $scenario 角色 ${role.id} 意外断开"))
                        }
                    }
                }
            }
        } catch (failure: Exception) {
            val session = current ?: throw failure
            if (outcome.isDone || !canIsolate() || Thread.currentThread().isInterrupted) throw failure
            // 只按本次异常归因。退订时迟到的 disconnected 不能覆盖此前的超时或协议错误。
            val local = generateSequence<Throwable>(failure) { it.cause }.last() as? McbotRoleFailure ?: throw failure
            if (failure.suppressed.any { it !is McbotRoleFailure }) throw failure
            // 动作终态可能先于 disconnected 到达。显式收回该连接，收尾失败仍须中止整个场景。
            try {
                session.close()
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
                throw failure
            }
            isolated.putIfAbsent(role.id, "generation=${session.generation} reason=${local.code}")
        }
    }

    private fun execute(role: NativeRole, exit: ClusterExit?, watch: (McbotSession) -> CompletableFuture<Unit>) {
        val spec = role.spec
        val actions = spec.actions
        val required = requiredMcbotActions(actions)
        var session = spawn(role, actions.any { it is McbotStep.Wait }, required)
        var observedEnd = watch(session)
        barriers.bind(role.id, session.generation)
        // 世界切换只重建明确声明的频道，旧轮次队列由前一段收尾清空，不重放消息或命令。
        val channels = linkedMapOf<String, McbotStep.RegisterChannel>()
        var startIndex = 0
        for (index in 0..actions.size) {
            val boundary = actions.getOrNull(index)
            if (boundary != null && boundary !is McbotStep.Reconnect &&
                boundary !is McbotStep.Transfer && boundary !is McbotStep.Respawn
            ) {
                continue
            }
            if (index > startIndex) {
                val segment = actions.subList(startIndex, index)
                val steps = channels.values + segment
                McbotSteps(client, scenario, steps, barriers, commandToken) {
                    if (outcome.isDone) throw CancellationException("mcbot 场景已停止")
                    remaining()
                }.execute(session, info)
                for (step in segment) {
                    when (step) {
                        is McbotStep.RegisterChannel -> channels[step.channel] = step
                        is McbotStep.UnregisterChannel -> channels.remove(step.channel)
                        else -> Unit
                    }
                }
            }
            if (boundary is McbotStep.Respawn) {
                session = client.respawn(session, boundary.ready, minOf(remaining(), boundary.timeoutMs))
                observedEnd = watch(session)
                info("mcbot 角色 ${role.id} 已重生，代次 ${session.generation}，轮次 ${session.lifecycle.round}")
            }
            if (boundary is McbotStep.Transfer) {
                val before = session
                val started = System.nanoTime()
                val budgetMs = minOf(remaining(), boundary.timeoutMs)
                val recover: ((Long) -> McbotSession)? = if (exit == null) {
                    null
                } else {
                    { timeout -> recoverAfterExit(exit, role, required, timeout) }
                }
                session = client.switchServer(before, boundary.command, boundary.ready, budgetMs, recover)
                if (exit != null && before.generation == session.generation) {
                    // 代理可能保持上游连接，仍须核对故障退出后才能向目标服下发动作。
                    val left = budgetMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    if (left <= 0) throw TimeoutException("确认默认服退出超时")
                    exit.awaitExit(minOf(remaining(), left))
                }
                observedEnd = watch(session)
                if (before.generation != session.generation) {
                    barriers.rebind(role.id, before.generation, session.generation)
                    info("mcbot 角色 ${role.id} 经代理重连，代次 ${before.generation} → ${session.generation}")
                }
                info("mcbot 角色 ${role.id} 已确认后端 ${boundary.target} 就绪，代次 ${session.generation}，轮次 ${session.lifecycle.round}")
            }
            if (boundary is McbotStep.Reconnect) {
                channels.clear()
                val previous = session.generation
                session = client.reconnect(session, boundary.delayMs, boundary.attempts, minOf(remaining(), boundary.timeoutMs))
                observedEnd = watch(session)
                barriers.rebind(role.id, previous, session.generation)
                info("mcbot 角色 ${role.id} 已重连，连接代次 $previous → ${session.generation}")
            }
            if (boundary != null) {
                val counts = client.resourceCounts(session.id)
                info(
                    "mcbot 角色 ${session.id} 恢复完成 generation=${session.generation} round=${session.lifecycle.round} " +
                        "requests=${counts.requests} subscriptions=${counts.subscriptions}",
                )
            }
            startIndex = index + 1
        }
        spec.disconnectAfterMs?.let { delay ->
            check(delay < remaining()) { "mcbot 离场等待超过剩余时间" }
            if (delay > 0) {
                try {
                    // 先让断线回调确定场景结论，避免最后一个角色抢先报告正常结束。
                    observedEnd.get(delay, TimeUnit.MILLISECONDS)
                    return
                } catch (_: TimeoutException) {
                    // 离场等待到期后才主动断开，提前掉线已由连接回调处理。
                }
            }
            session.close()
        }
    }

    private fun recoverAfterExit(exit: ClusterExit, role: NativeRole, required: Set<String>, timeoutMs: Long): McbotSession {
        val started = System.nanoTime()
        exit.awaitExit(minOf(timeoutMs, remaining()))
        val budgetMs = minOf(remaining(), timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        if (budgetMs <= 0) throw TimeoutException("接管重连超时")
        return client.spawn(
            role.id,
            role.username,
            "${BotConnectionDefaults.HOST}:$port",
            protocol,
            budgetMs,
            required = required,
        )
    }

    private fun spawn(role: NativeRole, messages: Boolean, required: Set<String>): McbotSession {
        val limit = role.spec.spawnTimeoutMs ?: 60_000L
        val delayMs = BotConnectionDefaults.RETRY_DELAY_MS.toLong()
        var retries = 0
        while (true) {
            try {
                return client.spawn(
                    role.id,
                    role.username,
                    "${BotConnectionDefaults.HOST}:$port",
                    protocol,
                    remaining(limit),
                    messages = messages,
                    required = required,
                )
            } catch (e: McbotConnectException) {
                // 只重试交付前的可重试连接失败，绝不重放已发出的动作。
                if (!e.retryable || retries >= 3 || remaining(limit) <= delayMs) throw e
                retries++
                Thread.sleep(delayMs)
            }
        }
    }
}

private const val ROLE_REPORT_GRACE_MS = 2_000L

/**
 * 共享进程退场后，后端可能尚未处理完离场事件。只给桩短暂的写入窗口，
 * 不重新启动场景时限，也不让迟到的结果或清理异常覆盖原始故障。
 */
internal fun withRoleFailureGrace(
    finished: () -> Boolean,
    run: () -> Unit,
    graceMs: Long = ROLE_REPORT_GRACE_MS,
) {
    try {
        run()
    } catch (failure: Exception) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs)
        try {
            while (!finished()) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) break
                TimeUnit.NANOSECONDS.sleep(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(50)))
            }
        } catch (cleanup: Exception) {
            if (cleanup !== failure) failure.addSuppressed(cleanup)
        }
        throw failure
    }
}
