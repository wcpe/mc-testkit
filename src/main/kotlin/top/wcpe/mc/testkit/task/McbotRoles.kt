package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import top.wcpe.mc.testkit.bot.BotConnectionDefaults
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotClient
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotConnectException
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotSession
import top.wcpe.mc.testkit.dsl.BarrierSpec
import top.wcpe.mc.testkit.dsl.McbotSpec
import java.io.Serializable
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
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

    private fun remaining(limit: Long = budget): Long {
        val left = minOf(budget, limit) - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        if (left <= 0) throw TimeoutException("mcbot 场景 $scenario 执行超时")
        return left
    }

    fun run(roles: List<NativeRole>) {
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
                        if (!outcome.isDone) execute(role)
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
                if (failure is InterruptedException) Thread.currentThread().interrupt()
            }
        }
    }

    private fun execute(role: NativeRole) {
        val spec = role.spec
        val actions = spec.actions
        val steps = McbotSteps(client, scenario, actions, barriers, commandToken) {
            if (outcome.isDone) throw CancellationException("mcbot 场景已停止")
            remaining()
        }
        val session = spawn(role, steps.needsMessages, requiredMcbotActions(actions))
        // 断线也可能发生在本地屏障内，此时没有在途 IPC 请求可唤醒。回调在读线程中仅交付错误。
        session.ended.whenComplete { _, cause ->
            if (!session.disconnecting) {
                outcome.completeExceptionally(GradleException("mcbot 场景 $scenario 角色 ${role.id} 意外断开", cause))
            }
        }
        barriers.bind(role.id, session.generation)
        steps.execute(session, info)
        spec.disconnectAfterMs?.let { delay ->
            check(delay < remaining()) { "mcbot 离场等待超过剩余时间" }
            if (delay > 0) Thread.sleep(delay)
            session.close()
        }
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
