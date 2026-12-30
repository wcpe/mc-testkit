package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import top.wcpe.mc.testkit.bot.BotConnectionDefaults
import top.wcpe.mc.testkit.bot.BotEvent
import top.wcpe.mc.testkit.bot.BotLauncher
import top.wcpe.mc.testkit.bot.BotProcessHandle
import top.wcpe.mc.testkit.bot.BotSession
import top.wcpe.mc.testkit.bot.botLogFile
import top.wcpe.mc.testkit.bot.mcbot.distribution.McbotBinaryResolver
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotClient
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotConnectException
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotSession
import top.wcpe.mc.testkit.bot.mcbot.ipc.WAIT_MESSAGE
import top.wcpe.mc.testkit.dsl.McbotSpec
import top.wcpe.mc.testkit.dsl.McbotStep
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import top.wcpe.mc.testkit.topology.ResolvedBackend
import java.io.Serializable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 只捕获声明。已启动进程和协议管道由本次构建的服务持有，不进入配置缓存。 */
internal sealed interface BotRuntime : Serializable {
    val requiresNpm: Boolean

    fun launch(ctx: TaskExecutionContext, scenario: ScenarioSpec, backend: ResolvedBackend)

    fun stop(ctx: TaskExecutionContext, scenario: ScenarioSpec)

    companion object {
        fun validateTopology(scenario: ScenarioSpec) {
            if (scenario.botSpecs.none { it.nativeBot != null }) return
            require(scenario.via == null && scenario.backendRefs.isEmpty() && scenario.stressSpec == null) {
                "场景 ${scenario.name} 的 mcbot 仅支持直连单后端，不支持代理、集群或压测"
            }
        }

        fun select(scenario: ScenarioSpec, version: String, offline: Boolean): BotRuntime {
            val bots = scenario.botSpecs
            require(bots.none { it.explicitlyMineflayer && it.nativeBot != null }) {
                "场景 \${scenario.name} 的 bot 不能同时选择 Mineflayer 和 mcbot"
            }
            val bot = bots.firstOrNull { it.nativeBot != null } ?: return MineflayerRuntime
            val native = requireNotNull(bot.nativeBot)
            validateTopology(scenario)
            require(bots.size == 1 && bot.count == 1) { "场景 ${scenario.name} 的 mcbot 仅支持单角色单 Bot" }
            require(bot.action == null && bot.env.isEmpty()) {
                "mcbot 不能执行旧脚本 action 或 bot 环境变量，请在 mcbot 块中声明动作"
            }
            require(native.disconnectAfterMs?.let { it in 0L..60_000L } != false) {
                "mcbot 主动离场等待须为 0 至 60000 毫秒"
            }
            val plan = BotProcessPlanner.expand(scenario.name, bots).single()
            require(plan.username.matches(Regex("[A-Za-z0-9_]{1,16}"))) { "请为 mcbot 指定有效的离线 username" }
            val protocol = when (version) {
                "1.20", "1.20.1" -> 763
                "1.21", "1.21.1" -> 767
                else -> throw GradleException("mcbot 首批直连支持 1.20.1 和 1.21.1，当前版本 $version 请使用 Mineflayer")
            }
            require(plan.key.toByteArray().size <= 128) { "场景 ${scenario.name} 的 mcbot 标识不能超过 128 个 UTF-8 字节" }
            return NativeRuntime(native, scenario.name, plan.key, plan.username, protocol, offline)
        }
    }
}

/** 旧模板自行探测端口，原有多角色、环境与 JS 脚本行为保持不变。 */
internal object MineflayerRuntime : BotRuntime {
    override val requiresNpm = true

    override fun launch(ctx: TaskExecutionContext, scenario: ScenarioSpec, backend: ResolvedBackend) {
        val handles = McTestkitTasks.launchScenarioBots(ctx, scenario, backend.version, backend.port, protocolVersion = null)
        if (handles.isEmpty()) return
        val service = ctx.outputService.get()
        val plans = BotProcessPlanner.expand(scenario.name, scenario.botSpecs)
        val attached = mutableListOf<MineflayerSession>()
        try {
            check(plans.size == handles.size) { "Mineflayer 启动结果与角色数不符" }
            for ((plan, handle) in plans.zip(handles)) {
                val role = MineflayerSession(plan.key, handle.process::isAlive) {
                    handle.pump.budget.supervisor.stop(handle.process)
                }
                service.registerScript(handle.logFile, role)
                attached += role
            }
        } catch (failure: Exception) {
            // 只退回本次注册的句柄，不能误停另一个同名场景。
            attached.forEach { service.detachScript(botLogFile(ctx.layout.resultsDir, it.id), it) }
            handles.forEach { handle -> runCatching { handle.stop() }.onFailure(failure::addSuppressed) }
            throw failure
        }
    }

    override fun stop(ctx: TaskExecutionContext, scenario: ScenarioSpec) {
        val service = ctx.outputService.get()
        for (plan in BotProcessPlanner.expand(scenario.name, scenario.botSpecs)) {
            service.stopScript(botLogFile(ctx.layout.resultsDir, plan.key))
        }
    }
}

/** 脚本仍独占进程，关闭只向原来的监管器交回这一角色。 */
internal class MineflayerSession(
    override val id: String,
    private val running: () -> Boolean,
    private val stop: () -> Unit,
) : BotSession {
    private val closed = AtomicBoolean()
    override val lifecycle: BotEvent.Script get() = BotEvent.Script(id, running())

    override fun close() {
        if (closed.compareAndSet(false, true)) stop()
    }
}

