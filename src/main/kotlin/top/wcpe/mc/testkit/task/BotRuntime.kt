package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import top.wcpe.mc.testkit.bot.BotEvent
import top.wcpe.mc.testkit.bot.BotLauncher
import top.wcpe.mc.testkit.bot.BotProcessHandle
import top.wcpe.mc.testkit.bot.BotSession
import top.wcpe.mc.testkit.bot.botLogFile
import top.wcpe.mc.testkit.bot.mcbot.distribution.McbotBinaryResolver
import top.wcpe.mc.testkit.bot.mcbot.distribution.McbotPlatform
import top.wcpe.mc.testkit.bot.mcbot.ipc.IPC_VERSION
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotClient
import top.wcpe.mc.testkit.bot.mcbot.ipc.WAIT_MESSAGE
import top.wcpe.mc.testkit.dsl.BackendPlatform
import top.wcpe.mc.testkit.dsl.BarrierSpec
import top.wcpe.mc.testkit.dsl.McbotFailurePolicy
import top.wcpe.mc.testkit.dsl.McbotStep
import top.wcpe.mc.testkit.dsl.ProxyPlatform
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import top.wcpe.mc.testkit.topology.ResolvedBackend
import top.wcpe.mc.testkit.topology.ResolvedProxy
import java.io.Serializable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 只捕获声明。已启动进程和协议管道由本次构建的服务持有，不进入配置缓存。 */
internal sealed interface BotRuntime : Serializable {
    val requiresNpm: Boolean

    fun launch(ctx: TaskExecutionContext, scenario: ScenarioSpec, backend: ResolvedBackend)

    fun stop(ctx: TaskExecutionContext, scenario: ScenarioSpec)