internal class NativeRuntime(
    private val spec: McbotSpec,
    private val scenarioName: String,
    private val key: String,
    private val username: String,
    private val protocol: Int,
    private val offline: Boolean,
) : BotRuntime {
    override val requiresNpm = false

    override fun launch(ctx: TaskExecutionContext, scenario: ScenarioSpec, backend: ResolvedBackend) {
        val program = McbotBinaryResolver.resolve(
            spec.version,
            spec.executable,
            ctx.layout.jarCacheRoot,
            offline,
        )
        val builder = ProcessBuilder(program.absolutePath, "-ipc").directory(ctx.projectDir)
        val handle = BotLauncher.launchManaged(
            builder,
            ctx.layout.resultsDir,
            key,
            ctx.outputBudget(),
            McTestkitTasks.scenarioProcessLifetimeMs(scenario),
            ctx::info,
        )
        try {
            val process = McbotProcess(handle, McbotClient(handle.process))
            try {
                process.negotiate(spec.version)
                ctx.outputService.get().registerProcess(botLogFile(ctx.layout.resultsDir, key), process)
            } catch (e: Exception) {
                process.close()
                throw e
            }
        } catch (e: Exception) {
            if (handle.process.isAlive) handle.stop()
            throw e
        }
    }

    fun connect(ctx: TaskExecutionContext, port: Int, timeoutSeconds: Long) {
        val process = ctx.outputService.get().botProcess(botLogFile(ctx.layout.resultsDir, key))
        try {
            process.execute(scenarioName, key, username, port, protocol, spec, timeoutSeconds, ctx::info)
        } catch (e: Exception) {
            // 后端仍在运行，先让玩家离场，给桩机会记录失败时的真实状态。
            process.close()
            if (e is InterruptedException) throw e
            throw GradleException("mcbot 场景 $scenarioName 角色 $key 执行失败", e)
        }
        ctx.info("mcbot 已完成直连动作，等待服务端结果")
    }

    override fun stop(ctx: TaskExecutionContext, scenario: ScenarioSpec) {
        ctx.outputService.get().releaseProcess(botLogFile(ctx.layout.resultsDir, key))
    }
}

/** 只请求当前计划用到的动作，保留首次出现的顺序以便按下标定位拒绝原因。 */
internal fun requiredMcbotActions(steps: List<McbotStep>): Set<String> = steps.mapTo(linkedSetOf()) {
    when (it) {
        is McbotStep.Wait -> WAIT_MESSAGE
        is McbotStep.SwitchItem -> "switch_item"
        is McbotStep.Command -> "command"
        is McbotStep.Chat -> "chat"
        is McbotStep.MoveTo -> "move_to"
        is McbotStep.Look -> "look"
    }
}

/** 场景退出、任务失败和构建服务关闭都可能发起收尾，只有首个调用者拥有退出权。 */
internal class McbotProcess(
    private val handle: BotProcessHandle,
    private val client: McbotClient,
) : AutoCloseable {
    private val closed = AtomicBoolean()

    fun negotiate(version: String) {
        client.negotiate(10_000L, version)
        client.ping(5000L)
    }

    fun execute(
        scenario: String,
        id: String,
        username: String,
        port: Int,
        protocol: Int,
        spec: McbotSpec,
        timeoutSeconds: Long,
        info: (String) -> Unit,
    ) {
        val start = System.nanoTime()
        val budgetMs = TimeUnit.SECONDS.toMillis(timeoutSeconds)
        fun remaining(): Long {
            val left = budgetMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            check(left > 0) { "mcbot 场景动作已超时" }
            return left
        }

        val actions = spec.actions
        val required = requiredMcbotActions(actions)
        val steps = McbotSteps(client, scenario, actions, ::remaining)
        val spawnBudget = minOf(spec.spawnTimeoutMs ?: 60_000L, budgetMs)
        fun spawnRemaining(): Long {
            val left = spawnBudget - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            check(left > 0L) { "mcbot 等待首次出生超时" }
            return left
        }
        // 端口开放时后端可能还在初始化。仅重试连接交付前由 mcbot 明确标记可重试的失败。
        val delayMs = BotConnectionDefaults.RETRY_DELAY_MS.toLong()
        var retries = 0
        var session: McbotSession
        while (true) {
            try {
                session = client.spawn(
                    id,
                    username,
                    "${BotConnectionDefaults.HOST}:$port",
                    protocol,
                    spawnRemaining(),
                    messages = steps.needsMessages,
                    required = required,
                )
                break
            } catch (e: McbotConnectException) {
                if (!e.retryable || retries >= 3 || spawnRemaining() <= delayMs) throw e
                retries++
                Thread.sleep(delayMs)
            }
        }
        steps.execute(session, info)
        spec.disconnectAfterMs?.let { delay ->
            check(delay < remaining()) { "mcbot 离场等待超过剩余时间" }
            Thread.sleep(delay)
            session.close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            if (handle.process.isAlive) {
                client.quit(5_000L)
                check(handle.process.waitFor(5, TimeUnit.SECONDS)) { "mcbot 收尾超时" }
            }
            check(handle.process.exitValue() == 0) { "mcbot 异常退出" }
        } catch (e: Exception) {
            handle.pump.budget.fail("RUN_FAIL mcbot-shutdown ${e.javaClass.simpleName}")
            if (e is InterruptedException) Thread.currentThread().interrupt()
        } finally {
            try {
                // 先让监管器结束进程树，防止活进程仍握有管道时阻塞读端关闭。
                handle.stop()
            } finally {
                client.close()
            }
        }
    }
}