    companion object {
        // 明确列出已验收的直连版本。不能由版本号区间推断协议，也不能放宽代理的独立限制。
        private val directProtocols = mapOf(
            "1.20" to 763,
            "1.20.1" to 763,
            "1.20.2" to 764,
            "1.20.4" to 765,
            "1.20.6" to 766,
            "1.21" to 767,
            "1.21.1" to 767,
            "1.21.5" to 770,
            "1.21.8" to 772,
        )

        fun validateTopology(scenario: ScenarioSpec, proxy: ResolvedProxy? = null) {
            scenario.expectedExit?.let { exit ->
                val nodes = scenario.backendRefs
                require(
                    !scenario.requireAllBackends && scenario.stressSpec == null && nodes.size == 2 &&
                        nodes.first() == exit.backend && !nodes[0].equals(nodes[1], ignoreCase = true) &&
                        proxy?.platform == ProxyPlatform.BUNGEECORD && proxy.name == scenario.via,
                ) { "预期退出仅适用于 BungeeCord 双后端集群的默认服，不能同时要求全部后端判定" }
                val bot = scenario.botSpecs.singleOrNull()
                require(bot != null && bot.count == 1) { "故障接管要求单一玩家" }
                bot.nativeBot?.let { spec ->
                    require(spec.actions.filterIsInstance<McbotStep.Transfer>().singleOrNull()?.target == nodes.last()) {
                        "故障接管须声明一次切换至存活服的 switchServer"
                    }
                }
            }
            if (scenario.botSpecs.none { it.nativeBot != null }) {
                require(scenario.barriers.isEmpty()) { "场景 ${scenario.name} 的同步屏障只适用于 mcbot" }
                return
            }
            require(scenario.stressSpec == null) { "场景 ${scenario.name} 的 mcbot 暂不支持压测" }
            if (scenario.via != null || scenario.backendRefs.isNotEmpty()) {
                require(proxy != null && proxy.name == scenario.via && proxy.platform == ProxyPlatform.BUNGEECORD) {
                    "mcbot 经代理场景仅支持已声明的 BungeeCord"
                }
            }
            for (spec in scenario.botSpecs) {
                var current = scenario.backendRefs.firstOrNull()
                spec.nativeBot?.actions?.filterIsInstance<McbotStep.Transfer>()?.forEach { transfer ->
                    require(transfer.target in scenario.backendRefs && transfer.target != current) {
                        "mcbot 切服目标必须是集群内另一个已声明的后端"
                    }
                    current = transfer.target
                }
            }
            require(scenario.botSpecs.all { it.count > 0 } && scenario.botSpecs.sumOf { it.count.toLong() } <= McbotClient.MAX_PENDING) {
                "场景 ${scenario.name} 的 mcbot 角色总数须在 1 至 ${McbotClient.MAX_PENDING} 之间"
            }
        }

        fun select(
            scenario: ScenarioSpec,
            version: String,
            offline: Boolean,
            proxy: ResolvedProxy? = null,
            backends: List<ResolvedBackend> = emptyList(),
        ): BotRuntime {
            validateTopology(scenario, proxy)
            val bots = scenario.botSpecs
            if (bots.none { it.nativeBot != null }) return MineflayerRuntime
            require(bots.all { it.nativeBot != null && !it.explicitlyMineflayer }) {
                "场景 ${scenario.name} 不能混用 mcbot 与 Mineflayer"
            }
            require(bots.size == 1 || bots.all { it.role != null }) { "多个 bot 必须分别声明角色名" }
            if (proxy != null) {
                require(backends.isNotEmpty() && backends.all { it.version == version && it.platform == backends.first().platform }) {
                    "mcbot 代理后端须为同一平台和游戏版本"
                }
                val supported = when (backends.first().platform) {
                    BackendPlatform.PAPER -> version == "1.21.1"
                    BackendPlatform.FOLIA -> version == "1.20.1"
                    else -> false
                }
                require(backends.size <= 2 && supported) { "mcbot 经 BungeeCord 仅验证单服或双服的 Paper 1.21.1、Folia 1.20.1" }
            }
            val program = checkNotNull(bots.first().nativeBot)
            val roles = bots.flatMap { bot ->
                val spec = checkNotNull(bot.nativeBot)
                require(bot.action == null && bot.env.isEmpty()) {
                    "mcbot 不能执行旧脚本 action 或 bot 环境变量，请在 mcbot 块中声明动作"
                }
                require(spec.disconnectAfterMs?.let { it in 0L..60_000L } != false) {
                    "mcbot 主动离场等待须为 0 至 60000 毫秒"
                }
                require(spec.version == program.version && spec.executable == program.executable) {
                    "场景 ${scenario.name} 的 mcbot 角色须使用相同版本和可执行文件"
                }
                BotProcessPlanner.expand(scenario.name, listOf(bot)).map { NativeRole(it.key, it.username, spec) }
            }
            require(roles.all { it.username.matches(Regex("[A-Za-z0-9_]{1,16}")) }) {
                "请为 mcbot 指定有效的离线 username"
            }
            require(roles.all { it.id.toByteArray().size <= 128 && it.id.all { ch -> ch.isLetterOrDigit() || ch in "._-" } }) {
                "场景 ${scenario.name} 的 mcbot 标识无效或超过 128 个 UTF-8 字节"
            }
            require(roles.distinctBy { it.id }.size == roles.size && roles.distinctBy { it.username.lowercase() }.size == roles.size) {
                "场景 ${scenario.name} 的 mcbot 展开后标识或用户名重复"
            }
            require(roles.any { it.spec.failurePolicy == McbotFailurePolicy.FAIL_FAST }) {
                "场景 ${scenario.name} 必须至少保留一个不可隔离的 mcbot 角色"
            }
            validateBarriers(scenario, roles)
            val protocol = directProtocols[version]
                ?: throw GradleException("mcbot 未验证直连版本 $version，支持的版本为 ${directProtocols.keys.joinToString()}")
            return NativeRuntime(scenario.name, roles, protocol, offline)
        }

        private fun validateBarriers(scenario: ScenarioSpec, roles: List<NativeRole>) {
            val declared = scenario.barriers.associateBy { it.name }
            val rounds = roles.associate { role ->
                val steps = role.spec.actions.filterIsInstance<McbotStep.Barrier>()
                for (step in steps) {
                    val spec = requireNotNull(declared[step.name]) { "角色 ${role.id} 引用了未声明的屏障 ${step.name}" }
                    require(role.id in spec.participantNames) { "角色 ${role.id} 未列入屏障 ${step.name}" }
                }
                role.id to steps.groupingBy { it.name }.eachCount()
            }
            for (spec in declared.values) {
                val counts = spec.participantNames.map { rounds[it]?.get(spec.name) ?: 0 }
                require(counts.first() > 0 && counts.distinct().size == 1) {
                    "屏障 ${spec.name} 的每个参与者必须声明相同轮数的 awaitBarrier"
                }
            }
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
    private val scenarioName: String,
    private val roles: List<NativeRole>,
    val protocol: Int,
    private val offline: Boolean,
) : BotRuntime {
    override val requiresNpm = false
    val sharedProcess = roles.size > 1
    val processKey = if (roles.size == 1) roles.single().id else "$scenarioName-mcbot"

    override fun launch(ctx: TaskExecutionContext, scenario: ScenarioSpec, backend: ResolvedBackend) {
        val spec = roles.first().spec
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
            processKey,
            ctx.outputBudget(),
            McTestkitTasks.scenarioProcessLifetimeMs(scenario),
            ctx::info,
        )
        try {
            val client = McbotClient(handle.process)
            val process = McbotProcess(handle, client, ctx::info)
            try {
                process.negotiate(spec.version)
                val platform = McbotPlatform.current()
                val target = "${spec.version} ${platform.goos}/${platform.goarch} IPC v$IPC_VERSION 游戏协议 $protocol"
                val requirements = roles.flatMap { requiredMcbotActions(it.spec.actions) }.toSet()
                try {
                    client.preflight(protocol, requirements, 10_000L)
                } catch (e: IllegalStateException) {
                    throw GradleException("mcbot $target 场景预检失败，${e.message}", e)
                }
                ctx.info("mcbot $target 场景预检通过")
                ctx.outputService.get().registerProcess(botLogFile(ctx.layout.resultsDir, processKey), process)
            } catch (e: Exception) {
                process.close()
                throw e
            }
        } catch (e: Exception) {
            if (handle.process.isAlive) handle.stop()
            throw e
        }
    }

    fun connect(
        ctx: TaskExecutionContext,
        port: Int,
        timeoutSeconds: Long,
        barriers: List<BarrierSpec>,
        exit: ClusterExit? = null,
    ) {
        val process = ctx.outputService.get().botProcess(botLogFile(ctx.layout.resultsDir, processKey))
        try {
            process.execute(scenarioName, roles, port, protocol, barriers, timeoutSeconds, ctx.commandChannelToken(), ctx::info, exit)
        } catch (failure: Throwable) {
            // 先让玩家离场，服务端仍能记录本轮失败。清理异常不得替换首个角色错误。
            val interrupted = Thread.interrupted() || failure is InterruptedException
            runCatching { process.close() }.onFailure(failure::addSuppressed)
            // Gradle 会复用当前任务线程。通过异常链保留取消原因，避免后续收尾任务带中断标志取锁。
            if (interrupted) {
                Thread.interrupted()
                throw GradleException("mcbot 场景 $scenarioName 已取消，开始收尾", failure)
            }
            throw failure
        }
        ctx.info("mcbot 已完成场景动作，等待服务端结果")
    }

    override fun stop(ctx: TaskExecutionContext, scenario: ScenarioSpec) {
        ctx.outputService.get().releaseProcess(botLogFile(ctx.layout.resultsDir, processKey))
    }
}

/** 只请求当前计划用到的动作，保留首次出现的顺序以便按下标定位拒绝原因。 */
internal fun requiredMcbotActions(steps: List<McbotStep>): Set<String> =
    steps.flatMapTo(linkedSetOf()) {
        when (it) {
            is McbotStep.Transfer -> listOf("command", "reconnect", WAIT_MESSAGE, "state")
            is McbotStep.EntityTarget -> listOf("register_channel", "interact_entity")
            is McbotStep.BlockChange -> listOf("telemetry:block_change")
            is McbotStep.Respawn -> listOf("respawn", WAIT_MESSAGE, "state")
            is McbotStep.Reconnect -> listOf("reconnect", "state")
            is McbotStep.Inventory -> listOf("inventory")
            is McbotStep.Wait -> listOf(WAIT_MESSAGE)
            is McbotStep.SwitchItem -> listOf("switch_item")
            is McbotStep.Command -> listOf("command")
            is McbotStep.Chat -> listOf("chat")
            is McbotStep.MoveTo -> listOf("move_to")
            is McbotStep.Look -> listOf("look")
            is McbotStep.RegisterChannel -> listOf("register_channel")
            is McbotStep.UnregisterChannel -> listOf("unregister_channel")
            is McbotStep.SendPayload -> listOf("send_payload")
            is McbotStep.WaitPayload -> listOf("register_channel")
            is McbotStep.ExecCommand -> listOf("register_channel", "send_payload", "unregister_channel")
            is McbotStep.WaitPositionCorrection -> listOf("telemetry:position_correction")
            is McbotStep.WaitStateAt -> listOf("state")
            is McbotStep.Barrier -> emptyList() // 本地同步，无需向进程申请动作能力。
        }
    }.apply {
        // 隐式收尾同样需要注销。先保留显式步骤顺序，让缺失动作的下标仍指向原声明。
        if ("register_channel" in this) add("unregister_channel")
    }

/** 场景退出、任务失败和构建服务关闭都可能发起收尾，只有首个调用者拥有退出权。 */
internal class McbotProcess(
    private val handle: BotProcessHandle,
    private val client: McbotClient,
    private val log: (String) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()

    fun negotiate(version: String) {
        client.negotiate(10_000L, version)
        client.ping(5000L)
    }

    fun execute(
        scenario: String,
        roles: List<NativeRole>,
        port: Int,
        protocol: Int,
        barriers: List<BarrierSpec>,
        timeoutSeconds: Long,
        commandToken: String,
        info: (String) -> Unit,
        exit: ClusterExit? = null,
    ) {
        McbotRoles(client, scenario, port, protocol, barriers, timeoutSeconds, commandToken, info).run(roles, exit)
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
                val counts = client.resourceCounts()
                log(
                    "mcbot 已回收 connections=${counts.connections} requests=${counts.requests} " +
                        "subscriptions=${counts.subscriptions} alive=${handle.process.isAlive}",
                )
            }
        }
    }
}
