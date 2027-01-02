package top.wcpe.mc.testkit.task

import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.FileCollection
import org.gradle.api.logging.Logger
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.TaskProvider
import top.wcpe.mc.testkit.bot.BotConnection
import top.wcpe.mc.testkit.bot.BotLauncher
import top.wcpe.mc.testkit.bot.BotProcessContext
import top.wcpe.mc.testkit.bot.BotProcessHandle
import top.wcpe.mc.testkit.bot.LEDGER_KEY_BACKEND
import top.wcpe.mc.testkit.bot.LEDGER_KEY_PROXY
import top.wcpe.mc.testkit.bot.OutputBudget
import top.wcpe.mc.testkit.bot.ProcessLedger
import top.wcpe.mc.testkit.bot.RunOutputSupervisor
import top.wcpe.mc.testkit.bot.botLogFile
import top.wcpe.mc.testkit.config.BackendBungeeCordConfig
import top.wcpe.mc.testkit.config.BackendVelocityConfig
import top.wcpe.mc.testkit.config.MinecraftVersionGroup
import top.wcpe.mc.testkit.config.ProxyProtocolVersion
import top.wcpe.mc.testkit.config.StressProxyBinding
import top.wcpe.mc.testkit.config.VELOCITY_FORWARDING_SECRET_FILE
import top.wcpe.mc.testkit.config.bungeeClusterProxyConfigYml
import top.wcpe.mc.testkit.config.bungeeProxyConfigYml
import top.wcpe.mc.testkit.config.bungeeStressProxyConfigYml
import top.wcpe.mc.testkit.config.localBungeeConfig
import top.wcpe.mc.testkit.config.velocityForwardingModeForBackend
import top.wcpe.mc.testkit.config.velocityProxyConfigToml
import top.wcpe.mc.testkit.console.AttachCommand
import top.wcpe.mc.testkit.console.ConsoleOutput
import top.wcpe.mc.testkit.console.ServeConsoleHost
import top.wcpe.mc.testkit.contract.McTestkitContract
import top.wcpe.mc.testkit.contract.McTestkitDefaults
import top.wcpe.mc.testkit.contract.McTestkitEnv
import top.wcpe.mc.testkit.contract.McTestkitResultFile
import top.wcpe.mc.testkit.contract.McTestkitRunDirectories
import top.wcpe.mc.testkit.contract.McTestkitTaskNames
import top.wcpe.mc.testkit.driver.DriverLauncher
import top.wcpe.mc.testkit.driver.driverLogFile
import top.wcpe.mc.testkit.dsl.BotSpec
import top.wcpe.mc.testkit.dsl.DriverSpec
import top.wcpe.mc.testkit.dsl.HookContext
import top.wcpe.mc.testkit.dsl.McTestkitExtension
import top.wcpe.mc.testkit.dsl.ProxyPlatform
import top.wcpe.mc.testkit.dsl.ScenarioHook
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import top.wcpe.mc.testkit.dsl.ServeSpec
import top.wcpe.mc.testkit.dsl.StressSpec
import top.wcpe.mc.testkit.dsl.VersionMatrixSpec
import top.wcpe.mc.testkit.provision.JarCache
import top.wcpe.mc.testkit.provision.JavaRuntimeSelector
import top.wcpe.mc.testkit.provision.ProvisionPlatform
import top.wcpe.mc.testkit.provision.PseudoTerminal
import top.wcpe.mc.testkit.provision.ServerJarProvisioner
import top.wcpe.mc.testkit.provision.ServerLauncher
import top.wcpe.mc.testkit.provision.ServerProcessTracker
import top.wcpe.mc.testkit.provision.WaterfallModuleProvisioner
import top.wcpe.mc.testkit.provision.backendServerArgs
import top.wcpe.mc.testkit.provision.provisionPidFile
import top.wcpe.mc.testkit.topology.ResolvedBackend
import top.wcpe.mc.testkit.topology.ResolvedProxy
import top.wcpe.mc.testkit.topology.Topology
import top.wcpe.mc.testkit.topology.TopologyResolver
import top.wcpe.mc.testkit.verify.ResultReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.TimeUnit

/** Gradle 任务分组名（生成的 e2e 任务都归此组，`./gradlew tasks` 下成组展示）。 */
private const val TASK_GROUP = "mc-testkit e2e"

/** 本次构建输出预算与进程监管的共享构建服务名（[RunOutputService]）。 */
private const val RUN_OUTPUT_SERVICE = "mc-testkit-run-output"

/** 持久手测（serve）任务分组名（与 e2e 测试任务分开展示，语义是「起服供人手测」而非「跑测试」）。 */
private const val SERVE_TASK_GROUP = "mc-testkit serve"

/** Gradle 属性名：覆盖机器人目录（缺省 [RunLayout.DEFAULT_BOT_DIR]）。 */
private const val BOT_DIR_PROPERTY = "mcTestkit.botDir"

/** 结果文件写出后，给后端 JVM 优雅自停的窗口（秒）；到时仍未退则强杀（不空等到上限）。 */
private const val BACKEND_SELF_STOP_GRACE_SECONDS = 30L

/** 后端与代理都需关闭 ANSI，消费者节点参数在其后、Java agent 最后追加。 */
private val FRAMEWORK_JVM_ARGS = listOf(
    "-Dterminal.ansi=false",
    "-Dnet.kyori.ansi.colorLevel=none",
    // 钉住服务端 JVM 的默认字符集：不钉的话它会跟随平台 locale（Windows GBK 等），
    // 中文日志 / 配置读写随之漂移；框架自己按 UTF-8 读日志，两边对齐才稳定（同款取舍见 run-task #60/#61）
    "-Dfile.encoding=UTF-8",
    "-Dtaboolib.debug=true",
)

/**
 * 落盘一个服务端 / 代理进程的收尾凭证：pid 文件（当前一轮的快路径）+ 进程台账（跨轮次的兜底路径）。
 *
 * 两处都写是有意的冗余，各管一段生命周期，缺一不可（见 [ProcessLedger] 与 [stopTrackedProcesses]）：
 * - **pid 文件**是当前一轮的凭证，被停任务优先读取；但它会被下一轮起服覆盖、随运行目录清理消失。
 * - **台账**落结果目录（无任何清理点，随 `build/` 走），故上一轮被强杀留下的进程仍能被找回来。
 *
 * @param ctx 任务执行上下文（提供结果目录）。
 * @param pidFile 本轮的 pid 文件（位置随调用方，集群 / 代理落结果目录、单 serve 落运行目录）。
 * @param ledgerKey 台账 key（`backend/<名>` 等，同一逻辑进程重复登记即覆盖为最新一轮）。
 * @param process 刚起的进程。
 * @param port 监听端口（进台账，供收尾后复验端口是否真的释放）。
 */
private fun recordProcessedPid(
    ctx: TaskExecutionContext,
    pidFile: File,
    ledgerKey: String,
    process: Process,
    port: Int,
) {
    // 登记失败必须强杀刚起的进程再抛。
    //
    // 调用方是 `proxyProcess = startProxyBackground(...)` / `backendProcesses[name] = startBackendBackground(...)`
    // —— 赋值发生在函数正常返回之后。这里一旦抛异常，finally 的收尾列表里**没有**这个进程，
    // 它就成了孤儿：活着、占着端口、台账里也没有记录，之后的 stop 任务同样找不到它。
    // ServerLauncher.launch 对同款情形有「强杀刚起的进程」的保护，这里对齐。
    try {
        // 带身份写入 pid（pid + 启动时刻）：停任务按 pid 文件收尾前会核对，防 pid 复用误杀
        top.wcpe.mc.testkit.contract.McTestkitPidFile.write(pidFile, process.pid())
        ProcessLedger.record(ctx.layout.resultsDir, ledgerKey, process.pid(), port)
    } catch (ex: Exception) {
        ctx.warn("登记进程 $ledgerKey（pid=${process.pid()}）失败，已强杀该进程：${ex.message}")
        runCatching { process.destroyForcibly() }
        throw ex
    }
}

/**
 * 起 bot 前等后端 / 代理端口可连的就绪门上限（秒）。
 *
 * 这是**确定性就绪门**而非定时等待：等多久取决于进程何时真正接受连接（快环境几秒、慢 CI 久些），
 * 到点才放 bot——不靠 bot 盲重试去赛进程启动，慢 runner 上也稳；端口迟迟不开（启动失败）则到此上限报错。
 */
private const val PORT_READINESS_TIMEOUT_SECONDS = 300L

/**
 * 任务执行期上下文快照（配置缓存兼容）。
 *
 * 注册期（配置期）从 [Project] 一次性提取动作执行所需的全部**可序列化**值；任务动作闭包（doLast /
 * shutdown hook）只捕获本对象与拓扑 / 声明数据（均已实现 Serializable），**绝不捕获 `Project`**——
 * 否则 Gradle 9.x 配置缓存存储阶段报 `cannot serialize DefaultProject`、构建失败（退出码非零）。
 *
 * 执行期按名读环境变量统一走 [readEnv]（`System.getenv`，与 Gradle `providers.environmentVariable`
 * 取值等价），避免捕获 `ProviderFactory`；相对路径解析基准与日志器同样在此固化。
 *
 * @property logger Gradle 日志器（注册期自 `project.logger` 提取）。
 * @property layout 运行目录布局（注册期自 project.layout / gradle / 根工程解析）。
 * @property projectDir 消费工程目录（节点资源相对路径的解析基准）。
 * @property botDir 机器人目录（注册期按 Gradle 属性 `mcTestkit.botDir` 解析定形）。
 * @property dependencies 依赖注入声明快照（注册期自 DSL 提取；执行期解析 jar）。
 */
internal class TaskExecutionContext(
    val logger: Logger,
    val layout: RunLayout,
    val projectDir: File,
    val botDir: File,
    val dependencies: DependencyDeclarations,
    val outputService: Provider<RunOutputService>,
    val retention: RetentionPolicy = RetentionPolicy { null },
) : java.io.Serializable {
    fun clearResult(scenario: String) {
        if (retention.archive) layout.archiveResult(scenario)
        clearPreviousScenarioResult(layout.resultsDir, scenario)
    }

    /**
     * 本次构建共用的输出预算与进程监管，不接手结果目录：停进程、清理与场景后钩子这类收尾用它。
     *
     * 构建服务随每次顶层构建新建，任务与本上下文经配置缓存序列化后拿到的仍是同一个。
     */
    fun runBudget(): OutputBudget = outputService.get().budget

    /** 接手结果目录（[RunOutputService.attach]）并返回本次构建的输出预算；会起 bot / 钩子进程的路径用它。 */
    fun outputBudget(): OutputBudget = outputService.get().attach(layout.resultsDir)

    /**
     * 本次构建的 console 命令通道令牌，下发给服务端桩与 bot 进程 env，桩据此鉴权（fail-closed）。
     *
     * 委托给构建服务 [RunOutputService.commandChannelToken]：配置缓存复用时各任务拿到本上下文的
     * 独立副本，字段级缓存会让后端任务与 bot 任务摇出不同令牌（回归 finding BUG-0001）。
     */
    fun commandChannelToken(): String = outputService.get().commandChannelToken()

    /**
     * 下发给后端桩的命令通道 env：令牌 + 许可发送者名单（本轮 bot 用户名）。
     *
     * [senders] 为空时下发空串——桩按「无 bot 场景」拒绝一切 console 命令请求（无合法来源）。
     */
    fun commandChannelEnv(senders: List<String>): Map<String, String> = mapOf(
        McTestkitEnv.CMD_TOKEN to commandChannelToken(),
        McTestkitEnv.CMD_SENDERS to senders.joinToString(","),
    )

    /** 接手结果目录后做健康检查；读判定结果前后调用，上一次构建遗留的隐患与本次的输出失败都在这里抛出。 */
    fun checkRunHealthy() {
        val service = outputService.get()
        service.attach(layout.resultsDir)
        service.checkHealthy()
    }

    /** [pid] 是否是本次构建起的、仍在进程监管下的 bot / 钩子进程；停止任务把它们留给监管，不按台账另杀一遍。 */
    fun ownsProcess(pid: Long): Boolean = runBudget().supervisor.owns(pid)

    /** 任务执行期按名读环境变量（不捕获任何 Gradle 对象，兼容配置缓存序列化）。 */
    fun readEnv(name: String): String? = System.getenv(name)

    /** 中文 lifecycle 日志（统一 `[mc-testkit]` 前缀）。 */
    fun info(message: String) {
        logger.lifecycle("[mc-testkit] $message")
    }

    /** 中文 warn 日志（统一 `[mc-testkit]` 前缀）。 */
    fun warn(message: String) {
        logger.warn("[mc-testkit] $message")
    }
}

/**
 * 任务编排装配入口（任务自动编排 整合器）。
 *
 * 在 [McTestkitPlugin][top.wcpe.mc.testkit.McTestkitPlugin] 的 `apply()` 末尾、`afterEvaluate` 里调用：
 * 先经 [TopologyResolver.resolve] 复用 拓扑 DSL 配置期校验（无环 / 命名 / 路由 / 端口 / 场景引用，
 * 失败抛**中文** `GradleException`），再按 `mcTestkit { }` 声明**数据驱动**注册任务（命名严格按
 * [McTestkitTaskNames]）。任务体的副作用（下载 / 起进程 / 判定）全放 `doLast`，**配置期只注册不执行**
 * （TestKit 不联网 / 不起进程仍可过任务注册与 `help`；真实跑通属 首个消费者验证 实机维度）。
 */
object McTestkitTasks {

    /** 装配全部 e2e 任务。 */
    fun register(project: Project, extension: McTestkitExtension) {
        // ① 把进程台账与结果文件读取的告警接到 Gradle 日志（默认落 stderr，因为 bot/ 与 verify/
        //    包只依赖 contract/ 与 JDK，不引入 Gradle API）。这两类告警都代表「能力降级」——
        //    台账写不进去跨构建收不回进程、结果文件编码不合法让 message 受损——需要用户知道。
        ProcessLedger.useWarningSink { project.logger.warn(it) }
        top.wcpe.mc.testkit.verify.ResultReader.useWarningSink { project.logger.warn(it) }

        // ①' 复用 拓扑 DSL 解析 + 配置期校验（失败即抛中文 GradleException，阻断后续注册）
        val topology = TopologyResolver.resolve(extension)

        // ①' 多 bot 展开后 key/username 唯一性校验（单场景多 bot）：TopologyResolver 只查 role 唯一，
        // 但 role 不同的两 bot 展开后仍可能撞 key（如 bot("w"){count=2} 与 bot("w-1")），故在此用
        // BotProcessPlanner 展开真源查重，杜绝 pid 互相覆盖致收尾漏杀残留。
        extension.declaredScenarios.forEach { scenario ->
            if (scenario.requireAllBackends || scenario.expectedExit != null) {
                require(scenario.backendRefs.size >= 2 && scenario.stressSpec == null) { "逐服判定只适用于多后端非压测集群" }
                require((scenario.backendRefs + scenario.name).all { it.matches(Regex("[A-Za-z0-9_-]+")) }) {
                    "逐服判定的后端名和场景名只能包含字母、数字、短横线和下划线"
                }
            }
            BotRuntime.validateTopology(scenario, topology.proxies.firstOrNull { it.name == scenario.via })
            BotProcessPlanner.firstConflict(scenario.name, scenario.botSpecs)?.let { conflict ->
                throw GradleException(
                    "mcTestkit 场景「${scenario.name}」多 bot 展开后$conflict；" +
                        "请改用唯一的角色名 / 用户名 / count 组合（注意 count>1 会派生「<角色>-<序号>」，勿与其它角色撞名）。",
                )
            }
            BotProcessPlanner.firstBarrierConflict(scenario.name, scenario.botSpecs, scenario.barriers)?.let { conflict ->
                throw GradleException(
                    "mcTestkit 场景「${scenario.name}」$conflict；" +
                        "屏障参与者须使用 BotProcessPlanner 展开的 key，复制 bot 请使用「角色-序号」。",
                )
            }
        }
        // serve 的可选 bot（serve 人机混场）同样查展开后 key/username 唯一，杜绝 pid 互相覆盖致收尾漏杀残留
        extension.declaredServes.forEach { serve ->
            require(serve.botSpecs.none { it.nativeBot != null }) { "serve 暂不支持 mcbot，请使用直连场景" }
            BotProcessPlanner.firstConflict(serve.name, serve.botSpecs)?.let { conflict ->
                throw GradleException(
                    "mcTestkit serve「${serve.name}」多 bot 展开后$conflict；" +
                        "请改用唯一的角色名 / 用户名 / count 组合（注意 count>1 会派生「<角色>-<序号>」，勿与其它角色撞名）。",
                )
            }
        }

        // ② 配置期一次性提取动作执行上下文快照（全部可序列化）：动作闭包捕获 ctx 而非 Project，
        //    兼容 Gradle 9.x 配置缓存（捕获 Project 会在存储阶段报 cannot serialize DefaultProject）
        val ctx = executionContextOf(project, extension, topology)

        // ②' Maven 坐标来源（依赖插件 + 服务端/代理 jar）：只传给需要它们的任务注册点，
        //     避免无关任务触发仓库访问；服务端坐标在注册期先查镜像，命中即不创建解析配置
        val mavenSources = MavenCoordinateSources.of(
            project = project,
            cache = JarCache(layoutOf(project).jarCacheRoot),
            pluginCoordinates = extension.declaredDependencies.mavenPlugins.toList(),
            serverCoordinates = serverCoordinatesOf(extension),
        )

        // ③ 固定名任务（npm 安装 / 缓存回写 / 清缓存 / 收掉之前的构建留下的进程）
        registerFixedTasks(project, ctx, topology.backends)
        registerStopProcessesTask(project, ctx, topology)

        // ④ 数据驱动：每个场景注册 prepare / e2e（+ bot 时 launch / withBot；+ via 时经代理任务）
        // 显式声明的产物来源（ADR-0025）向下传递，供 prepare / verify / serve 自动接线
        val pluginUnderTestSource = extension.declaredDependencies.pluginUnderTestFiles
        // 依赖插件的产物来源（ADR-0026）同样向下传递，供 prepare 自动接线
        val pluginSourceFiles = extension.declaredDependencies.pluginFiles
        extension.declaredScenarios.forEach { scenario ->
            registerScenarioTasks(
                project = project,
                ctx = ctx,
                topology = topology,
                scenario = scenario,
                mavenSources = mavenSources,
                pluginUnderTestSource = pluginUnderTestSource,
                pluginSourceFiles = pluginSourceFiles,
            )
        }

        // ④' 常驻批量车道：每个 batch 注册 e2eBatch<Name> + stopBatch<Name>（常驻批量复用，加法非破坏）。
        //     成员场景的原车道任务（e2e<Key> 等）已在 ④ 照常注册——同一幕两边都能跑，串行边见 ⑦'。
        extension.declaredBatches.forEach { batch ->
            registerBatchTask(project, ctx, topology, batch, extension, mavenSources, pluginUnderTestSource, pluginSourceFiles)
        }

        // ⑤ 持久手测：每个 serve 注册 serve<Key> + stop<Key>Serve（持久手测 serve，ADR-0011）
        extension.declaredServes.forEach { serve ->
            registerServeTasks(project, ctx, topology, serve, mavenSources, pluginUnderTestSource)
        }

        // ⑥ 版本矩阵聚合：e2eMatrix<Key> / e2eMatrix<Key>SmokeOnly + mustRunAfter 串行链
        extension.declaredVersionMatrices.forEach { matrix ->
            registerVersionMatrixAggregate(project, matrix)
        }

        // ⑦ 共享同一后端的场景自动串行（ADR-0026）
        chainScenariosSharingBackend(project, topology, extension)

        // ⑦' 常驻批量与「共用同一后端的全部场景运行期任务」串行（同一运行目录 / 端口，互踩风险同型）。
        //     单向边就够：批量排在同后端全部场景之后，无论同命令行里的请求顺序如何两者相对顺序已定。
        chainBatchSharingBackend(project, topology, extension)

        // ⑧ 场景与 serve 任务排在 stopE2eProcesses 之后
        orderRuntimeTasksAfterStopProcesses(project, extension)
    }

    /**
     * 让**共用同一后端**的场景自动串行，避免同一条命令里请求多个场景时互相踩踏。
     *
     * 问题：一个后端名对应唯一的运行目录（`run-<backendName>`）与端口。共用该后端的两个场景一旦被
     * 同时请求（`./gradlew e2eA e2eB`），就会并发往同一目录复制服务端运行库（实测
     * `FileAlreadyExistsException`）、在对方服务端运行期间清空该目录，或争同一端口。这类失败与
     * `org.gradle.parallel` 无关——Gradle 本就会并行调度没有依赖关系的任务，消费方无从下手。
     *
     * 做法见 [sharedBackendOrderEdges]（纯函数，规则与理由都在那里），此处只负责把边落成
     * `mustRunAfter`。**组间不加约束**：不同后端有独立目录与端口，可以安全并行。
     *
     * 与版本矩阵的串行链（[registerVersionMatrixAggregate]）互补：矩阵按版本展开，这里按后端归组。
     */
    private fun chainScenariosSharingBackend(
        project: Project,
        topology: Topology,
        extension: McTestkitExtension,
    ) {
        val edges = sharedBackendOrderEdges(topology, extension.declaredScenarios)
        val registered = project.tasks.names
        edges.forEach { (taskName, afterNames) ->
            // 各场景形态注册的任务不同（直连 / 经代理 / 集群 / 压测 / 有无 bot），未注册的边直接跳过
            if (taskName !in registered) return@forEach
            val existing = afterNames.filter { it in registered }
            if (existing.isNotEmpty()) {
                project.tasks.named(taskName).configure { mustRunAfter(existing) }
            }
        }
    }

    /**
     * 让常驻批量任务与「共用同一后端的全部场景运行期任务」互相串行（常驻批量复用）。
     *
     * 批量与「同后端的场景任务」互踩的风险与场景↔场景完全同型（同一运行目录、同一端口）：
     * 批量起服会清空 / 占用该后端的运行目录与端口，与同后端场景并行就会互删目录、互争端口。
     * [chainScenariosSharingBackend] 只编场景↔场景的边、**不知道批量的存在**，故此处单独补。
     *
     * 方向取「批量排在同后端全部场景之后」（声明上批量是聚合入口，后跑更直观）：
     * `mustRunAfter` 是无依赖关系时的排序约束，批量「排在场景之后」这一条边已确定两者的相对顺序
     * （场景先、批量后），无论同命令行里的请求顺序如何——方向唯一即足够，**不动场景侧**（加法非破坏）。
     *
     * 批与批之间：共享后端的批按声明顺序串行（同一运行目录 / 端口同样是踩踏点）。
     */
    private fun chainBatchSharingBackend(
        project: Project,
        topology: Topology,
        extension: McTestkitExtension,
    ) {
        val registered = project.tasks.names
        extension.declaredBatches.forEach { batch ->
            val batchTask = McTestkitTaskNames.batch(batch.name)
            if (batchTask !in registered) return@forEach
            // 该批成员涉及的后端集合（v1 校验 V3 已保证单后端，但按集合算不假设，便于将来放宽）
            val members = batch.scenarioRefs.mapNotNull { ref ->
                extension.declaredScenarios.firstOrNull { it.name == ref }
            }
            val batchBackends = members.flatMap { backendNamesOfScenario(topology, it) }.toSet()
            // 同后端的全部场景运行期任务都排前
            val predecessors = extension.declaredScenarios
                .filter { s -> backendNamesOfScenario(topology, s).any { it in batchBackends } }
                .flatMap { scenarioRuntimeTaskNames(it) }
                .filter { it in registered }
            // 批与批之间：共享后端的批按声明顺序串行
            val batchPredecessors = extension.declaredBatches
                .takeWhile { it !== batch }
                .filter { other ->
                    other !== batch && other.scenarioRefs.mapNotNull { ref ->
                        extension.declaredScenarios.firstOrNull { it.name == ref }
                    }.flatMap { backendNamesOfScenario(topology, it) }.any { it in batchBackends }
                }
                .map { McTestkitTaskNames.batch(it.name) }
                .filter { it in registered }
            val all = (predecessors + batchPredecessors).distinct()
            if (all.isNotEmpty()) {
                project.tasks.named(batchTask).configure { mustRunAfter(all) }
            }
        }
    }

    /**
     * 同一条命令里先收掉之前的构建留下的进程，再跑本次的场景与 serve：`./gradlew stopE2eProcesses e2e<Key>`
     * 一步恢复；[McTestkitTaskNames.STOP_PROCESSES] 也就碰不到本次构建起的服务端与代理（它们不归进程监管，
     * 台账核对身份又对得上，并发跑就会被当成残留停掉）。
     */
    private fun orderRuntimeTasksAfterStopProcesses(project: Project, extension: McTestkitExtension) {
        val runtimeTasks = extension.declaredScenarios.flatMap { scenario ->
            scenarioRuntimeTaskNames(scenario) +
                McTestkitTaskNames.beforeScenario(scenario.name) +
                McTestkitTaskNames.afterScenario(scenario.name)
        } + extension.declaredServes.map { McTestkitTaskNames.serve(it.name) } +
            // 常驻批量同样是运行期任务：同一条命令里先收掉之前的构建留下的进程再跑批量，
            // 否则批量起服会被当成残留停掉（与场景 / serve 同理由）。
            extension.declaredBatches.map { McTestkitTaskNames.batch(it.name) }
        val registered = project.tasks.names
        runtimeTasks.filter { it in registered }.forEach { taskName ->
            project.tasks.named(taskName).configure { mustRunAfter(McTestkitTaskNames.STOP_PROCESSES) }
        }
    }

    /**
     * 为版本矩阵注册串行聚合任务。
     *
     * 场景任务本身已由 [registerScenarioTasks] 注册；此处只挂聚合 dependsOn 与 mustRunAfter 链，
     * 避免 `org.gradle.parallel=true` 时多个 Paper 端口/下载缓存踩踏。
     */
    private fun registerVersionMatrixAggregate(
        project: Project,
        matrix: VersionMatrixSpec,
    ) {
        val orderedTaskNames = matrix.entries.map { entry ->
            val scenarioName = if (entry.bot) "full-${entry.key}" else "smoke-${entry.key}"
            if (entry.bot) {
                McTestkitTaskNames.withBot(scenarioName)
            } else {
                McTestkitTaskNames.verify(scenarioName)
            }
        }
        val smokeTaskNames = matrix.entries.filter { !it.bot }.map { entry ->
            McTestkitTaskNames.verify("smoke-${entry.key}")
        }

        fun chainSerial(names: List<String>) {
            for (i in 1 until names.size) {
                project.tasks.named(names[i]).configure { mustRunAfter(names[i - 1]) }
            }
        }

        registerTask(project, McTestkitTaskNames.versionMatrix(matrix.name)) { task ->
            task.group = TASK_GROUP
            task.description =
                "串行跑版本矩阵「${matrix.name}」全部场景（${orderedTaskNames.size} 个）"
            task.dependsOn(orderedTaskNames)
        }
        chainSerial(orderedTaskNames)

        if (smokeTaskNames.isNotEmpty()) {
            registerTask(project, McTestkitTaskNames.versionMatrixSmokeOnly(matrix.name)) { task ->
                task.group = TASK_GROUP
                task.description =
                    "串行跑版本矩阵「${matrix.name}」smoke 子集（${smokeTaskNames.size} 个，无 bot）"
                task.dependsOn(smokeTaskNames)
            }
            chainSerial(smokeTaskNames)
        }
    }

    /**
     * 收集全部**服务端 / 代理 jar 的 Maven 坐标**声明（后端在前、代理在后，各自按声明顺序）。
     *
     * 去重后返回：同一坐标（如两个后端共用同一服务端构件）只需一份镜像与一份解析配置。
     */
    private fun serverCoordinatesOf(extension: McTestkitExtension): Map<String, Set<String>> {
        val coordinates = linkedMapOf<String, MutableSet<String>>()

        fun register(coordinate: String?, platform: ProvisionPlatform) {
            if (coordinate != null) {
                coordinates.getOrPut(coordinate) { linkedSetOf() } += platform.jarEnv
            }
        }

        extension.declaredBackends.forEach { backend ->
            register(backend.mavenServer, ProvisionPlatform.fromId(backend.platform.name.lowercase()))
        }
        extension.declaredProxies.forEach { proxy ->
            register(proxy.mavenServer, ProvisionPlatform.fromId(proxy.platform.name.lowercase()))
        }
        return coordinates.mapValues { it.value.toSet() }
    }

    /**
     * 配置期一次性提取动作执行上下文快照（全部可序列化，供动作闭包安全捕获，兼容配置缓存）。
     *
     * 后端的持久运行目录（`backend { runDirectory }`）在这里按工程目录解析并校验，写进布局后各编排路径经
     * [RunLayout.backendRunDir] / [RunLayout.clusterBackendRunDir] 统一生效。
     */
    private fun executionContextOf(project: Project, extension: McTestkitExtension, topology: Topology): TaskExecutionContext {
        val layout = layoutOf(project).let { base ->
            base.withBackendRunDirOverrides(resolvePersistentBackendRunDirs(project.projectDir, base.workRoot, topology.backends))
        }
        return TaskExecutionContext(
            logger = project.logger,
            layout = layout,
            outputService = runOutputService(project),
            retention = RetentionPolicy { project.providers.gradleProperty("mcTestkit.$it").orNull },
            projectDir = project.projectDir,
            // Isolated Projects：不用 `project.findProperty(...)`——它会沿项目层级上溯到父项目，
            // IP 下报 `cannot dynamically look up a property in the parent project`。
            // `providers.gradleProperty` 只读本构建的 Gradle 属性（含 -P 与 gradle.properties），
            // 对 BOT_DIR_PROPERTY 这类命令行开关语义等价且对配置缓存友好。
            botDir = layout.botDir(project.providers.gradleProperty(BOT_DIR_PROPERTY).orNull),
            dependencies = DependencyDeclarations(
                pluginUnderTest = extension.declaredDependencies.pluginUnderTest,
                plugins = extension.declaredDependencies.plugins.toList(),
                pluginUnderTestSelfJar = extension.declaredDependencies.selfJar,
                mavenPlugins = extension.declaredDependencies.mavenPlugins.toList(),
                // 产物来源在配置期已解析为具体文件；此处取其路径供执行期注入（ADR-0026）
                pluginFiles = extension.declaredDependencies.pluginFiles
                    .flatMap { files -> files.files }
                    .map { it.absolutePath },
            ),
        )
    }

    /** 注册固定名任务（[McTestkitTaskNames] 常量）。 */
    private fun registerFixedTasks(project: Project, ctx: TaskExecutionContext, backends: List<ResolvedBackend>) {
        registerExec(project, McTestkitTaskNames.NPM_INSTALL_BOT) { task ->
            task.group = TASK_GROUP
            task.description = "安装机器人 mineflayer 依赖（npm install）"
            // 工作目录 / 命令在配置期定形（不执行 npm）；真正安装在任务执行期。
            // 复用上面已按 `providers.gradleProperty` 解析好的 ctx.botDir：这里再调一次
            // `project.findProperty(...)` 不仅重复，而且同样会在 Isolated Projects 下崩
            // （沿项目层级上溯父项目），让上一处的修复形同虚设。
            task.workingDir = ctx.botDir
            // `--prefer-offline`：依赖已在本地缓存时**不访问网络**。
            //
            // ## 为何必须加这个参数
            //
            // 每启动一个场景都跑一次 `npm install`。而 npm 默认即使依赖已完整，
            // 也会向 registry 发请求核对 dist-tags——在依赖已就绪时要等几秒，
            // 网络一抖就直接失败：
            //
            //     javax.net.ssl.SSLHandshakeException: Remote host terminated the handshake
            //
            // 真机上见过两次，两次都把整条 e2e 链打断，而它跟被测代码毫无关系。
            //
            // `--prefer-offline` 让 npm 优先用本地缓存，**只在缺包时**才联网。
            // 这保留了“首次运行能装上”的能力，同时把后续场景的网络依赖降到零。
            //
            // 不用 `--offline`：那会让首次运行直接失败（缓存里什么都没有）。
            task.commandLine(npmExecutable(), "install", "--no-audit", "--no-fund", "--prefer-offline")
        }

        registerTask(project, McTestkitTaskNames.SYNC_RUNTIME_CACHE, ownsRunOutput = false) { task ->
            task.group = TASK_GROUP
            task.description = "将运行库 / 下载缓存回写到持久缓存目录"
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                val active = ProcessLedger.records(ctx.layout.resultsDir).filter { it.isAlive() }.map { it.key }.toSet()
                val prepared = ctx.outputService.get().preparedBackends
                // 独立调用同步时仍可修复已准备的目录。自动收尾只处理本次构建涉及的后端。
                val inactive = backends.filter {
                    "$LEDGER_KEY_BACKEND/${it.name}" !in active &&
                        (prepared.isEmpty() || ctx.layout.backendRunDir(it.name) in prepared)
                }
                val written = syncBackendRuntimeCaches(ctx.layout, inactive, ctx::readEnv) { it in prepared }
                if (ctx.retention.automatic && inactive.any { ctx.layout.backendRunDir(it.name) in prepared }) {
                    ctx.outputService.get().scheduleMaintenance(ctx.layout, ctx.retention)
                }
                if (written.isEmpty()) {
                    ctx.info("没有可回写的运行库（运行目录为空）；持久缓存：${ctx.layout.persistentServerBaseDir.absolutePath}")
                } else {
                    val detail = written.entries.joinToString("，") { (backendName, entries) ->
                        "$backendName(${entries.joinToString("/")})"
                    }
                    ctx.info("已更新持久缓存：${ctx.layout.persistentServerBaseDir.absolutePath} ← $detail")
                }
            }
        }

        registerTask(project, McTestkitTaskNames.RUNTIME_CACHE_INFO, ownsRunOutput = false) { task ->
            task.group = TASK_GROUP
            task.description = "统计共享运行库对象数量及字节数"
            task.doLast { ctx.info(ctx.layout.runtimeCacheInfo()) }
        }

        for (apply in listOf(false, true)) {
            val name = if (apply) McTestkitTaskNames.PRUNE_RETENTION else McTestkitTaskNames.PREVIEW_RETENTION
            registerTask(project, name, ownsRunOutput = false) { task ->
                task.group = TASK_GROUP
                task.description = if (apply) "按显式策略回收无引用的缓存和过期验收资料" else "只读盘点运行库和验收资料，预览保留原因及预计回收量"
                task.doLast { ctx.layout.maintainRetention(ctx.retention, apply) { ctx.info(it) } }
            }
        }

        val days = project.providers.gradleProperty("mcTestkit.cacheMaxAgeDays")
        val limit = project.providers.gradleProperty("mcTestkit.cacheMaxMiB")
        registerTask(project, McTestkitTaskNames.PRUNE_RUNTIME_CACHE, ownsRunOutput = false) { task ->
            task.group = TASK_GROUP
            task.description = "按最近使用时间及容量回收共享运行库对象"
            task.doLast {
                val age = days.orNull?.toLong()
                val bytes = limit.orNull?.toLong()?.let { Math.multiplyExact(it, 1024L * 1024) }
                require(age != null || bytes != null) { "请指定 -PmcTestkit.cacheMaxAgeDays 或 -PmcTestkit.cacheMaxMiB" }
                ctx.info(ctx.layout.runtimeStore.maintain(age, bytes))
            }
        }

        registerTask(project, McTestkitTaskNames.PURGE_RUNTIME_CACHE, ownsRunOutput = false) { task ->
            task.group = TASK_GROUP
            task.description = "清理当前项目的运行库清单，保留共享对象及其他项目清单"
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                ctx.info("已清理本项目 ${ctx.layout.purgeRuntimeIndexes()} 份运行库缓存清单")
            }
        }
    }

    /**
     * 注册 [McTestkitTaskNames.STOP_PROCESSES]：收掉之前的构建留下的进程，不接手结果目录。
     *
     * 只认身份核对得上的进程（[stopTrackedProcesses]）：进程台账里的服务端、代理、bot 与钩子进程核对命令与
     * 启动时刻后连同子孙进程一起收，`output-run.state` 里收尾时没停下的进程核对 pid 与启动时刻后收。
     * 不按 pid 文件停：pid 文件不带身份，之前的构建留下的那份可能已指向复用了这个 pid 的无关进程。
     * 本次构建仍在监管的进程留给监管。
     */
    private fun registerStopProcessesTask(project: Project, ctx: TaskExecutionContext, topology: Topology) {
        val layout = ctx.layout
        val ports = topology.backends.map { it.port } + topology.proxies.map { it.port }
        registerTask(project, McTestkitTaskNames.STOP_PROCESSES, ownsRunOutput = false) { task ->
            task.group = TASK_GROUP
            task.description = "停掉之前的构建留下的全部后端、代理、机器人与钩子进程（按进程台账核对身份收尾，不接手结果目录）"
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容配置缓存
                val summary = stopTrackedProcesses(layout.resultsDir, emptyList(), ctx::info, owned = ctx::ownsProcess)
                reportStopOutcome(
                    ctx,
                    summary,
                    ports,
                    "占着端口的进程不在进程台账里（手工起的服务端，或早于台账的残留）",
                )
            }
        }
    }

    /** 场景钩子任务引用（供各场景路径接线）。 */
    private class ScenarioHookTasks(
        val before: TaskProvider<DefaultTask>?,
        val ready: TaskProvider<DefaultTask>?,
        val after: TaskProvider<DefaultTask>?,
    )

    /**
     * 注册场景的钩子任务（各形态共用）。
     *
     * - `before<Key>Scenario`：**不自行接线**——各场景路径按自己的前置任务接它（直连 / 经代理接 `prepare`，
     *   集群接其自身的集群任务）。此前这里硬接 `prepareE2e<Key>` 是错的：集群场景**不生成**该任务，
     *   导致集群场景声明 `beforeScenario` 时报 `Task with path 'prepareE2e…' not found`。
     * - `after<Key>Scenario`：不自动挂载，由各场景任务 `finalizedBy`（三路径都执行）
     *
     * `readyScenario` 不在任务层实现——它需要「节点已就绪」这一时刻，而该时刻只存在于集群任务的执行体内
     * （端口就绪门之后），故由集群任务在体内直接调用，此处不生成任务。
     */
    private fun registerScenarioHookTasks(
        project: Project,
        ctx: TaskExecutionContext,
        topology: Topology,
        scenario: ScenarioSpec,
    ): ScenarioHookTasks {
        // 钩子上下文的后端集合：集群用背的 backends，其余用单后端（与场景实际起服的节点一致）
        val backendNames = if (scenario.backendRefs.isNotEmpty()) {
            scenario.backendRefs
        } else {
            listOfNotNull(resolveScenarioBackend(topology, scenario).name)
        }
        val proxyName = scenario.via
        val hookCtx = hookContext(ctx, scenario.name, backendNames, proxyName, scenarioProcessLifetimeMs(scenario))

        val before = if (scenario.beforeHooks.isNotEmpty()) {
            registerTask(project, McTestkitTaskNames.beforeScenario(scenario.name)) { task ->
                task.group = TASK_GROUP
                task.description = "执行场景 ${scenario.name} 的场景前钩子（起外部依赖、等就绪）"
                task.doLast {
                    // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                    runBeforeHooks(ctx, scenario.beforeHooks, hookCtx)
                }
            }
        } else {
            null
        }

        val after = if (scenario.afterHooks.isNotEmpty()) {
            registerTask(project, McTestkitTaskNames.afterScenario(scenario.name), ownsRunOutput = false) { task ->
                task.group = TASK_GROUP
                task.description = "执行场景 ${scenario.name} 的场景后钩子（收尾外部依赖）"
                task.doLast {
                    // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                    runAfterHooks(ctx, scenario.afterHooks, hookCtx)
                }
            }
        } else {
            null
        }

        return ScenarioHookTasks(before = before, ready = null, after = after)
    }

    /**
     * 校验场景钩子与场景形态的兼容性（配置期，失败抛中文异常）。
     *
     * `beforeScenario` / `afterScenario` 在全部形态下都支持；`readyScenario` 需要「节点已就绪」这一明确时刻，
     * 目前仅**集群场景**提供，故在其他形态下声明会报错——不静默忽略。
     */
    private fun validateScenarioHooks(scenario: ScenarioSpec) {
        if (scenario.readyHooks.isEmpty()) return
        val isCluster = scenario.backendRefs.isNotEmpty() && scenario.stressSpec == null
        if (isCluster) return
        val shape = when {
            scenario.stressSpec != null -> "压测场景"
            scenario.backendRefs.isNotEmpty() -> "集群场景"
            scenario.via != null -> "经代理场景"
            else -> "直连后端场景"
        }
        throw GradleException(
            "mcTestkit 场景「${scenario.name}」是$shape，不支持 readyScenario 钩子：该钩子需要「全部节点已就绪」" +
                "这一明确时刻，目前仅集群场景（同时声明 backends 且经代理）提供。" +
                "请改用 beforeScenario（服务端启动前）或 afterScenario（场景结束后），" +
                "或把场景改造为集群形态。",
        )
    }

    /** 为单个场景注册其全部任务。 */
    private fun registerScenarioTasks(
        project: Project,
        ctx: TaskExecutionContext,
        topology: Topology,
        scenario: ScenarioSpec,
        mavenSources: MavenCoordinateSources,
        pluginUnderTestSource: FileCollection?,
        pluginSourceFiles: List<FileCollection> = emptyList(),
    ) {
        // 钩子与场景形态的兼容性在**配置期**校验：不支持的组合直接报错，不静默忽略
        // （静默忽略会让消费方以为初始化生效了，实际没跑，排查成本极高）。
        validateScenarioHooks(scenario)

        // 钩子任务在所有场景形态下统一注册（早于各路径的分发）：
        // 直连 / 经代理 / 集群 / 压测四条路径都要能声明 beforeScenario 与 afterScenario，
        // 故在此注册一次并向下传递任务引用，避免各路径各自注册造成命名冲突或漏挂。
        val hookTasks = registerScenarioHookTasks(project, ctx, topology, scenario)

        // 压测场景（声明 stress）走 N 服 × M bot 钉服编排（压测编排，ADR-0008）：不生成单后端 / 集群任务
        scenario.stressSpec?.let { stress ->
            val stressBackends = scenario.backendRefs.map { name ->
                topology.backends.first { it.name == name } // 已由 TopologyResolver 校验存在
            }
            val proxy = scenario.via?.let { via -> topology.proxies.first { it.name == via } } // 压测 via 可选
            // Velocity 单端口、无「N-listener 一端口对一后端」钉服能力（见 ADR-0010）：压测经 Velocity 配置期即报错，不静默
            if (proxy?.platform == ProxyPlatform.VELOCITY) {
                throw GradleException(
                    "mcTestkit 压测场景「${scenario.name}」不支持经 Velocity 代理：Velocity 是单端口代理，无法做" +
                        "「N-listener 一端口对一后端」钉服。请改用 Waterfall / BungeeCord 代理，或去掉 via 直连后端。",
                )
            }
            registerStressTask(project, ctx, scenario, stress, stressBackends, proxy, mavenSources, hookTasks)
            return
        }

        // 集群场景（声明 backends、无 stress）走多后端切换编排（集群编排，ADR-0008）：不生成单后端任务
        if (scenario.backendRefs.isNotEmpty()) {
            val clusterBackends = scenario.backendRefs.map { name ->
                topology.backends.first { it.name == name } // 已由 TopologyResolver 校验存在
            }
            val proxy = topology.proxies.first { it.name == scenario.via } // 集群必有 via 且已校验存在
            registerClusterTask(project, ctx, scenario, clusterBackends, proxy, mavenSources, hookTasks)
            // 集群没有单独的 prepare 任务。首次执行也要先生成每个后端需要注入的插件。
            project.tasks.named(McTestkitTaskNames.cluster(scenario.name)).configure {
                if (ctx.dependencies.pluginUnderTestSelfJar) dependsOn(project.tasks.matching { it.name == "jar" })
                pluginUnderTestSource?.let { dependsOn(it) }
                pluginSourceFiles.forEach { dependsOn(it) }
            }
            return
        }

        val backend = resolveScenarioBackend(topology, scenario)
        val viaProxy = scenario.via?.let { via -> topology.proxies.first { it.name == via } }
        val prepareName = McTestkitTaskNames.prepare(scenario.name)

        // prepare：先预检本任务涉及的后端资源，再准备后端运行目录。
        // 注：经代理任务的代理资源由其自身预检（动作闭包间不再共享预检结果——跨任务共享可变状态
        //   不兼容 Gradle 配置缓存，且代理资源缺失仍会在经代理任务执行期得到同样的中文报错）。
        // prepare 只注入插件、不起服务端，故只捕获依赖插件坐标（见 pluginsOnly 的说明）。
        val prepareSources = mavenSources.pluginsOnly()
        val prepare = registerTask(project, prepareName) { task ->
            task.group = TASK_GROUP
            task.description = "准备场景 ${scenario.name} 的运行目录（注入插件、写配置）"
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                val runtime = preflightRuntimeForTask(ctx, listOf(backend), mavenSources = prepareSources)
                ctx.clearResult(scenario.name)
                val backendRunDir = ctx.layout.backendRunDir(backend.name)
                prepareRunDirectory(
                    ctx,
                    backend,
                    backendRunDir,
                    runtime.backends.getValue(backend.name),
                    opNames = BotProcessPlanner.opUsernames(scenario.name, scenario.botSpecs),
                )
                if (viaProxy?.platform == ProxyPlatform.VELOCITY) {
                    BackendVelocityConfig.apply(backendRunDir, backend.version)
                }
            }
        }

        // e2e（直连后端）：prepare → 前台起后端（自停 waitFor）→ 读结果文件判定
        // bot 必须先于后端跑完连上，故先注册 launch（若有），再在 verify 注册块里 mustRunAfter，避免回头 configure。
        val hasBots = scenario.botSpecs.isNotEmpty()
        val runtime = BotRuntime.select(scenario, backend.version, project.gradle.startParameter.isOffline, viaProxy, listOf(backend))
        val native = runtime as? NativeRuntime
        // 钩子任务已在场景分发处统一注册（registerScenarioHookTasks），此处只接线
        val beforeHooks = hookTasks.before

        // 场景前钩子必须排在 prepare **之后**：钩子的契约语义是「运行目录准备完成之后、服务端启动之前」
        // （见 ScenarioSpec.beforeScenario 文档），而 prepare 的 cleanRunDirPreservingRuntimeCaches 会清掉
        // 运行目录里除运行库缓存外的全部内容——此前 before 钩子与 prepare 同为 launch/verify 的前置、
        // 两者之间没有任何序约束，并行执行或顺序颠倒都会让钩子写入的接入配置 / 外部插件 jar 被 prepare 抹掉
        // （beaconBroker 场景的 BeaconAgent 配置丢失即此病灶）。集群 / 压测没有独立 prepare 任务，
        // 它们的 before 钩子改在体内 prepare / stage 完成后调用（见 registerClusterTask / registerStressTask）。
        beforeHooks?.configure { dependsOn(prepare) }

        val hasDrivers = scenario.driverSpecs.isNotEmpty()
        // 分阶段：launchAfterReady=false 的随 launchDriver 在就绪前拉起；=true 的由 verify
        // 在后端端口就绪后体内拉起（LAN Host→Join 类先等上游信号再放下游的拓扑）。
        val hasPreReadyDrivers = scenario.driverSpecs.any { !it.launchAfterReady }
        val hasPostReadyDrivers = scenario.driverSpecs.any { it.launchAfterReady }

        // driver 车道：launch<Key>Driver 先起消费方进程（真客户端 / 外部驱动重试等服务端就绪），
        // verify 随后起服务端跑场景；收尾由 verify 的 finally 统一杀净（监管温和→强杀）。
        val launchDriver: TaskProvider<DefaultTask>? = if (hasPreReadyDrivers) {
            registerTask(project, McTestkitTaskNames.launchDriver(scenario.name)) { task ->
                task.group = TASK_GROUP
                task.description = "启动场景 ${scenario.name} 的进程驱动（driver 车道：声明多 driver 时起多个进程）"
                task.dependsOn(prepare)
                beforeHooks?.let { task.dependsOn(it) }
                task.doLast {
                    // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                    launchScenarioDrivers(
                        ctx,
                        scenario,
                        host = "127.0.0.1",
                        port = backend.port,
                        backendName = backend.name,
                        staged = false,
                    )
                }
            }
        } else {
            null
        }

        val launch: TaskProvider<DefaultTask>? = if (hasBots) {
            registerTask(project, McTestkitTaskNames.launchBot(scenario.name)) { task ->
                task.group = TASK_GROUP
                task.description = "启动场景 ${scenario.name} 的机器人控制端"
                task.dependsOn(prepare)
                if (runtime.requiresNpm) task.dependsOn(McTestkitTaskNames.NPM_INSTALL_BOT)
                beforeHooks?.let { task.dependsOn(it) }
                task.doLast {
                    // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                    runtime.launch(ctx, scenario, backend)
                }
            }
        } else {
            null
        }

        val verify = registerTask(project, McTestkitTaskNames.verify(scenario.name), preflightInBody = true) { task ->
            task.group = TASK_GROUP
            task.description = "运行场景 ${scenario.name}（直连后端），读结果判 PASS/FAIL"
            task.dependsOn(prepare)
            // 有 bot / driver 时 verify 须在对应 launch 之后（驱动先起跑，后端跑完才有结果）
            if (launch != null) {
                if (native == null) task.mustRunAfter(launch) else task.dependsOn(launch)
            }
            if (launchDriver != null) {
                task.mustRunAfter(launchDriver)
            }
            // 无 launch 任务承载「场景前」时序时，钩子改挂到 verify 之前
            if (launch == null && launchDriver == null) beforeHooks?.let { task.dependsOn(it) }
            // 场景后钩子**不挂 finalizedBy、改在体内 finally 配对执行**：同场景直连 + 经代理双入口同跑时，
            // 任务去重会让 finalizer 触发的 after 只跑一次，而 before 钩子在双入口各跑一次（本路径任务层 +
            // 经代理体内）——先起的外部依赖进程 pid 被后起者覆盖后漏收。体内按入口配对后起几次收几次
            // （详见集群路径同注）。收尾时机与原 finalizedBy 一致（判定结束、进程收尾之后）。
            // 收尾：回写持久运行库缓存（下次冷启动恢复用；失败路径同样执行）
            finalizeWithRuntimeCacheSync(task)
            // 钩子上下文：场景后钩子在体内调用时需要与任务层同一份上下文快照
            val directHookCtx = hookContext(
                ctx,
                scenario.name,
                listOf(backend.name),
                viaProxy?.name,
                scenarioProcessLifetimeMs(scenario),
            )
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                try {
                    // Velocity 经代理场景的直连入口在执行期即拒绝（不静默挂到结果超时）：
                    // prepare 已把后端写成 velocity modern-forwarding，直连玩家连接一律被
                    // 「This server requires you to connect with Velocity」拒收——bot / driver 永远连不上，
                    // 场景断言桩又在代理侧，后端不会写出结果文件，直连入口在该形态下**构造上无意义**，
                    // 跑下去只会空转整个结果超时（默认 600s）再报一个误导性的「后端未写结果」。
                    // Waterfall / BungeeCord 直连仍能握手（spigot.yml bungeecord 模式不拒直连），
                    // 后端自测型消费方可能故意用直连入口调试后端逻辑，故只拦截 Velocity 一族。
                    if (viaProxy?.platform == ProxyPlatform.VELOCITY) {
                        throw GradleException(
                            "mcTestkit 场景「${scenario.name}」声明了经 Velocity 代理（via = \"${viaProxy.name}\"），" +
                                "直连入口对本形态构造上无效：后端已被写成 velocity modern-forwarding，" +
                                "直连玩家连接一律被拒收，场景桩又在代理侧、后端不会写出结果文件。" +
                                "请改用经代理入口 ${McTestkitTaskNames.verifyVia(scenario.name, viaProxy.name)}" +
                                "（bot / driver 会连代理端口走完整转发链）。",
                        )
                    }
                    // 开跑前健康检查放进 try 块开头（替代 doFirst 拦截）：上一步前置钩子已起外部依赖，
                    // 若此刻因监管判失败而抛出，外层 finally 的场景后钩子仍能收尾那些依赖——
                    // 不放进 try 就会变成「前置起了资源、启动检查拦截、收尾钩子被整任务跳过」的泄漏。
                    ctx.checkRunHealthy()
                    runBackendForeground(
                        ctx,
                        backend,
                        scenario.name,
                        scenario.resultTimeoutSeconds,
                        mavenSources,
                        // 服务端侧录屏证据：场景有 driver 声明 recordEvidence 时桩 JVM 也拿到契约 env
                        // （桩内套件可读 McTestkitRecorder 走同一组 env，无头环境照降级不误判）
                        recordEnv = if (hasDrivers && scenario.driverSpecs.any { it.recordEvidence }) {
                            mapOf(
                                McTestkitEnv.RECORD to "1",
                                McTestkitEnv.RECORD_DIR to File(ctx.layout.resultsDir, "recordings").absolutePath,
                            )
                        } else {
                            emptyMap()
                        },
                        sharedMcbot = native?.sharedProcess == true,
                        onBackendReady = if (hasPostReadyDrivers || native != null) {
                            {
                                if (hasPostReadyDrivers) {
                                    ctx.info("后端端口已就绪，拉起 launchAfterReady 分阶段 driver")
                                    launchScenarioDrivers(
                                        ctx,
                                        scenario,
                                        host = "127.0.0.1",
                                        port = backend.port,
                                        backendName = backend.name,
                                        staged = true,
                                    )
                                }
                                native?.connect(ctx, backend.port, scenario.resultTimeoutSeconds, scenario.barriers)
                                Unit
                            }
                        } else {
                            null
                        },
                        commandSenders = BotProcessPlanner.commandSenders(scenario.name, scenario.botSpecs),
                    )
                    verifyScenarioResult(ctx, scenario.name)
                } finally {
                    try {
                        // 成功 / 失败都收尾全部 bot 与 driver（防残留；已自停为安全 no-op；杀不净由监管判不可信）
                        try {
                            if (hasBots) runtime.stop(ctx, scenario)
                        } finally {
                            if (hasDrivers) stopScenarioDrivers(ctx, scenario)
                        }
                    } finally {
                        // 场景后钩子与场景前钩子按入口配对（体内 finally，必执行）
                        runAfterHooks(ctx, scenario.afterHooks, directHookCtx)
                    }
                }
            }
        }

        // 自测模式（pluginUnderTest 未声明，默认注入本模块 jar 产物）：prepare / e2e 自动依赖 `jar`
        // 任务，保证测之前插件已打包。**不能依赖 taboolibMainTask**——它只是 `jar` 的 finalizer，
        // 单独调度不会带上 `jar`（CI 全新检出时 prepare 前置校验即失败）。
        // 经代理任务 dependsOn(prepareName) 传递获得同一依赖，无需重复接线。
        if (ctx.dependencies.pluginUnderTestSelfJar) {
            val jarTask = project.tasks.named("jar")
            // TaskProvider 无 dependsOn 方法；此处任务刚注册、仍在 afterEvaluate 内，get() 实现安全
            prepare.get().dependsOn(jarTask)
            verify.get().dependsOn(jarTask)
        }
        // 显式声明的产物来源（ADR-0025）同样自动接线：消费方只写配置，不写 dependsOn
        if (pluginUnderTestSource != null) {
            prepare.get().dependsOn(pluginUnderTestSource)
            verify.get().dependsOn(pluginUnderTestSource)
        }
        // 依赖插件的产物来源（ADR-0026）：同样自动接线，保证注入前它已构建完成
        pluginSourceFiles.forEach { prepare.get().dependsOn(it) }

        // 聚合入口 = 本场景声明的全部驱动 + 验证：bot 与 driver 同时声明时缺一方
        // 会让场景等不到结果（复核发现的真实缺口），两侧各自带上对方已声明的 launch。
        // 有 bot 的场景：一键「启动机器人（+ 已声明的进程驱动）+ 验证」
        if (launch != null) {
            registerTask(project, McTestkitTaskNames.withBot(scenario.name)) { task ->
                task.group = TASK_GROUP
                task.description = "一键运行场景 ${scenario.name}：启动机器人 + 验证"
                task.dependsOn(launch, verify)
                launchDriver?.let { task.dependsOn(it) }
            }
        }

        // 有 driver 的场景：一键「启动进程驱动（driver 车道）+ 验证」（全部 launchAfterReady 时无 launch 任务，直接挂 verify）
        if (hasDrivers) {
            registerTask(project, McTestkitTaskNames.withDriver(scenario.name)) { task ->
                task.group = TASK_GROUP
                task.description = "一键运行场景 ${scenario.name}：启动进程驱动（driver 车道）+ 验证"
                if (launchDriver != null) {
                    task.dependsOn(launchDriver, verify)
                } else {
                    task.dependsOn(verify)
                }
                launch?.let { task.dependsOn(it) }
            }
        }

        // 经代理的场景：e2e<Key>Via<Proxy>
        viaProxy?.let { proxy ->
            registerViaProxyTask(project, ctx, scenario, backend, proxy, mavenSources, hookTasks)
        }
    }

    /**
     * 把「回写持久运行库缓存」挂为 [task] 的收尾动作。
     *
     * 用 `finalizedBy` 而不是 `dependsOn`：回写是**收尾**动作，不能因为它失败而让场景判定失败
     * （缓存是优化，判定才是目的）。`finalizedBy` 在失败 / 中断路径同样执行，故一次失败运行
     * 拉到的运行库也能沉淀下来。
     *
     * **必须自动挂载**：早先只注册了 [McTestkitTaskNames.SYNC_RUNTIME_CACHE]、无人依赖，
     * 结果它从不运行——持久缓存从未被填充，恢复逻辑也就永远拿不到东西，整条缓存链静默失效。
     * 故凡会写出运行目录的终态任务（场景 / 经代理 / 集群 / 压测 / serve）都要接上。
     */
    private fun finalizeWithRuntimeCacheSync(task: Task) {
        task.finalizedBy(McTestkitTaskNames.SYNC_RUNTIME_CACHE)
    }

    /** 注册经代理任务：prepare → 起代理（后台）→ 起 bot（经代理端口、固定协议版本）→ 前台起后端 → 验证 → finalizedBy 停代理。 */
    private fun registerViaProxyTask(
        project: Project,
        ctx: TaskExecutionContext,
        scenario: ScenarioSpec,
        backend: ResolvedBackend,
        proxy: ResolvedProxy,
        mavenSources: MavenCoordinateSources,
        hookTasks: ScenarioHookTasks,
    ) {
        val layout = ctx.layout
        val native = BotRuntime.select(
            scenario,
            backend.version,
            project.gradle.startParameter.isOffline,
            proxy,
            listOf(backend),
        ) as? NativeRuntime
        val prepareName = McTestkitTaskNames.prepare(scenario.name)
        val proxyPidFile = layout.proxyPidFile(proxy.name)
        val isBungeeMode = proxy.platform != ProxyPlatform.VELOCITY

        // 停代理任务（收尾用，单独可调；经代理任务 finalizedBy 它，保证不残留占端口）
        // 多个经代理场景共用同名停代理任务，故先查是否已注册，未注册才注册（按代理名唯一）。
        val stopProxyName = "stopProxy" + proxy.name.replaceFirstChar { it.uppercaseChar() }
        if (stopProxyName !in project.tasks.names) {
            registerTask(project, stopProxyName, ownsRunOutput = false) { task ->
                task.group = TASK_GROUP
                task.description = "停止代理 ${proxy.name}（按 pid 文件与进程台账收尾）"
                task.doLast {
                    // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                    val summary =
                        stopTrackedProcesses(ctx.layout.resultsDir, listOf(proxyPidFile), ctx::info, owned = ctx::ownsProcess)
                    reportStopOutcome(
                        ctx,
                        summary,
                        listOf(proxy.port),
                        "上一轮残留代理进程仍占端口（pid 记录可能已随运行目录清理丢失）",
                    )
                }
            }
        }

        registerTask(project, McTestkitTaskNames.verifyVia(scenario.name, proxy.name), preflightInBody = true) { task ->
            task.group = TASK_GROUP
            task.description = "经代理 ${proxy.name} 运行场景 ${scenario.name}（bot 连代理 → 后端 → 判定）"
            task.dependsOn(prepareName)
            // 正常 / 失败 / 中断三路径都收尾停代理（finalizedBy）；任务体内再加 try/finally 双保险
            task.finalizedBy(stopProxyName)
            // 场景前钩子**不接任务层 dependsOn**——它若跑在任务层，其时代理运行目录尚未 stage，
            // 钩子写入代理 plugins/ 的接入配置 / 外部插件 jar 会被随后体内 stageProxyRuntime 的整目录重建抹掉
            // （beaconBroker 经代理形态 hook 必失效的病灶）。改在体内「代理目录 stage 完成后、起代理前」调用，
            // 与集群路径同一形态（见 ②'）。场景后钩子同样不挂 finalizedBy、改在体内 finally 配对执行：
            // 同场景直连 + 经代理双入口同跑时任务去重会让 finalizer 触发的 after 只跑一次，
            // 先起的外部依赖进程 pid 被后起者覆盖后漏收（起几次收几次的配对见集群路径同注）。
            // 收尾：回写持久运行库缓存（与场景后钩子同层，失败路径同样执行）
            finalizeWithRuntimeCacheSync(task)
            // 钩子上下文：场景前钩子在体内调用时需要与任务层同一份上下文快照
            val viaHookCtx = hookContext(
                ctx,
                scenario.name,
                listOf(backend.name),
                proxy.name,
                scenarioProcessLifetimeMs(scenario),
            )
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                var proxyProcess: Process? = null
                try {
                    // 开跑前健康检查放进 try 块开头（替代 doFirst 拦截，同直连路径注释）：
                    // 场景前钩子在本任务体内执行、若其起的进程让监管判失败，外层 finally 的
                    // 场景后钩子仍能收尾——不在 try 内就会变成收尾被整任务跳过的泄漏。
                    ctx.checkRunHealthy()
                    // 代理资源由本任务自足预检（与 prepare 不共享可变状态，兼容配置缓存）
                    val runtime = preflightRuntimeForTask(ctx, listOf(backend), listOf(proxy), mavenSources)
                    // ⓪ 端口预检：代理与后端端口被占即中文失败（见 requirePortsAvailable 的说明）
                    requirePortsAvailable(
                        listOf(
                            PortTarget(proxy.port, "代理 ${proxy.name}"),
                            PortTarget(backend.port, "后端 ${backend.name}"),
                        ),
                        stopTaskName = stopProxyName,
                    )
                    // ① 后端切到代理模式：BungeeCord 系走三件套，Velocity 走 modern forwarding 两件套（含共享 secret）
                    native?.launch(ctx, scenario, backend)
                    val backendRunDir = layout.backendRunDir(backend.name)
                    if (isBungeeMode) {
                        BackendBungeeCordConfig.apply(backendRunDir, backend.version)
                    } else {
                        BackendVelocityConfig.apply(backendRunDir, backend.version)
                    }
                    // ② 先只 stage 代理运行目录（清旧目录、铺框架配置、备平台模块），不起进程
                    val preStagedProxyVersion = stageSingleProxyRuntime(
                        ctx,
                        proxy,
                        backend,
                        runtime.proxies.getValue(proxy.name),
                        layout.proxyRunDir,
                        localOnly = native != null,
                    )
                    // ②' 场景前钩子：后端运行目录已由 prepare 备好、代理目录已 stage、全部进程未起——
                    //     钩子可安全向两端 plugins/ 写入（接入配置、外部插件 jar），不会被任何后续 stage 抹掉。
                    //     钩子失败即抛出：finalizedBy 的场景后钩子与停代理照常触发，收尾不被跳过。
                    runBeforeHooks(ctx, scenario.beforeHooks, viaHookCtx)
                    // ③ 后台起代理（写 pid 供收尾；目录已 stage，不再重建）
                    proxyProcess = startProxyBackground(
                        ctx,
                        proxy,
                        backend,
                        runtime.proxies.getValue(proxy.name),
                        scenario.name,
                        mavenSources,
                        preStagedVersion = preStagedProxyVersion,
                    )
                    // ④ 起全部 bot：经代理端口进服，协议版本固定为后端版本（环境契约；多 bot 各唯一名）
                    if (native == null) {
                        launchScenarioBots(
                            ctx,
                            scenario,
                            backendVersion = backend.version,
                            backendPort = proxy.port,
                            protocolVersion = ProxyProtocolVersion.forBackend(backend.version),
                        )
                    }
                    runBackendForeground(
                        ctx,
                        backend,
                        scenario.name,
                        scenario.resultTimeoutSeconds,
                        mavenSources,
                        sharedMcbot = native?.sharedProcess == true,
                        onBackendReady = native?.let { controller ->
                            {
                                awaitPortOpen(ctx, proxy.port, "代理 ${proxy.name}")
                                controller.connect(ctx, proxy.port, scenario.resultTimeoutSeconds, scenario.barriers)
                            }
                        },
                        commandSenders = BotProcessPlanner.commandSenders(scenario.name, scenario.botSpecs),
                    )
                    // ⑥ 只认结果文件判定
                    verifyScenarioResult(ctx, scenario.name)
                } finally {
                    try {
                        try {
                            if (native != null) native.stop(ctx, scenario) else if (scenario.botSpecs.isNotEmpty()) stopScenarioBots(ctx, scenario)
                        } finally {
                            proxyProcess?.let { stopProcessQuietly(ctx, it, proxyPidFile) }
                        }
                    } finally {
                        // 场景后钩子与场景前钩子按入口配对（体内 finally，必执行——进程收尾抛异常
                        // 也不跳过外部依赖收尾）
                        runAfterHooks(ctx, scenario.afterHooks, viaHookCtx)
                    }
                }
            }
        }
    }

    /**
     * 注册集群任务（集群编排，ADR-0008）：N 后端**全部后台**起 + 代理（单 listener + N server）+ 切换 bot →
     * 以结果文件为权威完成信号轮询 → 判定；正常/失败/中断三路径都 finalizedBy + try/finally 双保险收尾
     * 全部后端 + 代理，端口干净（高风险区）。
     */
    private fun registerClusterTask(
        project: Project,
        ctx: TaskExecutionContext,
        scenario: ScenarioSpec,
        clusterBackends: List<ResolvedBackend>,
        proxy: ResolvedProxy,
        mavenSources: MavenCoordinateSources,
        hookTasks: ScenarioHookTasks,
    ) {
        val layout = ctx.layout
        val native = BotRuntime.select(
            scenario,
            clusterBackends.first().version,
            project.gradle.startParameter.isOffline,
            proxy,
            clusterBackends,
        ) as? NativeRuntime
        val stopName = McTestkitTaskNames.stopCluster(scenario.name)
        // 全部 bot 的 key（多 bot 各一支）：停任务据此停掉本次构建起的 bot，之前的构建留下的按进程台账收尾
        val botKeys = native?.let { listOf(it.processKey) }
            ?: BotProcessPlanner.expand(scenario.name, scenario.botSpecs).map { it.key }

        // 停集群任务：收尾全部后端 + 代理 + 全部 bot（单独可调；集群任务 finalizedBy 它）
        registerTask(project, stopName, ownsRunOutput = false) { task ->
            task.group = TASK_GROUP
            task.description = "停止集群场景 ${scenario.name} 的全部后端、代理与机器人（按进程监管、pid 文件与进程台账收尾）"
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容配置缓存
                stopOwnedBots(ctx, botKeys)
                val summary = stopTrackedProcesses(
                    layout.resultsDir,
                    clusterBackends.map { layout.clusterBackendPidFile(it.name) } + layout.proxyPidFile(proxy.name),
                    ctx::info,
                    owned = ctx::ownsProcess,
                )
                reportStopOutcome(
                    ctx,
                    summary,
                    clusterBackends.map { it.port } + proxy.port,
                    "上一轮残留进程仍占端口" +
                        "（多为前一次构建被强杀、pid 记录已随运行目录清理丢失）",
                )
            }
        }

        registerTask(project, McTestkitTaskNames.cluster(scenario.name), preflightInBody = true) { task ->
            task.group = TASK_GROUP
            task.description =
                "集群运行场景 ${scenario.name}：${clusterBackends.size} 后端 + 代理 ${proxy.name}（bot /server 切换）→ 判定"
            if (native == null && scenario.botSpecs.isNotEmpty()) {
                task.dependsOn(McTestkitTaskNames.NPM_INSTALL_BOT)
            }
            // 正常 / 失败 / 中断三路径都收尾（finalizedBy）；任务体内再 try/finally 双保险
            task.finalizedBy(stopName)
            // 场景后钩子**不挂 finalizedBy、改在体内 finally 配对执行**：Gradle 任务一次构建只执行一次，
            // 若同场景多入口（直连 + 经代理）都靠 finalizer 触发同一个 after 任务，任务去重会使收尾只跑
            // 一次——而场景前钩子已改体内按入口各跑一次（起外部依赖进程），前后失配导致先起的那份进程
            // 的 pid 被后起者覆盖、永远漏收。体内按入口配对后，起几次就收几次，pid 覆盖前已被收尾。
            // 收尾：回写持久运行库缓存（与集群收尾同层，失败路径同样执行）
            finalizeWithRuntimeCacheSync(task)
            // 就绪后钩子由体内调用承载；场景前钩子在集群体内执行（见 ① 与 ①'）：
            // 集群没有独立 prepare 任务——每后端 prepare 都在本任务体内进行，若 before 仍挂
            // dependsOn 则钩子的运行目录写入会被随后的 prepare 抹掉（接入配置、外部插件 jar 丢失）。
            // 故集群路径不接 before<Key>Scenario 依赖、改在体内「全部 prepare 后、全部起服前」调用。
            val clusterHookCtx = hookContext(
                ctx,
                scenario.name,
                clusterBackends.map { it.name },
                proxy.name,
                scenarioProcessLifetimeMs(scenario),
            )
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                val backendProcesses = LinkedHashMap<String, Process>()
                var proxyProcess: Process? = null
                val botProcesses = mutableListOf<BotProcessHandle>()
                try {
                    // 开跑前健康检查放进 try 块开头（替代 doFirst 拦截，同直连路径注释）
                    ctx.checkRunHealthy()
                    native?.launch(ctx, scenario, clusterBackends.first())
                    val runtime = preflightRuntimeForTask(ctx, clusterBackends, listOf(proxy), mavenSources)
                    layout.resultsDir.mkdirs()
                    val resultFile = File(layout.resultsDir, McTestkitResultFile.fileName(scenario.name))
                    // 清上轮结果，避免误判：删不掉即抛（丢弃返回值会静默放过旧 PASS，见 deleteStaleResult）
                    ctx.clearResult(scenario.name)
                    val independent = if (scenario.requireAllBackends || scenario.expectedExit != null) {
                        ClusterResults(layout.resultsDir, scenario.name, clusterBackends.map { it.name }).also { it.prepare(scenario.expectedExit) }
                    } else {
                        null
                    }

                    // ⓪ 端口预检：任一后端 / 代理端口被占即中文失败，避免「就绪门被上一轮残留进程误判为已就绪
                    //    → 新进程 bind 失败」白等一轮（进程生命周期与收尾 高风险区）
                    requirePortsAvailable(
                        clusterBackends.map { PortTarget(it.port, "集群后端 ${it.name}") } +
                            PortTarget(proxy.port, "集群代理 ${proxy.name}"),
                        stopTaskName = stopName,
                    )
                    // ① 每后端独立运行目录 prepare + BungeeCord 模式（先全部备好，不起服）
                    clusterBackends.forEach { backend ->
                        val runDir = layout.clusterBackendRunDir(backend.name)
                        prepareRunDirectory(
                            ctx,
                            backend,
                            runDir,
                            runtime.backends.getValue(backend.name),
                            opNames = BotProcessPlanner.opUsernames(scenario.name, scenario.botSpecs),
                        )
                        if (proxy.platform == ProxyPlatform.VELOCITY) {
                            BackendVelocityConfig.apply(runDir, backend.version)
                        } else {
                            BackendBungeeCordConfig.apply(runDir, backend.version)
                        }
                    }
                    // ①'' 代理运行目录也要先 stage 好：stageProxyRuntime 会整目录重建，
                    //     钩子写入须在 stage 之后，否则注入的接入配置/外部插件 jar 被抹掉。
                    val preStagedProxyVersion = stageClusterProxyRuntime(
                        ctx,
                        proxy,
                        clusterBackends,
                        runtime.proxies.getValue(proxy.name),
                        layout.proxyRunDir,
                        localOnly = native != null || independent != null,
                    )
                    // ①' 场景前钩子：后端与代理运行目录已备、全部进程未起——钩子可安全向
                    //     plugins/ 等目录写入（外部依赖进程、接入配置、外部插件 jar）。
                    runBeforeHooks(ctx, scenario.beforeHooks, clusterHookCtx)

                    // ② 逐后端后台起（共享场景名，按需分配独立结果）；同版本缓存接力移到起动段
                    val sameVersionPredecessors = sameVersionStartupPredecessors(
                        clusterBackends.map { backend -> backend.name to backend.runtimeIdentity() },
                    )
                    clusterBackends.forEach { backend ->
                        sameVersionPredecessors[backend.name]?.let { predecessor ->
                            val prior = clusterBackends.first { candidate -> candidate.name == predecessor }
                            awaitPortOpen(ctx, prior.port, "同版本集群后端 ${prior.name}")
                            copyRuntimeCaches(
                                layout.clusterBackendRunDir(prior.name),
                                layout.clusterBackendRunDir(backend.name),
                            )
                        }
                        val runDir = layout.clusterBackendRunDir(backend.name)
                        backendProcesses[backend.name] =
                            startBackendBackground(
                                ctx,
                                backend,
                                runDir,
                                scenario.name,
                                independent?.file(backend.name) ?: resultFile,
                                mavenSources,
                                commandSenders = BotProcessPlanner.commandSenders(scenario.name, scenario.botSpecs),
                            )
                    }
                    // ② 后台起集群代理（单 listener + N 具名 server；目录已在 ①'' stage，不再重建）
                    proxyProcess = startClusterProxyBackground(
                        ctx,
                        proxy,
                        clusterBackends,
                        runtime.proxies.getValue(proxy.name),
                        scenario.name,
                        resultFile.takeIf { independent == null },
                        mavenSources,
                        preStagedVersion = preStagedProxyVersion,
                    )
                    // ②' 确定性就绪门：等全部后端 + 代理端口可连再起 bot（不靠 bot 盲重试赛慢启动，慢 CI 上稳）
                    clusterBackends.forEach { awaitPortOpen(ctx, it.port, "集群后端 ${it.name}") }
                    awaitPortOpen(ctx, proxy.port, "集群代理 ${proxy.name}", process = proxyProcess)
                    independent?.awaitReady(PORT_READINESS_TIMEOUT_SECONDS) {
                        ctx.checkRunHealthy()
                        check(proxyProcess.isAlive) { "集群代理在后端就绪前已退出" }
                        backendProcesses.forEach { (name, process) ->
                            check(process.isAlive) { "集群后端 $name 在就绪前已退出" }
                        }
                    }
                    // ②'' 节点就绪后钩子：服务端已可连，此时做依赖服务端的初始化
                    //      （注册审批、造数、下发配置）——必须先于 bot 启动，否则 bot 会被未审批的鉴权拒绝
                    runReadyHooks(ctx, scenario.readyHooks, clusterHookCtx)
                    val expectedExit = scenario.expectedExit?.let { expected ->
                        ClusterExit(checkNotNull(independent), expected, backendProcesses.getValue(expected.backend))
                    }
                    withClusterExit(expectedExit) {
                        // ③ 起全部 bot：经代理端口，CLUSTER_BACKENDS 下发 /server 切换目标（每个 bot 都能切），
                        //    协议版本固定为后端版本；多 bot 各唯一 username、同质复制下发 BOT_INDEX（单场景多 bot）
                        if (native != null) {
                            native.connect(ctx, proxy.port, scenario.resultTimeoutSeconds, scenario.barriers, expectedExit)
                        } else {
                            botProcesses += launchScenarioBots(
                                ctx,
                                scenario,
                                backendVersion = clusterBackends.first().version,
                                backendPort = proxy.port,
                                protocolVersion = ProxyProtocolVersion.forBackend(clusterBackends.first().version),
                                sharedExtraEnv = mapOf(
                                    McTestkitEnv.CLUSTER_BACKENDS to clusterBackends.joinToString(",") { it.name },
                                ),
                            )
                        }
                        if (independent != null) {
                            independent.await(scenario.resultTimeoutSeconds, expectedExit) {
                                ctx.checkRunHealthy()
                                if (expectedExit != null) {
                                    check(proxyProcess.isAlive) { "接管期间代理意外退出" }
                                    val survivor = clusterBackends.last().name
                                    val target = backendProcesses.getValue(survivor)
                                    check(target.isAlive || (target.exitValue() == 0 && independent.file(survivor).isFile)) {
                                        "存活服 $survivor 意外退出或缺少判定"
                                    }
                                }
                            }
                            ctx.info("集群场景 ${scenario.name} 的后端判定通过")
                        } else {
                            awaitClusterResult(ctx, resultFile, scenario.name, scenario.resultTimeoutSeconds)
                            verifyScenarioResult(ctx, scenario.name)
                        }
                    }
                } finally {
                    try {
                        // 双保险收尾：全部 bot（自停兜底）+ 后端 + 代理（即便 finalizedBy 未触发）
                        try {
                            native?.stop(ctx, scenario)
                            botProcesses.forEach { destroyBotQuietly(ctx, it) }
                        } finally {
                            backendProcesses.forEach { (name, proc) ->
                                stopProcessQuietly(ctx, proc, layout.clusterBackendPidFile(name))
                            }
                            proxyProcess?.let { stopProcessQuietly(ctx, it, layout.proxyPidFile(proxy.name)) }
                        }
                        // 收尾之后统一判：输出越限 ⇒ 本次执行不可信，即便结果文件写的是 PASS。
                        ctx.checkRunHealthy()
                    } finally {
                        // 场景后钩子与场景前钩子按入口配对（体内 finally，必执行——进程收尾 / 健康判定
                        // 抛异常也不跳过外部依赖收尾；after 语义本就是服务端进程死后再收外部依赖，
                        // 与此前 finalizedBy 的时机一致）
                        runAfterHooks(ctx, scenario.afterHooks, clusterHookCtx)
                    }
                }
            }
        }
    }

    /**
     * 注册常驻批量任务（常驻批量复用）：后端一次起停 + 桩常驻复位，逐成员场景连续判定。
     *
     * 形态与集群任务同构（集群编排，ADR-0008）：单任务体内全编排 + `finalizedBy` 停任务 +
     * try/finally 双保险收尾。为什么不能拆成 prepare/launch/verify 串联任务——常驻服务端是
     * **跨场景的连续状态**：进程句柄、ProcessTracker、逐场景的 bot 进程都是执行期对象，无法跨
     * Gradle 任务传递（任务间只经文件系统交换，而进程不是文件）。拆任务等于强迫「起服任务」与
     * 「验证任务」之间用 pid 文件重建追踪——正是 ADR-0004 已在集群 / 压测上放弃的形态。
     *
     * 配置期校验 V1-V10（失败抛中文 [GradleException]，与 [validateScenarioHooks] 同层同风格）：
     * 把批量不支持的形态在配置期拦下，不静默放到执行期才炸。
     */
    private fun registerBatchTask(
        project: Project,
        ctx: TaskExecutionContext,
        topology: Topology,
        batch: top.wcpe.mc.testkit.dsl.BatchSpec,
        extension: McTestkitExtension,
        mavenSources: MavenCoordinateSources,
        pluginUnderTestSource: FileCollection?,
        pluginSourceFiles: List<FileCollection>,
    ) {
        // ── B0 配置期校验（V1-V10）+ 成员解析 ──
        val members = resolveBatchMembers(batch, extension, topology)
        val backend = members.map { resolveScenarioBackend(topology, it) }.distinct().singleOrNull()
            ?: throw GradleException(
                "mcTestkit 常驻批量「${batch.name}」的成员必须解析到同一个后端（常驻批量共享一次起停）；实际解析到：" +
                    members.joinToString(", ") { "${it.name}→${resolveScenarioBackend(topology, it).name}" } +
                    "。跨后端批量语义未定义——每个后端有独立的运行目录与端口，「共享一次起停」的前提是同一个服务端进程。",
            )

        // ── B1 停任务（照抄集群停任务的形状；pid 文件按后端命名复用 clusterBackendPidFile，无需新增 RunLayout 方法）──
        val stopName = McTestkitTaskNames.stopBatch(batch.name)
        // 全部成员场景的全部 bot key：停任务据此停掉本次构建起的 bot，之前的构建留下的按进程台账收尾
        val botKeysByMember = members.associate {
            it.name to BotProcessPlanner.expand(it.name, it.botSpecs).map { p -> p.key }
        }
        registerTask(project, stopName, ownsRunOutput = false) { task ->
            task.group = TASK_GROUP
            task.description = "停止常驻批量「${batch.name}」的后端与机器人（按进程监管、pid 文件与进程台账收尾）"
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容配置缓存
                botKeysByMember.values.flatten().let { stopOwnedBots(ctx, it) }
                val summary = stopTrackedProcesses(
                    ctx.layout.resultsDir,
                    listOf(ctx.layout.clusterBackendPidFile(backend.name)),
                    ctx::info,
                    owned = ctx::ownsProcess,
                )
                reportStopOutcome(
                    ctx,
                    summary,
                    listOf(backend.port),
                    "上一轮常驻批量残留进程仍占端口" +
                        "（多为前一次构建被强杀、pid 记录已随运行目录清理丢失）",
                )
            }
        }

        // ── B2 主任务 ──
        registerTask(project, McTestkitTaskNames.batch(batch.name), preflightInBody = true) { task ->
            task.group = TASK_GROUP
            task.description = "常驻批量运行「${batch.name}」：后端 ${backend.name} 一次起停连续判定 ${members.size} 个场景"
            task.dependsOn(McTestkitTaskNames.NPM_INSTALL_BOT)
            // 正常 / 失败 / 中断三路径都收尾（finalizedBy）；任务体内再 try/finally 双保险
            task.finalizedBy(stopName)
            // 收尾：回写持久运行库缓存（与集群收尾同层，失败路径同样执行）
            finalizeWithRuntimeCacheSync(task)
            // selfJar / 显式产物来源自动接线（与直连场景同款）：消费方只写配置，不写 dependsOn
            if (ctx.dependencies.pluginUnderTestSelfJar) task.dependsOn(project.tasks.named("jar"))
            pluginUnderTestSource?.let { task.dependsOn(it) }
            pluginSourceFiles.forEach { task.dependsOn(it) }

            // 批量级钩子并集（去重保持声明序）：before 配对 after，生命周期随「一次起停」而非逐场景。
            // 关键决策——before/after 是**批量级（一次）而非逐场景级（N 次）**：
            // beforeScenario/afterScenario 的语义是「服务端启动前起外部依赖 / 场景后收尾外部依赖」，
            // 批量里「服务端启动 / 停止」只发生一次，时序天然映射为批量级；起几次收几次的配对红线
            // （ADR-0031）因此成立。逐场景的隔离清场是**另一种东西**（不碰外部进程生命周期，清的是
            // 服务端内状态），由 betweenScenarios 承接——绝不能让成员各带的 afterScenario 在循环里
            // 跑 N 次，那会把第一批场景后就收掉后面场景还要用的外部依赖。
            val beforeHooksUnion = members.flatMap { it.beforeHooks }.distinct()
            val afterHooksUnion = members.flatMap { it.afterHooks }.distinct()
            // 批量监管寿命：Σ每成员 resultTimeout + 每成员 rearmSettle + 宽限，封顶 MAX_LIFETIME_MS。
            // 批量比单场景活得久，直接复用单场景 lifetime 会被监管误判 TIMEOUT。
            val batchLifetimeMs = batchLifetimeMs(batch, members)
            val batchHookCtx = hookContext(ctx, batch.name, listOf(backend.name), null, batchLifetimeMs)

            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容配置缓存
                runBatchForever(ctx, batch, members, backend, mavenSources, beforeHooksUnion, afterHooksUnion, batchHookCtx)
            }
        }
    }

    /**
     * 解析常驻批量的成员场景并做配置期校验 V1-V10（失败抛中文 [GradleException]）。
     *
     * 抽出独立方法只为让 [registerBatchTask] 的骨架可读；校验规则逐条注释（见下），
     * 与直连场景的「拓扑 + 钩子校验」同层——配置期拦下不支持的形态，不静默放到执行期。
     *
     * @return 按声明顺序解析出的成员场景（保证全部存在、直连单后端、同后端、各有 bot）。
     */
    private fun resolveBatchMembers(
        batch: top.wcpe.mc.testkit.dsl.BatchSpec,
        extension: McTestkitExtension,
        topology: Topology,
    ): List<ScenarioSpec> {
        val members = batch.scenarioRefs.map { ref ->
            // V1：成员名必须存在于 declaredScenarios——引用悬空否则到执行期才炸
            extension.declaredScenarios.firstOrNull { it.name == ref }
                ?: throw GradleException(
                    "mcTestkit 常驻批量「${batch.name}」引用的场景「$ref」不存在。已声明：" +
                        extension.declaredScenarios.joinToString(", ").ifEmpty { "(无)" },
                )
        }
        // V6：成员间不得重复引用同一场景——重复跑同一场景会复用同一结果文件名，组内自撞
        val duplicate = members.groupingBy { it.name }.eachCount().entries.firstOrNull { it.value > 1 }
        if (duplicate != null) {
            throw GradleException(
                "mcTestkit 常驻批量「${batch.name}」重复引用了场景「${duplicate.key}」；" +
                    "同一场景的结果文件名相同，组内重复会互相覆盖判定。请去掉重复引用。",
            )
        }
        members.forEach { scenario ->
            // V5：成员场景名不得含空白字符——rearm 命令在首个空白处切分（PersistentBatchRearm.parse），
            //     含空格的场景名会切错（场景 id 与结果文件路径错位）
            if (scenario.name.any { it.isWhitespace() }) {
                throw GradleException(
                    "mcTestkit 常驻批量「${batch.name}」的成员场景「${scenario.name}」名字含空白字符；" +
                        "rearm 命令在首个空白处切分参数，含空格的场景名会把场景 id 与结果文件路径切错。请改用无空白的场景名。",
                )
            }
            // V2：成员必须是直连单后端形态（via == null、backendRefs 为空、stressSpec == null）——
            //     最小链路只做单后端直连；经代理 / 集群 / 压测各有独立编排，混入批量语义未定义
            if (scenario.via != null || scenario.backendRefs.isNotEmpty() || scenario.stressSpec != null) {
                throw GradleException(
                    "mcTestkit 常驻批量「${batch.name}」的成员场景「${scenario.name}」不是直连单后端形态" +
                        "（via=${scenario.via}、backends=${scenario.backendRefs}、stress=${scenario.stressSpec != null}）；" +
                        "常驻批量 v1 只支持直连单后端场景，经代理 / 集群 / 压测场景的批量语义未定义。",
                )
            }
            // V4：每个成员至少声明一个 bot——rearm 只能由 bot 发；无 bot 场景在批量里无法推进
            //     （驱动 / 触发都依赖 bot）。无 bot 批量支持是后续项
            require(scenario.botSpecs.none { it.nativeBot != null }) { "常驻批量暂不支持 mcbot，请使用直连场景" }
            if (scenario.botSpecs.isEmpty()) {
                throw GradleException(
                    "mcTestkit 常驻批量「${batch.name}」的成员场景「${scenario.name}」没有声明任何 bot；" +
                        "rearm 只能由 bot 发出，无 bot 场景在批量里无法推进。请为该场景声明至少一个 bot。",
                )
            }
            // V7：v1 拒绝成员含 driverSpecs——driver 逐场景生命周期接入批量未设计，先配置期拦下不静默
            if (scenario.driverSpecs.isNotEmpty()) {
                throw GradleException(
                    "mcTestkit 常驻批量「${batch.name}」的成员场景「${scenario.name}」声明了 driver；" +
                        "driver 逐场景生命周期接入批量未设计（后续项），v1 不支持。请去掉该场景的 driver 声明或移出批量。",
                )
            }
            // V8：成员的 readyScenario 钩子声明拒绝——批量没有「全部节点就绪」时刻的每场景版本；
            //     before/after 照常用（批量级）
            if (scenario.readyHooks.isNotEmpty()) {
                throw GradleException(
                    "mcTestkit 常驻批量「${batch.name}」的成员场景「${scenario.name}」声明了 readyScenario 钩子；" +
                        "常驻批量没有「全部节点就绪」这一每场景时刻（批量级就绪可后续加）。请改用 beforeScenario / afterScenario。",
                )
            }
            // V9：成员场景的 bot.action（若显式声明）必须等于场景名——批量模式下消费方驱动里等 READY
            //     用的是 rearm 后的 scenarioId（= 场景名），若 action 与场景名不同，READY 匹配会错位
            scenario.botSpecs.forEach { bot ->
                val action = bot.action
                if (action != null && action != scenario.name) {
                    throw GradleException(
                        "mcTestkit 常驻批量「${batch.name}」的成员场景「${scenario.name}」的 bot 显式声明了" +
                            "action「$action」（≠ 场景名）；批量模式下 READY  handshake 用的是场景名，action 错位会让 bot 等不到就绪信号。" +
                            "v1 硬约束 action 须等于场景名（后续可放宽为显式映射）。",
                    )
                }
            }
        }
        // V10：后端版本须支持 bot（批量必有 bot，无 bot 的批量没有意义）——
        //      launchBots 在版本过低时只告警跳过，批量则会全部超时；配置期直接报错不放到执行期
        val backend = members.map { resolveScenarioBackend(topology, it) }.distinct().singleOrNull()
        if (backend != null && !MinecraftVersionGroup.isBotSupported(backend.version)) {
            throw GradleException(
                "mcTestkit 常驻批量「${batch.name}」的后端 ${backend.name} 版本 ${backend.version} 不支持 bot E2E；" +
                    "常驻批量必有 bot（rearm 只能由 bot 发），版本过低会让全部场景超时。请选用 1.8 及以上版本。",
            )
        }
        return members
    }

    /** 后台起一个集群后端（不等自停，pid 落结果目录供收尾）；同 SCENARIO / RESULT_FILE 交接 env。 */
    private fun startBackendBackground(
        ctx: TaskExecutionContext,
        backend: ResolvedBackend,
        runDir: File,
        scenario: String,
        resultFile: File,
        sources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
        commandSenders: List<String> = emptyList(),
    ): Process {
        val layout = ctx.layout
        val jar = resolveBackendJar(ctx, backend, sources)
        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = runDir,
            key = backend.name,
            jvmArgs = backendJvmArgs(ctx, backend),
            serverArgs = backendServerArgs(backend.version),
            environment = mergeNodeEnvironment(
                backend.environment,
                mapOf(
                    McTestkitEnv.SCENARIO to scenario,
                    McTestkitEnv.RESULT_FILE to resultFile.absolutePath,
                    McTestkitEnv.BACKEND_NAME to backend.name,
                ) + ctx.commandChannelEnv(commandSenders),
            ),
            javaPath = resolveBackendJava(ctx, backend),
            logger = { ctx.info(it) },
        )
        recordProcessedPid(
            ctx,
            layout.clusterBackendPidFile(backend.name),
            "$LEDGER_KEY_BACKEND/${backend.name}",
            process,
            backend.port,
        )
        // 启动即建真 JVM 追踪（包装还活着时快照子孙），供就绪门 / 收尾穿透包装层判活与收尾
        trackServerProcess(process, backend.name)
        ctx.info("已后台启动集群后端 ${backend.name} pid=${process.pid()} 端口=${backend.port}")
        return process
    }

    /** 后台起集群代理（单 listener + N 具名 server，供 bot /server 切换）。 */
    private fun startClusterProxyBackground(
        ctx: TaskExecutionContext,
        proxy: ResolvedProxy,
        clusterBackends: List<ResolvedBackend>,
        resources: ProxyRuntimeResources,
        scenario: String? = null,
        resultFile: File? = null,
        sources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
        pty: Boolean = false,
        preStagedVersion: String? = null,
    ): Process {
        val layout = ctx.layout
        val proxyRunDir = layout.proxyRunDir
        val requestedVersion = preStagedVersion
            ?: stageClusterProxyRuntime(ctx, proxy, clusterBackends, resources, proxyRunDir)
        val jar = resolveNodeJar(ctx, proxy.platform.name.lowercase(), requestedVersion, proxy.mavenServer, sources)
        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = proxyRunDir,
            key = proxy.name,
            jvmArgs = proxyJvmArgs(ctx, proxy),
            environment = mergeNodeEnvironment(
                proxy.environment,
                if (scenario != null && resultFile != null) {
                    mapOf(
                        McTestkitEnv.SCENARIO to scenario,
                        McTestkitEnv.RESULT_FILE to resultFile.absolutePath,
                    )
                } else {
                    emptyMap()
                },
            ),
            javaPath = resolveProxyJava(ctx, proxy),
            logger = { ctx.info(it) },
            pty = pty,
        )
        recordProcessedPid(ctx, layout.proxyPidFile(proxy.name), "$LEDGER_KEY_PROXY/${proxy.name}", process, proxy.port)
        // 启动即建真 JVM 追踪（PTY 形态下代理是分配器的子进程，包装退出≠代理退出）
        trackServerProcess(process, proxy.name)
        ctx.info(
            "已启动集群代理 ${proxy.name} pid=${process.pid()} 监听端口=${proxy.port}" +
                "（servers: ${clusterBackends.joinToString(",") { it.name }}）",
        )
        return process
    }

    /**
     * 只做集群代理运行目录的 stage（清旧目录、铺框架配置、备平台模块），不起进程——
     * 返回代理实际使用版本。集群任务把它与进程起动拆开，以便在「目录已铺好、进程未起」
     * 的窗口跑场景前钩子（钩子可安全向 plugins/ 写入接入配置与外部插件 jar，
     * 不会被 stageProxyRuntime 的目录重建抹掉）。
     */
    private fun stageClusterProxyRuntime(
        ctx: TaskExecutionContext,
        proxy: ResolvedProxy,
        clusterBackends: List<ResolvedBackend>,
        resources: ProxyRuntimeResources,
        proxyRunDir: File,
        localOnly: Boolean = false,
    ): String {
        val requestedVersion = proxyDownloadVersion(proxy, clusterBackends.first().version)
        stageProxyRuntime(
            proxyRunDir,
            resources,
            writeFrameworkConfiguration = {
                writeClusterProxyConfiguration(ctx, proxyRunDir, proxy, clusterBackends, localOnly)
            },
            preparePlatformRuntime = {
                provisionWaterfallModulesIfNeeded(ctx, proxy.platform, requestedVersion, proxyRunDir)
            },
            logger = { ctx.info(it) },
        )
        return requestedVersion
    }

    /**
     * 确定性就绪门：轮询等某端口可 TCP 连接再返回（Paper 在启动末尾才绑监听端口，端口可连≈服务端就绪、桩已起）。
     *
     * 用于在起 bot **之前**确认后端 / 代理真正接受连接，避免 bot 在进程尚未就绪时盲目重试去赛启动——慢 CI
     * （多服顺序起服、CPU 紧张）上靠拉长超时碰运气不稳，靠就绪门则确定性等到位再连。端口迟迟不开则报错收尾。
     */
    /**
     * 执行「节点就绪后」钩子链：服务端 / 代理端口已可连、机器人尚未启动。
     *
     * 与 [runBeforeHooks] 同样是「失败即抛出」（场景判失败），区别只在时序。
     */
    private fun runReadyHooks(ctx: TaskExecutionContext, hooks: List<ScenarioHook>, hookCtx: HookContext) {
        if (hooks.isEmpty()) return
        // 钩子的 stdout 也是无界落盘面：与 bot 共享同一个 run 预算。
        hookCtx.attachOutputBudget(ctx.outputBudget())
        ctx.info("执行节点就绪后钩子（${hooks.size} 条）")
        hooks.forEach { it.run(hookCtx) }
    }

    /**
     * 构造场景钩子的执行上下文（保存可序列化快照：目录 + 场景名，不含 Gradle 对象）。
     *
     * 后端目录只放「本场景实际涉及的」后端，避免钩子误引用未起服的后端目录。
     */
    private fun hookContext(
        ctx: TaskExecutionContext,
        scenario: String,
        backendNames: List<String>,
        proxyName: String?,
        processLifetimeMs: Long?,
    ): HookContext {
        val layout = ctx.layout
        val dirs = backendNames.associateWith { layout.clusterBackendRunDir(it) }
        val proxyDir = proxyName?.let { layout.proxyRunDir }
        return HookContext(
            scenarioName = scenario,
            resultsDir = layout.resultsDir,
            backendRunDirs = dirs,
            proxyRunDir = proxyDir,
            processLifetimeMs = processLifetimeMs,
            log = { ctx.info(it) },
        )
    }

    /**
     * 执行「场景前」钩子链。
     *
     * 某条钩子失败即抛出——这样场景判失败，且编排侧的 `finally` / `finalizedBy` 会照常触发
     * [runAfterHooks]，保证已起的外部进程仍被收尾（收尾不被失败路径跳过）。
     */
    private fun runBeforeHooks(ctx: TaskExecutionContext, hooks: List<ScenarioHook>, hookCtx: HookContext) {
        if (hooks.isEmpty()) return
        // 钩子的 stdout 也是无界落盘面：与 bot 共享同一个 run 预算。
        hookCtx.attachOutputBudget(ctx.outputBudget())
        ctx.info("执行场景前钩子（${hooks.size} 条）")
        hooks.forEach { it.run(hookCtx) }
    }

    /**
     * 执行「场景后」钩子链（收尾语义）。
     *
     * **不在失败时短路**：某条收尾钩子抛异常记 warn 并继续执行后续钩子，最后让本次构建失败——收尾的异常
     * 不得阻断其余资源的清理；失败原因只保留第一个，不会盖住场景本身的判定失败。
     *
     * 收尾不接手结果目录（[TaskExecutionContext.runBudget]），本次构建已判失败时钩子进程照样能起。
     */
    private fun runAfterHooks(ctx: TaskExecutionContext, hooks: List<ScenarioHook>, hookCtx: HookContext) {
        if (hooks.isEmpty()) return
        val budget = ctx.runBudget()
        hookCtx.attachOutputBudget(budget, cleanup = true)
        ctx.info("执行场景后钩子（${hooks.size} 条）")
        hooks.forEach { hook ->
            try {
                hook.run(hookCtx)
            } catch (ex: Exception) {
                budget.fail("RUN_FAIL after-hook ${ex.javaClass.simpleName}")
                ctx.warn("场景后钩子执行失败（继续其余收尾）：${ex.message?.take(300)}")
            }
        }
    }

    private fun awaitPortOpen(
        ctx: TaskExecutionContext,
        port: Int,
        label: String,
        timeoutSeconds: Long = PORT_READINESS_TIMEOUT_SECONDS,
        process: Process? = null,
    ) {
        val deadlineMs = System.currentTimeMillis() + timeoutSeconds * 1000L
        while (System.currentTimeMillis() < deadlineMs) {
            // 守着进程等：后端已退出时端口永远不会开，不必空等满上限
            if (process != null && !process.isAlive) {
                throw GradleException(
                    "$label 在端口 $port 就绪前已退出（退出码 ${process.exitValue()}）；将收尾全部进程。",
                )
            }
            try {
                java.net.Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 2000)
                }
                ctx.info("$label 端口 $port 已就绪")
                return
            } catch (ex: Exception) {
                Thread.sleep(1000)
            }
        }
        throw GradleException(
            "$label 端口 $port 在 ${timeoutSeconds}s 内未就绪（进程启动失败 / 过慢）；将收尾全部进程。",
        )
    }

    /**
     * 轮询等集群结果文件写出（任一桩写出即完成）；超时仍无即抛中文错误（收尾由 finally / finalizedBy 兜）。
     *
     * @param timeoutSeconds 等待上限（场景的 `resultTimeoutSeconds`）。
     */
    private fun awaitClusterResult(ctx: TaskExecutionContext, resultFile: File, scenario: String, timeoutSeconds: Long) {
        ctx.info("集群场景 $scenario 已全部起服，等待桩写出结果文件（上限 ${timeoutSeconds}s）…")
        val deadlineMs = System.currentTimeMillis() + timeoutSeconds * 1000L
        while (!resultFile.exists() && System.currentTimeMillis() < deadlineMs) {
            Thread.sleep(2000)
        }
        if (!resultFile.exists()) {
            throw GradleException(
                "集群场景 $scenario 在 ${timeoutSeconds}s 内未写出结果文件" +
                    "（桩可能未正常收尾 / 后端启动失败 / bot 切换未触达；场景本身要跑更久时调大 resultTimeoutSeconds）；将收尾全部进程。",
            )
        }
    }

    /**
     * 注册压测任务（压测编排，ADR-0008）：N 后端**全部后台** + 代理（N-listener 钉服）或直连 + 每服 M 个
     * bot 进程钉本服持续随机施压 → 等**全部 per-server 结果文件** → 聚合判定（任一缺失 / FAIL 即失败并
     * 报哪服）；正常 / 失败 / 中断三路径都 finalizedBy + try/finally 双保险收尾全部后端 + 代理 + bot，
     * 端口干净（高风险区）。业务不变量（不超卖等）由消费方桩查共享 DB 自行判，框架只收集 + 聚合。
     */
    private fun registerStressTask(
        project: Project,
        ctx: TaskExecutionContext,
        scenario: ScenarioSpec,
        stress: StressSpec,
        stressBackends: List<ResolvedBackend>,
        proxy: ResolvedProxy?,
        mavenSources: MavenCoordinateSources,
        hookTasks: ScenarioHookTasks,
    ) {
        val layout = ctx.layout
        val stopName = McTestkitTaskNames.stopStress(scenario.name)
        val action = scenario.botSpec?.action ?: scenario.name

        // 全部 bot 的 key：停任务据此停掉本次构建起的 bot，之前的构建留下的按进程台账收尾
        val botKeys = stressBackends.indices.flatMap { idx ->
            (1..stress.botsPerServer).map { i -> stressBotKey(action, idx + 1, i) }
        }

        // 停压测任务：收尾全部后端 + 代理 + 全部 bot（单独可调；压测任务 finalizedBy 它）
        registerTask(project, stopName, ownsRunOutput = false) { task ->
            task.group = TASK_GROUP
            task.description = "停止压测场景 ${scenario.name} 的全部后端、代理与机器人（按进程监管、pid 文件与进程台账收尾）"
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                stopOwnedBots(ctx, botKeys)
                val summary = stopTrackedProcesses(
                    layout.resultsDir,
                    stressBackends.map { layout.clusterBackendPidFile(it.name) } +
                        (proxy?.let { listOf(layout.proxyPidFile(it.name)) } ?: emptyList()),
                    ctx::info,
                    owned = ctx::ownsProcess,
                )
                val stressPorts = stressBackends.map { it.port } +
                    (proxy?.let { p -> stressBackends.indices.map { index -> p.port + index } } ?: emptyList())
                reportStopOutcome(
                    ctx,
                    summary,
                    stressPorts,
                    "上一轮残留进程仍占端口（多为前一次构建被强杀、pid 记录已随运行目录清理丢失）",
                )
            }
        }

        registerTask(project, McTestkitTaskNames.stress(scenario.name), preflightInBody = true) { task ->
            task.group = TASK_GROUP
            task.description =
                "压测场景 ${scenario.name}：${stressBackends.size} 服 × ${stress.botsPerServer} bot 钉服持续 ${stress.durationSeconds}s" +
                (proxy?.let { "（经代理 ${it.name} N-listener 钉服）" } ?: "（直连后端）")
            if (scenario.botSpec != null) {
                task.dependsOn(McTestkitTaskNames.NPM_INSTALL_BOT)
            }
            // 正常 / 失败 / 中断三路径都收尾（finalizedBy）；任务体内再 try/finally 双保险
            task.finalizedBy(stopName)
            // 场景前钩子**不接任务层 dependsOn**：压测的 prepare 与代理 stage 都在本任务体内进行，
            // 钩子若跑在任务层（stress 任务开始之前），其写入的接入配置 / 外部插件 jar 会被随后体内
            // prepareRunDirectory 的目录清理与 stageProxyRuntime 的整目录重建**必然抹掉**（非竞态，100% 复现）。
            // 改在体内「全部后端 prepare + 代理 stage 完成后、全部进程未起」调用，与集群路径同一形态（见 ①'）。
            // 场景后钩子同样不挂 finalizedBy、改在体内 finally 配对执行（起几次外部依赖就收几次，
            // 任务去重导致的 pid 覆盖漏收问题见集群路径同注）。
            // 收尾：回写持久运行库缓存（与压测后钩子同层，失败路径同样执行）
            finalizeWithRuntimeCacheSync(task)
            // 钩子上下文：场景前钩子在体内调用时需要与任务层同一份上下文快照
            val stressHookCtx = hookContext(
                ctx,
                scenario.name,
                stressBackends.map { it.name },
                proxy?.name,
                scenarioProcessLifetimeMs(scenario),
            )
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                val backendProcesses = LinkedHashMap<String, Process>()
                val botProcesses = mutableListOf<BotProcessHandle>()
                var proxyProcess: Process? = null
                try {
                    // 开跑前健康检查放进 try 块开头（替代 doFirst 拦截，同直连路径注释）
                    ctx.checkRunHealthy()
                    val runtime = preflightRuntimeForTask(
                        ctx,
                        stressBackends,
                        proxy?.let(::listOf) ?: emptyList(),
                        mavenSources,
                    )
                    layout.resultsDir.mkdirs()
                    // 清上轮 per-server 结果，避免误判：删不掉即抛（与集群 / 直连同口径，见 deleteStaleResult）
                    stressBackends.forEach { backend ->
                        deleteStaleResult(
                            stressResultFile(layout, scenario.name, backend.name),
                            "压测场景「${scenario.name}」的服「${backend.name}」",
                        )
                    }

                    // ⓪ 端口预检：后端端口 + 代理各 listener 端口（后者按基数 + 序号推导）被占即中文失败
                    requirePortsAvailable(
                        stressBackends.map { PortTarget(it.port, "压测后端 ${it.name}") } +
                            if (proxy != null) {
                                stressBackends.mapIndexed { index, backend ->
                                    PortTarget(proxy.port + index, "压测代理 listener->${backend.name}")
                                }
                            } else {
                                emptyList()
                            },
                        stopTaskName = stopName,
                    )

                    // ① 每后端独立运行目录 prepare（+ BungeeCord 模式 if via）——先全部备好，不起服：
                    //    场景前钩子须在「全部目录备好、全部进程未起」的窗口执行（见 ①'），
                    //    prepare 与起服连体会把钩子写入关在窗外。
                    // 压测 bot 用户名基名 = 显式 username > action，派生规则与 BotProcessPlanner 同源（OP 提权须与真人同名）
                    val stressOpNames = scenario.botSpec?.let { bot ->
                        BotProcessPlanner.stressOpUsernames(action, bot, stressBackends.size, stress.botsPerServer)
                    } ?: emptyList()
                    // 命令通道名单与 op 无关（文档定死 execCommand 走服务端权限、bot 不需 OP）：
                    // 许可发送者 = 本轮实际起的全部压测 bot 用户名
                    val stressSenderNames = scenario.botSpec?.let { bot ->
                        BotProcessPlanner.stressUsernames(action, bot, stressBackends.size, stress.botsPerServer)
                    } ?: emptyList()
                    stressBackends.forEach { backend ->
                        val runDir = layout.clusterBackendRunDir(backend.name)
                        prepareRunDirectory(
                            ctx,
                            backend,
                            runDir,
                            runtime.backends.getValue(backend.name),
                            opNames = stressOpNames,
                        )
                        if (proxy != null) BackendBungeeCordConfig.apply(runDir, backend.version)
                    }

                    // ①'' 计算钉服绑定（listener 端口 = 代理端口基数 + 序号）；若经代理则先只 stage 代理目录
                    //     （stageProxyRuntime 会整目录重建，钩子的代理写入必须在 stage 之后）
                    val bindings = stressBackends.mapIndexed { index, backend ->
                        StressProxyBinding(backend.name, "127.0.0.1:${backend.port}", (proxy?.port ?: 0) + index)
                    }
                    val stressProxyVersion = proxy?.let { proxyDownloadVersion(it, stressBackends.first().version) }
                    if (proxy != null) {
                        stageStressProxyRuntime(
                            ctx,
                            proxy,
                            stressProxyVersion!!,
                            bindings,
                            runtime.proxies.getValue(proxy.name),
                            layout.proxyRunDir,
                        )
                    }

                    // ①' 场景前钩子：全部后端运行目录已备、代理目录已 stage、全部进程未起——钩子可安全向
                    //     plugins/ 等目录写入（外部依赖进程、接入配置、外部插件 jar），不会被任何后续 stage 抹掉。
                    //     钩子失败即抛出：finalizedBy 的场景后钩子与压测收尾照常触发，收尾不被跳过。
                    runBeforeHooks(ctx, scenario.beforeHooks, stressHookCtx)

                    // ② 全部后端后台起（同 SCENARIO、各自 per-server RESULT_FILE）
                    stressBackends.forEach { backend ->
                        val runDir = layout.clusterBackendRunDir(backend.name)
                        backendProcesses[backend.name] =
                            startBackendBackground(
                                ctx,
                                backend,
                                runDir,
                                scenario.name,
                                stressResultFile(layout, scenario.name, backend.name),
                                mavenSources,
                                commandSenders = stressSenderNames,
                            )
                    }

                    // ②' 若经代理则后台起 N-listener 钉服代理（目录已 stage，不再重建）
                    if (proxy != null) {
                        proxyProcess = startStressProxyBackground(
                            ctx,
                            proxy,
                            stressProxyVersion!!,
                            bindings,
                            runtime.proxies.getValue(proxy.name),
                            mavenSources,
                            preStaged = true,
                        )
                    }

                    // ②'' 确定性就绪门：等后端（+ 代理各 listener）端口可连再起 bot（不靠盲重试赛慢启动，慢 CI 上稳）
                    stressBackends.forEach { awaitPortOpen(ctx, it.port, "压测后端 ${it.name}") }
                    if (proxy != null) {
                        bindings.forEach { awaitPortOpen(ctx, it.listenPort, "压测代理 listener->${it.backendName}") }
                    }

                    // ③ 每服起 M 个 bot 钉本服（via 用对应 listener 端口、直连用后端端口；协议版本经代理固定为后端版本）
                    scenario.botSpec?.let { bot ->
                        stressBackends.forEachIndexed { index, backend ->
                            val botPort = if (proxy != null) bindings[index].listenPort else backend.port
                            val protocolVersion = if (proxy != null) ProxyProtocolVersion.forBackend(backend.version) else null
                            botProcesses += launchStressBotsForServer(
                                ctx,
                                stress,
                                bot,
                                action,
                                index + 1,
                                botPort,
                                protocolVersion,
                                backend.version,
                                scenarioProcessLifetimeMs(scenario),
                            )
                        }
                    }

                    // ④ 等全部 per-server 结果文件写出（桩到 duration 末聚合写出）
                    awaitAllStressResults(
                        ctx,
                        layout,
                        scenario.name,
                        stressBackends,
                        stress.durationSeconds,
                        scenario.resultTimeoutSeconds,
                    )

                    // ⑤ 聚合判定：每服结果文件都须 PASS（只认结果文件，业务不变量由消费方桩在其中体现）
                    verifyStressResults(ctx, layout, scenario.name, stressBackends)
                } finally {
                    try {
                        // 双保险收尾：全部 bot（自停兜底）+ 全部后端 + 代理
                        botProcesses.forEach { destroyBotQuietly(ctx, it) }
                        backendProcesses.forEach { (name, proc) -> stopProcessQuietly(ctx, proc, layout.clusterBackendPidFile(name)) }
                        proxy?.let { p -> proxyProcess?.let { stopProcessQuietly(ctx, it, layout.proxyPidFile(p.name)) } }
                        // 收尾之后统一判：输出越限 ⇒ 本次执行不可信，即便结果文件写的是 PASS。
                        ctx.checkRunHealthy()
                    } finally {
                        // 场景后钩子与场景前钩子按入口配对（体内 finally，必执行——进程收尾 / 健康判定
                        // 抛异常也不跳过外部依赖收尾）
                        runAfterHooks(ctx, scenario.afterHooks, stressHookCtx)
                    }
                }
            }
        }
    }

    /** 只做压测代理运行目录的 stage（与集群 / 单代理同构），不起进程——供钩子在「目录已铺好、进程未起」窗口写入。 */
    private fun stageStressProxyRuntime(
        ctx: TaskExecutionContext,
        proxy: ResolvedProxy,
        proxyVersion: String,
        bindings: List<StressProxyBinding>,
        resources: ProxyRuntimeResources,
        proxyRunDir: File,
    ) {
        stageProxyRuntime(
            proxyRunDir,
            resources,
            writeFrameworkConfiguration = {
                writeStressProxyConfiguration(proxyRunDir, proxy, bindings)
            },
            preparePlatformRuntime = {
                provisionWaterfallModulesIfNeeded(ctx, proxy.platform, proxyVersion, proxyRunDir)
            },
            logger = { ctx.info(it) },
        )
    }

    /**
     * 后台起压测 N-listener 钉服代理（一端口对一后端，bot 连某端口钉死在对应后端）。
     *
     * [preStaged] 为 true 时跳过 stage（调用方已用 [stageStressProxyRuntime] 铺好目录，
     * 通常为了在 stage 与起动之间插入场景前钩子）；为 false 时本函数自行 stage。
     */
    private fun startStressProxyBackground(
        ctx: TaskExecutionContext,
        proxy: ResolvedProxy,
        proxyVersion: String,
        bindings: List<StressProxyBinding>,
        resources: ProxyRuntimeResources,
        sources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
        preStaged: Boolean = false,
    ): Process {
        val layout = ctx.layout
        val proxyRunDir = layout.proxyRunDir
        if (!preStaged) {
            stageStressProxyRuntime(ctx, proxy, proxyVersion, bindings, resources, proxyRunDir)
        }
        val jar = resolveNodeJar(ctx, proxy.platform.name.lowercase(), proxyVersion, proxy.mavenServer, sources)
        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = proxyRunDir,
            key = proxy.name,
            jvmArgs = proxyJvmArgs(ctx, proxy),
            environment = mergeNodeEnvironment(proxy.environment, emptyMap()),
            javaPath = resolveProxyJava(ctx, proxy),
            logger = { ctx.info(it) },
        )
        recordProcessedPid(ctx, layout.proxyPidFile(proxy.name), "$LEDGER_KEY_PROXY/${proxy.name}", process, proxy.port)
        // 启动即建真 JVM 追踪（包装还活着时快照子孙），供收尾穿透包装层
        trackServerProcess(process, proxy.name)
        ctx.info(
            "已启动压测代理 ${proxy.name} pid=${process.pid()} " +
                "listeners=${bindings.joinToString(",") { "${it.listenPort}->${it.backendName}" }}",
        )
        return process
    }

    /** 为某服后台起 M 个压测 bot 进程（各唯一名 / 唯一 log·pid key / BOT_INDEX / 共享 seed / duration）。 */
    private fun launchStressBotsForServer(
        ctx: TaskExecutionContext,
        stress: StressSpec,
        bot: BotSpec,
        action: String,
        serverIndex: Int,
        botPort: Int,
        protocolVersion: String?,
        backendVersion: String,
        lifetimeMs: Long,
    ): List<BotProcessHandle> {
        if (!MinecraftVersionGroup.isBotSupported(backendVersion)) {
            ctx.warn("$backendVersion 不支持 bot E2E，仅验服务端拉起（跳过压测 bot 启动）")
            return emptyList()
        }
        val layout = ctx.layout
        val botDir = ctx.botDir
        val botScript = File(botDir, RunLayout.BOT_SCRIPT_RELATIVE)
        if (!botScript.isFile) {
            throw GradleException(
                "未找到机器人入口脚本：${botScript.absolutePath}。请把 template/bot 照抄到 $botDir（或用 -P$BOT_DIR_PROPERTY=<目录> 指定机器人目录）。",
            )
        }
        // 用户名基（Minecraft 离线名 ≤16 字符，bot 数多时请用短基名避免超限）；
        // 派生规则统一走 BotProcessPlanner，保证与写进 ops.json 的 OP 名字同源（ADR-0027）
        val baseName = BotProcessPlanner.stressUsernameBase(action, bot)
        val processes = mutableListOf<BotProcessHandle>()
        try {
            for (i in 1..stress.botsPerServer) {
                val key = stressBotKey(action, serverIndex, i)
                val username = BotProcessPlanner.stressUsername(baseName, serverIndex, i)
                val connection = BotConnection(action = action, username = username, port = botPort, version = protocolVersion)
                // 强制唯一名（经 extraEnv 末位合入，覆盖消费方单值 BOT_USERNAME override）+ 压测维度 env
                val extraEnv = bot.env + mapOf(
                    McTestkitEnv.BOT_USERNAME to username,
                    McTestkitEnv.BOT_INDEX to i.toString(),
                    McTestkitEnv.STRESS_RANDOM_SEED to stress.randomSeed.toString(),
                    McTestkitEnv.STRESS_DURATION_SECONDS to stress.durationSeconds.toString(),
                    // console 命令通道令牌（与本 run 后端桩同一令牌；桩 fail-closed 鉴权）
                    McTestkitEnv.CMD_TOKEN to ctx.commandChannelToken(),
                )
                val environment = connection.toEnvironment(extraEnv, ctx::readEnv)
                processes += BotLauncher.launch(
                    context = BotProcessContext(botDir = botDir, botScript = botScript, resultsDir = layout.resultsDir),
                    action = key,
                    environment = environment,
                    // 同一 run 的所有 bot 共享同一份预算：不因再次 launch 而重置
                    budget = ctx.outputBudget(),
                    lifetimeMs = lifetimeMs,
                    logger = { ctx.info(it) },
                )
            }
        } catch (ex: Exception) {
            // 第 N 个起失败时，前面已起的必须先收掉：调用侧的列表接收不到，finally 里也就没有它们
            if (processes.isNotEmpty()) {
                ctx.warn("服 s$serverIndex 有 ${processes.size} 个压测 bot 已启动但后续启动失败，先收掉这些再报错")
                processes.forEach { handle -> runCatching { handle.stop { ctx.info(it) } } }
            }
            throw ex
        }
        ctx.info("已为服 s$serverIndex 启动 ${stress.botsPerServer} 个压测 bot（连端口=$botPort）")
        return processes
    }

    /**
     * 轮询等全部 per-server 结果文件写出（桩到 duration 末聚合写出）；超时仍缺则抛中文错误并报哪服。
     *
     * @param graceSeconds 压测时长之外的宽限（场景的 `resultTimeoutSeconds`）。
     */
    private fun awaitAllStressResults(
        ctx: TaskExecutionContext,
        layout: RunLayout,
        scenario: String,
        backends: List<ResolvedBackend>,
        durationSeconds: Long,
        graceSeconds: Long,
    ) {
        ctx.info("压测场景 $scenario 已全部起服，持续 ${durationSeconds}s，等待各服桩写出结果文件（另有宽限 ${graceSeconds}s）…")
        // 等待上限 = 压测时长 + 宽限（桩在 duration 末才聚合写出）
        val deadlineMs = System.currentTimeMillis() + (durationSeconds + graceSeconds) * 1000L
        while (backends.any { !stressResultFile(layout, scenario, it.name).exists() } &&
            System.currentTimeMillis() < deadlineMs
        ) {
            Thread.sleep(3000)
        }
        val missing = backends.filter { !stressResultFile(layout, scenario, it.name).exists() }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "压测场景 $scenario 有服未在时限内写出结果文件：${missing.joinToString(",") { it.name }}" +
                    "（桩可能未正常收尾 / 后端启动失败 / bot 未连上）；将收尾全部进程。",
            )
        }
    }

    /** 聚合判定：每服 per-server 结果文件都须 PASS（只认结果文件，[ResultReader] 缺失/非 PASS 抛中文错误）。 */
    private fun verifyStressResults(
        ctx: TaskExecutionContext,
        layout: RunLayout,
        scenario: String,
        backends: List<ResolvedBackend>,
    ) {
        backends.forEach { backend ->
            ctx.checkRunHealthy()
            val result = ResultReader.read(layout.resultsDir, "$scenario-${backend.name}")
            ctx.checkRunHealthy()
            ctx.info("压测服 ${backend.name} 通过：${result.message}")
        }
        ctx.info("压测场景 $scenario 全部 ${backends.size} 服聚合判定通过。")
    }

    /** 压测某服某 bot 的 log/pid key：`<action>-s<serverIndex>-<botIndex>`。 */
    private fun stressBotKey(action: String, serverIndex: Int, botIndex: Int): String =
        "$action-s$serverIndex-$botIndex"

    /** 压测某服的 per-server 结果文件（`<scenario>-<backendName>.properties`）。 */
    private fun stressResultFile(layout: RunLayout, scenario: String, backendName: String): File =
        File(layout.resultsDir, McTestkitResultFile.fileName("$scenario-$backendName"))

    /**
     * 打印一次停任务收尾的结果，并在「声明过的端口仍被占用」时给出可操作提示。
     *
     * **为什么必须说话**：收尾此前一律静默成功，用户无法区分「本来就没起 / 已干净收尾」与
     * 「pid 记录丢失、进程逃逸到上一轮」——后者会让下一轮起服以 `bind(..) failed` 失败，
     * 而用户在上一步看不到任何线索（本函数正是为此存在）。收尾仍**不因此判失败**：
     * 端口可能是用户自己手工起的服务端，任务无权替用户下结论。
     *
     * @param ctx 任务执行上下文。
     * @param summary [stopTrackedProcesses] 的收尾摘要。
     * @param declaredPorts 本任务声明过的端口（收尾后复验是否真的释放）。
     * @param escapeHint 端口仍未释放时的补充说明（各任务按自身语义给出）。
     */
    private fun reportStopOutcome(
        ctx: TaskExecutionContext,
        summary: StopSummary,
        declaredPorts: List<Int>,
        escapeHint: String,
    ) {
        ctx.info("收尾完成：结束 ${summary.stopped} 个进程（其中台账兜底 ${summary.ledgerStopped} 个）")
        if (summary.ledgerStopped > 0) {
            ctx.info(
                "注意：本次收尾了 ${summary.ledgerStopped} 个**上一轮**残留的进程——" +
                    "前一次构建应是被强制中断、未走到收尾（否则不会留到本轮）。",
            )
        }
        if (summary.survivorsStopped > 0) {
            ctx.info(
                "其中 ${summary.survivorsStopped} 个是上一次构建收尾时没停下、记在 ${RunOutputState.FILE_NAME} 里的进程；" +
                    "记录里的进程都结束后，下一次构建会自己接手结果目录。",
            )
        }
        if (summary.ledgerSkipped > 0) {
            ctx.warn(
                "跳过 ${summary.ledgerSkipped} 条台账记录：其 pid 已被其它进程占用（命令行与登记特征不符）。" +
                    "已清理这些陈旧记录以免误杀；若仍有残留，请按端口手工排查。",
            )
        }
        val remaining = portsStillOccupied(declaredPorts.distinct())
        if (remaining.isEmpty()) {
            return
        }
        ctx.warn(
            "收尾后以下端口仍被占用：${remaining.joinToString(", ")}。$escapeHint。" +
                "请按端口查明占用进程（Windows：netstat -ano | findstr :<端口>；" +
                "Linux：ss -ltnp | grep :<端口>）后手工结束。",
        )
        if (summary.pidFileMissing > 0) {
            ctx.warn(
                "本次有 ${summary.pidFileMissing} 个节点没有 pid 文件：可能是该节点没起来（正常），" +
                    "也可能是它的进程逃逸到上一轮且台账已丢失（那时只能按上面的端口命令手工清理）。",
            )
        }
    }

    /**
     * 服务端 / 代理进程的**真 JVM 追踪表**：`Process` → 其 [ServerProcessTracker]。
     *
     * 必须在启动时（包装还活着）就建好追踪器并持续快照子孙——否则包装（PTY 分配器 / 引导层）
     * 一旦退出，真 JVM re-parent 到 init，事后再也归属不回来，判活与收尾都会漏掉它。
     * 故各启动辅助函数在 [ServerLauncher.launch] 返回后立刻 [trackServerProcess] 登记，
     * 收尾辅助函数经 [trackerOf] 取回同一追踪器，保证「判活」与「收尾」共用同一套进程树口径。
     *
     * 线程安全：多个场景 / serve 任务可并行起服（Gradle 并行调度），故用并发映射。
     */
    private val serverTrackers = java.util.concurrent.ConcurrentHashMap<Process, ServerProcessTracker>()

    /**
     * 为刚启动的服务端 / 代理进程建立真 JVM 追踪（幂等：同一进程重复登记复用原追踪器）。
     *
     * 兜底认领凭据用**本轮唯一的启动令牌**（[ServerLauncher] 注入命令行的 `-Dmc-testkit.launch-token`，
     * 见 [ServerLauncher.launchTokenOf]）：它唯一、不可伪造、随命令行进 JVM——同账号另一项目的同名
     * 后端（命令行里同样有 `.mc-testkit-<key>-server.jar`）**没有**这个令牌，不会被误并进来误杀。
     * 取不到令牌（非 launch 起的旧路径进程）时退化为只按 pid 树快照判活，不做全表扫描兜底——
     * 宁可放弃兜底也不拿「节点名前缀」这种不可靠特征冒险误杀。
     */
    private fun trackServerProcess(process: Process, key: String? = null): ServerProcessTracker =
        serverTrackers.getOrPut(process) {
            val token = ServerLauncher.launchTokenOf(process)
            val markers = if (token != null) listOf("-D${ServerLauncher.LAUNCH_TOKEN_PROPERTY}=$token") else emptyList()
            ServerProcessTracker(process, jvmCommandMarkers = markers)
        }

    /** 取某进程已登记的追踪器；未登记时现场补建（兼容直接持有 `Process` 的旧路径），并立即快照一次。 */
    private fun trackerOf(process: Process): ServerProcessTracker = trackServerProcess(process)

    /**
     * 移除某进程的追踪与启动令牌登记（进程收尾完成后调用）。
     *
     * 追踪表 / 令牌表都挂在插件单例上，进程收尾后若不移除，Gradle daemon 会长期持有已退出进程的
     * 条目；令牌条目移除后，全表扫描兜底也随即失效，不会误认任何残留。
     */
    private fun untrackServerProcess(process: Process) {
        serverTrackers.remove(process)
        ServerLauncher.unregisterLaunchToken(process)
    }

    private fun destroyProcessQuietly(ctx: TaskExecutionContext, process: Process) {
        try {
            val tracker = trackerOf(process)
            if (tracker.isServerAlive()) {
                tracker.destroyTree()
                if (!tracker.awaitTreeGone(10) && tracker.isServerAlive()) {
                    tracker.destroyTreeForcibly()
                }
            }
        } catch (ex: Exception) {
            ctx.warn("收尾机器人进程时异常（已忽略）：${ex.message}")
        } finally {
            untrackServerProcess(process)
        }
    }

    /**
     * 收尾一个 bot 句柄：停进程 + **等输出泵结束**。
     *
     * 为什么要多等泵一并：泵是子进程 stdout 的**唯一读者**。若进程先死而泵线程还在读，
     * 那只是白跑；反过来若任务结束、读端先消失而子进程还活着，子进程写满管道缓冲区后会
     * **永久阻塞**——既不退也不报错，只能靠下一轮台账清理。
     *
     * 泵线程是守护线程，所以这里等它有界（[PUMP_JOIN_TIMEOUT_SECONDS]），不因它卡住整个收尾。
     */
    private fun destroyBotQuietly(ctx: TaskExecutionContext, handle: BotProcessHandle) {
        try {
            handle.stop { ctx.info(it) }
            // 进程停了还要等泵：泵是 stdout 唯一读者，若它仍在 drain 而任务已经往下走，
            // 下一条 launch / 收尾会与它争同一个日志文件；daemon 退出时更会直接把它硬杀，
            // 残留子进程失去读者 -> 堵塞。有界等待，超时只告警不抛。
            if (!handle.awaitPump(PUMP_JOIN_TIMEOUT_SECONDS)) {
                ctx.warn(
                    "输出泵线程在 ${PUMP_JOIN_TIMEOUT_SECONDS}s 内未结束（log=${handle.logFile.name}）：" +
                        "子进程可能仍有残留输出在 drain，本轮文件可能不完整。",
                )
            }
        } catch (ex: Exception) {
            ctx.warn("收尾机器人进程时异常（已忽略）：${ex.message}")
        }
    }

    /** 等输出泵线程结束的有界上限。 */
    private val PUMP_JOIN_TIMEOUT_SECONDS = 5L

    /**
     * 注册持久手测（serve）任务（持久手测 serve，ADR-0011）：`serve<Key>` 前台起后端（声明 via 则先后台起代理）、
     * 注入插件、下发哨兵场景使桩空闲，**挂住**到用户手动停（Ctrl+C → JVM shutdown hook 收尾；或单独跑
     * `stop<Key>Serve` 按 pid 兜底）。serve 不判 PASS/FAIL（不绕过结果文件自判，架构不变量 §3）。
     */
    private fun registerServeTasks(
        project: Project,
        ctx: TaskExecutionContext,
        topology: Topology,
        serve: ServeSpec,
        mavenSources: MavenCoordinateSources,
        pluginUnderTestSource: FileCollection?,
    ) {
        // 声明 backends(...) 即集群 serve；否则单后端 serve（持久手测 serve）
        if (serve.backendRefs.isNotEmpty()) {
            registerClusterServeTasks(project, ctx, topology, serve, mavenSources)
        } else {
            registerSingleServeTasks(project, ctx, topology, serve, mavenSources, pluginUnderTestSource)
        }
    }

    /** 单后端 serve（持久手测 serve）：起单后端（+ 可选经代理）挂住，`stop<Key>Serve` 收尾后端（+ 代理与 bot）。 */
    private fun registerSingleServeTasks(
        project: Project,
        ctx: TaskExecutionContext,
        topology: Topology,
        serve: ServeSpec,
        mavenSources: MavenCoordinateSources,
        pluginUnderTestSource: FileCollection?,
    ) {
        val backend = resolveServeBackend(topology, serve)
        val proxy = serve.via?.let { via -> topology.proxies.first { it.name == via } } // 已由 TopologyResolver 校验存在 + 路由
        val stopName = McTestkitTaskNames.stopServe(serve.name)
        // 可选 bot（serve 人机混场）的 key：停任务据此停掉本次构建起的 bot，之前的构建留下的按进程台账收尾
        val botKeys = BotProcessPlanner.expand(serve.name, serve.botSpecs).map { it.key }

        // 停 serve 任务：收尾后端（+ 代理 + 全部 bot）的兜底（另一终端停 / Ctrl+C 没清干净时用）
        registerTask(project, stopName, ownsRunOutput = false) { task ->
            task.group = SERVE_TASK_GROUP
            task.description =
                "停止 serve「${serve.name}」的后端${proxy?.let { " 与代理 ${it.name}" } ?: ""}${if (botKeys.isNotEmpty()) " 与机器人" else ""}（按进程监管、pid 文件与进程台账收尾）"
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                val layout = ctx.layout
                stopOwnedBots(ctx, botKeys)
                val summary = stopTrackedProcesses(
                    layout.resultsDir,
                    listOf(provisionPidFile(layout.backendRunDir(backend.name), backend.name)) +
                        (proxy?.let { listOf(layout.proxyPidFile(it.name)) } ?: emptyList()),
                    ctx::info,
                    owned = ctx::ownsProcess,
                )
                reportStopOutcome(
                    ctx,
                    summary,
                    listOfNotNull(backend.port, proxy?.port),
                    "上一轮残留进程仍占端口。serve 挂住期间最易被强杀（关终端 / 杀 daemon），" +
                        "那时它的 pid 文件会随运行目录清理丢失，只能按端口手工清理",
                )
            }
        }

        val serveTask = registerTask(project, McTestkitTaskNames.serve(serve.name)) { task ->
            task.group = SERVE_TASK_GROUP
            task.description =
                "持久起 serve「${serve.name}」：后端 ${backend.name}${proxy?.let { " 经代理 ${it.name}" } ?: " 直连"}" +
                (if (serve.botSpecs.isNotEmpty()) " + ${botKeys.size} bot" else "") + "，挂住供真人客户端手测（Ctrl+C 停）"
            // 起 bot 需先装好 mineflayer 依赖（serve 人机混场）
            // 收尾：回写持久运行库缓存（serve 同样 prepare 了运行目录，退出时收尾）
            finalizeWithRuntimeCacheSync(task)
            if (serve.botSpecs.isNotEmpty()) {
                task.dependsOn(McTestkitTaskNames.NPM_INSTALL_BOT)
            }
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                serveForeground(ctx, backend, proxy, serve.name, serve.botSpecs, mavenSources, serve.attachConsole)
            }
        }

        // 自测模式：serve 自行预检并注入插件，同样须等本模块 jar 产出后再预检
        // （与 prepare / e2e 的自动接线同源，覆盖 MCE 式「serve 挂住手测」消费形态）
        if (ctx.dependencies.pluginUnderTestSelfJar) {
            serveTask.get().dependsOn(project.tasks.named("jar"))
        }
        // 显式声明的产物来源（ADR-0025）同样自动接线：消费方只写配置，不写 dependsOn
        if (pluginUnderTestSource != null) {
            serveTask.get().dependsOn(pluginUnderTestSource)
        }
    }

    /** 解析 serve 起哪个后端：显式 `backend =` 引用 > 首个声明的后端（单后端默认）。 */
    private fun resolveServeBackend(topology: Topology, serve: ServeSpec): ResolvedBackend {
        val ref = serve.backend
        if (ref != null) {
            return topology.backends.firstOrNull { it.name == ref }
                ?: throw GradleException(
                    "mcTestkit serve「${serve.name}」引用的后端「$ref」不存在（应在 TopologyResolver 已拦截）。",
                )
        }
        return topology.backends.firstOrNull()
            ?: throw GradleException(
                "mcTestkit serve「${serve.name}」无可用后端：请用 backend(\"...\") 至少声明一个后端。",
            )
    }

    private fun serveForeground(
        ctx: TaskExecutionContext,
        backend: ResolvedBackend,
        proxy: ResolvedProxy?,
        serveName: String,
        botSpecs: List<BotSpec> = emptyList(),
        mavenSources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
        attachConsole: Boolean = false,
    ) {
        val layout = ctx.layout
        val backendRunDir = layout.backendRunDir(backend.name)
        val backendLogFile = File(backendRunDir, "${backend.name}.log")
        val runtime = preflightRuntimeForTask(ctx, listOf(backend), proxy?.let(::listOf) ?: emptyList(), mavenSources)
        // ⓪ 端口预检：serve 是「挂住等真人连」的长生命周期形态，端口被上一轮残留进程占住时最易误判
        //    （就绪门报「已就绪」→ 真人连上去连的其实是旧服务端），故起服前先拦住
        requirePortsAvailable(
            listOfNotNull(
                proxy?.let { PortTarget(it.port, "代理 ${it.name}") },
                PortTarget(backend.port, "后端 ${backend.name}"),
            ),
            stopTaskName = McTestkitTaskNames.stopServe(serveName),
        )
        // ⓪' 附加控制台（可选）：先探测 PTY 分配器——不可用就退回本终端行级补全，不阻断 serve
        val attachEnabled = resolveAttachConsole(ctx, attachConsole)
        // ① 准备运行目录（注入被测 + 依赖插件，含桩；桩由哨兵场景置空闲）
        // 声明 op = true 的 bot 同时写进 ops.json，serve 挂住期间真人 / bot 都能直接跑需要权限的命令
        prepareRunDirectory(
            ctx,
            backend,
            backendRunDir,
            runtime.backends.getValue(backend.name),
            opNames = BotProcessPlanner.opUsernames(serveName, botSpecs),
        )

        var proxyProcess: Process? = null
        var backendProcess: Process? = null
        var logTail: Thread? = null
        var consolePump: Thread? = null
        var attach: ServeAttachConsole? = null
        val botProcesses = mutableListOf<BotProcessHandle>()
        // Ctrl+C / JVM 退出兜底：收尾 bot + 后端 + 代理（幂等、吞异常，与 finally 双保险）。先注册以覆盖整段生命周期。
        // 注：hook 在执行期创建、不进配置缓存序列化图；即便被序列化，ctx 亦可序列化（不含 Project）。
        val shutdownHook = Thread {
            attach?.stop()
            botProcesses.forEach { destroyBotQuietly(ctx, it) }
            backendProcess?.let { destroyProcessTreeQuietly(ctx, it) }
            proxyProcess?.let { destroyProcessQuietly(ctx, it) }
        }
        Runtime.getRuntime().addShutdownHook(shutdownHook)
        try {
            // ② 经代理：写后端代理模式配置 + 后台起代理 + 等代理端口可连
            if (proxy != null) {
                if (proxy.platform == ProxyPlatform.VELOCITY) {
                    BackendVelocityConfig.apply(backendRunDir, backend.version)
                } else {
                    BackendBungeeCordConfig.apply(backendRunDir, backend.version)
                }
                proxyProcess = startProxyBackground(ctx, proxy, backend, runtime.proxies.getValue(proxy.name), sources = mavenSources)
                awaitPortOpen(ctx, proxy.port, "代理 ${proxy.name}")
            }
            // ③ 前台起后端：下发哨兵场景 id 使桩空闲、不关服（ADR-0011），不下发 RESULT_FILE（serve 不判定）
            backendProcess = startServeBackend(
                ctx,
                backend,
                backendRunDir,
                mavenSources,
                pty = attachEnabled,
                commandSenders = BotProcessPlanner.commandSenders(serveName, botSpecs),
            )
            // ③' PTY 模式：服务端 stdout 是终端流，先接上输出泵（落日志 + 推给附加控制台）再等就绪
            if (attachEnabled) {
                attach = startAttachConsole(ctx, backendProcess, backendLogFile)
            }
            // ④ 等后端端口就绪，打印连接信息
            awaitPortOpen(ctx, backend.port, "后端 ${backend.name}")
            val connectPort = proxy?.port ?: backend.port
            ctx.info(
                "✅ serve「$serveName」已就绪：请用 Minecraft ${backend.version} 客户端连接 127.0.0.1:$connectPort" +
                    (proxy?.let { "（经代理 ${it.name}）" } ?: "（直连后端 ${backend.name}）") +
                    "。停止：本终端 Ctrl+C，或另跑 ./gradlew ${McTestkitTaskNames.stopServe(serveName)}",
            )
            ctx.info("可直接在本终端输入服务端控制台命令（如 stop / say hello / op <玩家>），回车即发往后端 ${backend.name}；Tab 补全命令、↑/↓ 调历史。")
            attach?.printHint(ctx)
            // ⑤ 可选起 bot（serve 人机混场）：把环境驱到某状态（造数据 / 模拟其他玩家），但**不**据结果文件收尾——挂住人机混场。
            //    经代理则协议版本固定为后端版本（环境契约），连端口同真人（connectPort）。
            if (botSpecs.isNotEmpty()) {
                val protocolVersion = proxy?.let { ProxyProtocolVersion.forBackend(backend.version) }
                botProcesses += launchBots(
                    ctx,
                    serveName,
                    botSpecs,
                    backendVersion = backend.version,
                    backendPort = connectPort,
                    protocolVersion = protocolVersion,
                    lifetimeMs = null,
                )
                ctx.info("serve「$serveName」已起 ${botProcesses.size} 个 bot（人机混场，不判定）")
            }
            // ⑥ 控制台接线：抓服务端命令表（供 Tab 补全 / ↑↓ 历史）→ 回放起服日志 → 跟随新日志 → 收终端输入
            //    （只 serve 接，E2E 自动化任务不接，保持结果确定性）
            val console = startServeConsole(
                ctx = ctx,
                serveName = serveName,
                logFile = backendLogFile,
                target = backendProcess,
                logLabel = backend.name,
            )
            logTail = console.logTail
            consolePump = console.consolePump
            // ⑦ 阻塞挂住：等后端进程退出（用户在服务端控制台 stop / kill / Ctrl+C）
            backendProcess.waitFor()
            ctx.info("serve「$serveName」后端已退出，收尾。")
        } finally {
            // shutdown hook 收尾后移除（若 JVM 正在退出 removeShutdownHook 会抛，runCatching 吞掉）
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
            attach?.stop()
            logTail?.interrupt()
            consolePump?.interrupt()
            // 三重收尾兜底（即便 shutdown hook 未触发）：bot（自停兜底 + 按 pid）+ 后端 + 代理，删 pid
            botProcesses.forEach { destroyBotQuietly(ctx, it) }
            if (botSpecs.isNotEmpty()) stopBots(ctx, serveName, botSpecs)
            backendProcess?.let { stopProcessTreeQuietly(ctx, it, provisionPidFile(backendRunDir, backend.name)) }
            proxy?.let { p -> proxyProcess?.let { stopProcessQuietly(ctx, it, layout.proxyPidFile(p.name)) } }
        }
    }

    /** 前台起 serve 后端：下发哨兵场景 id 使桩空闲（不关服）+ BACKEND_NAME；不下发 RESULT_FILE（serve 不判定）。 */
    private fun startServeBackend(
        ctx: TaskExecutionContext,
        backend: ResolvedBackend,
        runDir: File,
        sources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
        pty: Boolean = false,
        commandSenders: List<String> = emptyList(),
    ): Process {
        val jar = resolveBackendJar(ctx, backend, sources)
        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = runDir,
            key = backend.name,
            jvmArgs = backendJvmArgs(ctx, backend),
            serverArgs = backendServerArgs(backend.version),
            environment = mergeNodeEnvironment(
                backend.environment,
                mapOf(
                    // 哨兵场景：告诉桩进入空闲（不驱动 / 不关服，ADR-0011）；serve 不判定故不下发 RESULT_FILE
                    McTestkitEnv.SCENARIO to McTestkitContract.SERVE_SCENARIO_ID,
                    McTestkitEnv.BACKEND_NAME to backend.name,
                ) + ctx.commandChannelEnv(commandSenders),
            ),
            javaPath = resolveBackendJava(ctx, backend),
            logger = { ctx.info(it) },
            pty = pty,
        )
        // 单 serve 的 pid 文件由 ServerLauncher 写在运行目录内（`run-<后端>/<后端>.pid`），
        // 而运行目录每轮清理、pid 文件也会被下一轮起服先删——跨轮次逃逸的进程只能靠台账找回，
        // 故此处必须同时登记台账（集群 / 代理路径同理，见 recordProcessedPid）。
        recordProcessedPid(
            ctx,
            provisionPidFile(runDir, backend.name),
            "$LEDGER_KEY_BACKEND/${backend.name}",
            process,
            backend.port,
        )
        // 启动即建真 JVM 追踪（serve 的 PTY 附加控制台形态下，服务端是分配器的子进程）
        trackServerProcess(process, backend.name)
        ctx.info("已起 serve 后端 ${backend.name} pid=${process.pid()} 端口=${backend.port}（桩空闲、不判定）")
        return process
    }

    /** serve 控制台的两个后台线程（日志跟随 + 终端命令转发），收尾时逐个 interrupt。 */
    private class ServeConsoleThreads(val logTail: Thread, val consolePump: Thread)

    /**
     * 接线 serve 控制台（单后端与集群 serve 共用，差别只在目标进程与日志标签）：
     * ① 抓服务端命令表（`help` 输出落日志的「隐藏窗口」，不刷控制台）；② 回放窗口之前的起服日志；
     * ③ 从窗口之后跟随日志；④ 起终端命令转发（带 Tab 补全与 ↑↓ 历史）。
     *
     * 抓取失败（平台控制台没有 `help`，如 BungeeCord / Velocity）不阻断 serve：候选退化为只用历史命令。
     */
    private fun startServeConsole(
        ctx: TaskExecutionContext,
        serveName: String,
        logFile: File,
        target: Process,
        logLabel: String,
    ): ServeConsoleThreads {
        val startupEnd = logFile.length()
        val snapshot = runCatching {
            captureServerCommands(
                logFile = logFile,
                fromOffset = startupEnd,
                writeCommand = { line -> writeTargetConsole(target, line) },
            )
        }.getOrElse { ex ->
            // 抓取本身的异常（磁盘 / 进程异常）同样不阻断 serve：退化为「没有命令候选」
            ctx.logger.debug("[mc-testkit] 抓取服务端命令表失败：${ex.message ?: ex.javaClass.simpleName}")
            ServeCommandSnapshot(emptyList(), startupEnd, startupEnd)
        }
        printLogRegion(
            logFile = logFile,
            from = 0,
            to = snapshot.windowStart,
            // 控制台视图经 forView 清洗：PTY 模式下日志里会带 > 提示符残留（服务端真的在终端上跑）
            onLine = { line -> ConsoleOutput.forView(line)?.let { ctx.info("[$logLabel] $it") } },
            onTruncated = { ctx.warn(it) },
        )
        ctx.info(
            if (snapshot.commands.isEmpty()) {
                "未取到服务端命令表（该平台控制台可能没有 help 命令），Tab 补全只用本控制台的历史命令。"
            } else {
                "Tab 补全已就绪：候选取自服务端命令表（${snapshot.commands.size} 条，含别名）与本控制台历史。"
            },
        )
        val logTail = startServeLogTail(
            logFile = logFile,
            startOffset = snapshot.tailStart,
            onLine = { line -> ConsoleOutput.forView(line)?.let { ctx.info("[$logLabel] $it") } },
            onError = { ctx.logger.debug("[mc-testkit] 日志尾部读取异常：$it") },
        )
        val session = ServeConsoleSession(
            commands = snapshot.commands,
            history = ServeConsoleHistory.fileFor(ctx.layout.resultsDir, serveName).let { ServeConsoleHistory(it).load() },
            feedback = { ctx.info(it) },
        )
        val consolePump = startConsoleCommandPump(
            source = System.`in`,
            sink = target.outputStream,
            logger = { ctx.warn(it) },
            targetAlive = { target.isAlive },
            handler = session,
        )
        return ServeConsoleThreads(logTail, consolePump)
    }

    /** 往子进程控制台写一行命令并 flush（抓取命令表用；挂住期间由转发线程写同一个 stdin）。 */
    private fun writeTargetConsole(target: Process, line: String) {
        runCatching {
            target.outputStream.write((line + "\n").toByteArray(Charsets.UTF_8))
            target.outputStream.flush()
        }
    }

    /**
     * 附加控制台会话（serve 的 `attachConsole` 用）：PTY 输出泵 + 回环端点。
     *
     * 生命周期与 serve 同：起服后建、收尾时停（[stop] 幂等）。
     */
    private class ServeAttachConsole(val host: ServeConsoleHost, private val pump: Thread) {

        /** 打印「另开终端 attach」的说明与可直接粘贴的命令。 */
        fun printHint(ctx: TaskExecutionContext) {
            ctx.info("附加控制台（原版体验）：在**另一个终端**运行下面这条命令，即可把该终端接到服务端自己的控制台上")
            ctx.info(AttachCommand.text(host.port, host.token))
            ctx.info("该终端里 Tab 补全（含参数）/ ↑↓ 历史 / ←→ 行编辑 / 颜色都是服务端原生行为；Ctrl+] 断开附加（服务端继续运行）。")
        }

        fun stop() {
            runCatching { host.stop() }
            pump.interrupt()
        }
    }

    /** 附加控制台是否可用（仅在声明了 `attachConsole` 时探测）：不可用时中文说明并退回默认形态，不阻断 serve。 */
    private fun resolveAttachConsole(ctx: TaskExecutionContext, enabled: Boolean): Boolean {
        if (!enabled) return false
        val available = PseudoTerminal.isAvailable(
            logger = { reason ->
                ctx.warn("$reason；本次退回本终端的行级补全（附加控制台是增强能力，不影响 serve 正常起服）")
            },
        )
        if (available) {
            ctx.info("附加控制台：目标进程将运行在伪终端（PTY）中，就绪后会给出 attach 命令")
        }
        return available
    }

    /**
     * 起附加控制台：把目标进程的**终端流**一边落 `<key>.log`（清洗后可 grep），一边原样推给 attach 的终端，
     * 并在回环地址上监听连接。
     */
    private fun startAttachConsole(ctx: TaskExecutionContext, process: Process, logFile: File): ServeAttachConsole {
        val host = ServeConsoleHost(
            token = ServeConsoleHost.randomToken(),
            serverStdin = { process.outputStream },
            // 服务端（java）是 PTY 分配器的子进程，pty 设备挂在它身上；分配器自己只有我们的管道
            serverPid = { process.children().findFirst().map { it.pid() }.orElse(process.pid()) },
            resizeTerminal = { rows, cols -> PseudoTerminal.resize(process, rows, cols) },
            info = { ctx.info(it) },
            warn = { ctx.warn(it) },
        )
        val pump = startPtyOutputPump(ctx, process, logFile, host)
        host.start()
        return ServeAttachConsole(host, pump)
    }

    /**
     * PTY 输出泵：服务端 stdout 是**终端流**（JLine 的转义、颜色与提示符重绘都在里面）。
     *
     * 两个去处都必要：attach 的终端要**原样**字节（否则它看到的就不是服务端的真实渲染）；运行目录日志要
     * 清洗过的文本（否则日志里全是转义字节，没法 grep）。**按块读而不是按行读**：JLine 的提示符不带换行，
     * 按行读会让 attach 端等到下一个换行才看到内容，实时性就没了。
     */
    private fun startPtyOutputPump(
        ctx: TaskExecutionContext,
        process: Process,
        logFile: File,
        host: ServeConsoleHost,
    ): Thread {
        val thread = Thread {
            try {
                logFile.parentFile?.mkdirs()
                FileOutputStream(logFile, true).use { sink ->
                    val writer = OutputStreamWriter(sink, Charsets.UTF_8)
                    val reader = InputStreamReader(process.inputStream, Charsets.UTF_8)
                    val chars = CharArray(4096)
                    while (!Thread.currentThread().isInterrupted) {
                        val read = reader.read(chars)
                        if (read <= 0) break
                        val text = String(chars, 0, read)
                        host.pushServerOutput(text.toByteArray(Charsets.UTF_8))
                        writer.write(ConsoleOutput.forLog(text))
                        writer.flush()
                    }
                }
            } catch (ex: Exception) {
                if (process.isAlive) {
                    ctx.warn("读取服务端终端流失败：${ex.message ?: ex.javaClass.simpleName}")
                }
            }
        }
        thread.isDaemon = true
        thread.name = "mc-testkit-pty-output"
        thread.start()
        return thread
    }

    /** 收尾一个进程及其后代（与 [stopProcessQuietly] 同口径：收尾本就穿透包装层按真 JVM 进程树进行）。 */
    private fun stopProcessTreeQuietly(ctx: TaskExecutionContext, process: Process, pidFile: File) {
        stopProcessQuietly(ctx, process, pidFile)
    }

    /** 收尾一个进程及其后代（已持有追踪器的路径直接复用，不重复查表）。 */
    private fun stopProcessTreeQuietly(ctx: TaskExecutionContext, tracker: ServerProcessTracker, pidFile: File) {
        stopProcessQuietly(ctx, tracker, pidFile)
    }

    /** 只收尾进程树、不碰 pid 文件（shutdown hook 用；pid 文件由 finally 的收尾路径清理）。 */
    private fun destroyProcessTreeQuietly(ctx: TaskExecutionContext, process: Process) {
        try {
            val tracker = trackerOf(process)
            if (tracker.isServerAlive()) {
                // 树收尾先温和：真 JVM 有机会跑关服钩子；超时再强杀（见 destroyProcessQuietly 的升级）
                tracker.destroyTree()
                if (!tracker.awaitTreeGone(10) && tracker.isServerAlive()) {
                    tracker.destroyTreeForcibly()
                }
            }
        } catch (ex: Exception) {
            ctx.warn("收尾进程树时异常（已忽略）：${ex.message}")
        } finally {
            untrackServerProcess(process)
        }
    }

    /**
     * 集群 serve：N 后端 + 代理整套挂起，真人经代理 `/server` 切服手测。复用 集群编排
     * （`startClusterProxyBackground` / `awaitPortOpen`）+ 持久手测 serve serve 挂起 / 三重收尾；各后端桩经哨兵空闲。
     */
    private fun registerClusterServeTasks(
        project: Project,
        ctx: TaskExecutionContext,
        topology: Topology,
        serve: ServeSpec,
        mavenSources: MavenCoordinateSources,
    ) {
        val clusterBackends = serve.backendRefs.map { name -> topology.backends.first { it.name == name } } // 已校验存在
        val proxy = topology.proxies.first { it.name == serve.via } // 集群 serve 必有 via 且已校验路由覆盖
        val stopName = McTestkitTaskNames.stopServe(serve.name)
        // 可选 bot（serve 人机混场）的 key：停任务据此停掉本次构建起的 bot，之前的构建留下的按进程台账收尾
        val botKeys = BotProcessPlanner.expand(serve.name, serve.botSpecs).map { it.key }

        registerTask(project, stopName, ownsRunOutput = false) { task ->
            task.group = SERVE_TASK_GROUP
            task.description =
                "停止集群 serve「${serve.name}」的全部后端、代理 ${proxy.name}${if (botKeys.isNotEmpty()) " 与机器人" else ""}（按进程监管、pid 文件与进程台账收尾）"
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                val layout = ctx.layout
                stopOwnedBots(ctx, botKeys)
                val summary = stopTrackedProcesses(
                    layout.resultsDir,
                    clusterBackends.map { layout.clusterBackendPidFile(it.name) } + layout.proxyPidFile(proxy.name),
                    ctx::info,
                    owned = ctx::ownsProcess,
                )
                reportStopOutcome(
                    ctx,
                    summary,
                    clusterBackends.map { it.port } + proxy.port,
                    "上一轮残留进程仍占端口。serve 挂住期间最易被强杀（关终端 / 杀 daemon），" +
                        "那时它的 pid 文件会随运行目录清理丢失，只能按端口手工清理",
                )
            }
        }

        registerTask(project, McTestkitTaskNames.serve(serve.name)) { task ->
            task.group = SERVE_TASK_GROUP
            task.description =
                "持久起集群 serve「${serve.name}」：${clusterBackends.size} 后端 + 代理 ${proxy.name}" +
                (if (serve.botSpecs.isNotEmpty()) " + ${botKeys.size} bot" else "") + "，真人经代理 /server 切服手测（Ctrl+C 停）"
            // 收尾：回写持久运行库缓存（集群 serve 同样 prepare 了各后端运行目录，退出时收尾）
            finalizeWithRuntimeCacheSync(task)
            if (serve.botSpecs.isNotEmpty()) {
                task.dependsOn(McTestkitTaskNames.NPM_INSTALL_BOT)
            }
            task.doLast {
                // 动作闭包只捕获可序列化上下文快照（不含 Project），兼容 Gradle 配置缓存
                serveClusterForeground(ctx, clusterBackends, proxy, serve.name, serve.botSpecs, mavenSources, serve.attachConsole)
            }
        }
    }

    /**
     * 集群 serve 任务体（集群 serve）：每后端独立运行目录 prepare + 代理模式 + 后台起（哨兵桩空闲）→ 后台起集群代理
     * → 等全部端口就绪打印连接信息 → **阻塞挂住**（等代理进程，某后端宕仍挂便于看 fallback）到手动停 → 三重收尾。
     */
    private fun serveClusterForeground(
        ctx: TaskExecutionContext,
        clusterBackends: List<ResolvedBackend>,
        proxy: ResolvedProxy,
        serveName: String,
        botSpecs: List<BotSpec> = emptyList(),
        mavenSources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
        attachConsole: Boolean = false,
    ) {
        val layout = ctx.layout
        val proxyLogFile = File(layout.proxyRunDir, "${proxy.name}.log")
        val runtime = preflightRuntimeForTask(ctx, clusterBackends, listOf(proxy), mavenSources)
        val backendProcesses = LinkedHashMap<String, Process>()
        var proxyProcess: Process? = null
        var logTail: Thread? = null
        var consolePump: Thread? = null
        var attach: ServeAttachConsole? = null
        val botProcesses = mutableListOf<BotProcessHandle>()
        // Ctrl+C / JVM 退出兜底（执行期创建，不进配置缓存序列化图；ctx 可序列化）
        val shutdownHook = Thread {
            attach?.stop()
            botProcesses.forEach { destroyBotQuietly(ctx, it) }
            backendProcesses.values.forEach { destroyProcessQuietly(ctx, it) }
            proxyProcess?.let { destroyProcessTreeQuietly(ctx, it) }
        }
        Runtime.getRuntime().addShutdownHook(shutdownHook)
        try {
            // ⓪ 端口预检：同一轮内后端与代理端口撞车由拓扑解析期拦截，此处拦的是**跨轮次残留进程**占端口
            //    （持久 serve 挂住时间最长，最易留下未收尾进程；见 requirePortsAvailable）
            requirePortsAvailable(
                clusterBackends.map { PortTarget(it.port, "集群后端 ${it.name}") } +
                    PortTarget(proxy.port, "集群代理 ${proxy.name}"),
                stopTaskName = McTestkitTaskNames.stopServe(serveName),
            )
            // ⓪' 附加控制台（可选）：目标进程是**代理**（集群 serve 的真人入口与命令落点都是代理）
            val attachEnabled = resolveAttachConsole(ctx, attachConsole)
            // ① 每后端独立运行目录 prepare + 代理模式配置 + 后台起（哨兵场景使桩空闲）
            clusterBackends.forEach { backend ->
                val runDir = layout.clusterBackendRunDir(backend.name)
                prepareRunDirectory(
                    ctx,
                    backend,
                    runDir,
                    runtime.backends.getValue(backend.name),
                    opNames = BotProcessPlanner.opUsernames(serveName, botSpecs),
                )
                if (proxy.platform == ProxyPlatform.VELOCITY) {
                    BackendVelocityConfig.apply(runDir, backend.version)
                } else {
                    BackendBungeeCordConfig.apply(runDir, backend.version)
                }
                backendProcesses[backend.name] = startServeClusterBackend(
                    ctx,
                    backend,
                    runDir,
                    mavenSources,
                    commandSenders = BotProcessPlanner.commandSenders(serveName, botSpecs),
                )
            }
            // ② 后台起集群代理（单 listener + N 具名 server，供真人 /server 切换）
            proxyProcess = startClusterProxyBackground(
                ctx,
                proxy,
                clusterBackends,
                runtime.proxies.getValue(proxy.name),
                sources = mavenSources,
                pty = attachEnabled,
            )
            // ②' PTY 模式：代理 stdout 是终端流，先接上输出泵（落日志 + 推给附加控制台）再等就绪
            if (attachEnabled) {
                attach = startAttachConsole(ctx, proxyProcess, proxyLogFile)
            }
            // ③ 就绪门：等全部后端 + 代理端口可连
            clusterBackends.forEach { awaitPortOpen(ctx, it.port, "集群后端 ${it.name}") }
            awaitPortOpen(ctx, proxy.port, "集群代理 ${proxy.name}")
            // ④ 打印连接信息（连代理端口、/server 切换目标）
            ctx.info(
                "✅ serve「$serveName」集群已就绪：请用 Minecraft ${clusterBackends.first().version} 客户端连接 127.0.0.1:${proxy.port}" +
                    "（经代理 ${proxy.name}），可 /server 切换：${clusterBackends.joinToString(", ") { it.name }}。" +
                    "。停止：本终端 Ctrl+C，或另跑 ./gradlew ${McTestkitTaskNames.stopServe(serveName)}",
            )
            ctx.info("可直接在本终端输入**代理**控制台命令（如 end / glist / send <玩家> <服>），回车即发往代理 ${proxy.name}；切服另用游戏内 /server；Tab 补全命令、↑/↓ 调历史。")
            attach?.printHint(ctx)
            // ⑤ 可选起 bot（serve 人机混场）：经代理端口、CLUSTER_BACKENDS 下发 /server 切换目标（每个 bot 都能切），
            //    协议版本固定为后端版本；把环境驱到某状态但**不**据结果文件收尾——挂住人机混场。
            if (botSpecs.isNotEmpty()) {
                botProcesses += launchBots(
                    ctx,
                    serveName,
                    botSpecs,
                    backendVersion = clusterBackends.first().version,
                    backendPort = proxy.port,
                    protocolVersion = ProxyProtocolVersion.forBackend(clusterBackends.first().version),
                    lifetimeMs = null,
                    sharedExtraEnv = mapOf(
                        McTestkitEnv.CLUSTER_BACKENDS to clusterBackends.joinToString(",") { it.name },
                    ),
                )
                ctx.info("集群 serve「$serveName」已起 ${botProcesses.size} 个 bot（人机混场，不判定）")
            }
            // ⑥ 控制台接线：抓代理命令表（BungeeCord / Velocity 的控制台没有 help，会如实退化为只用历史）
            //    → 回放起服日志 → 跟随新日志 → 收终端输入（只 serve 接，E2E 自动化不接）
            val console = startServeConsole(
                ctx = ctx,
                serveName = serveName,
                logFile = proxyLogFile,
                target = proxyProcess,
                logLabel = proxy.name,
            )
            logTail = console.logTail
            consolePump = console.consolePump
            // ⑦ 阻塞挂住：等代理进程退出（代理是真人入口；某后端宕仍挂着便于看崩溃接管 fallback）
            proxyProcess.waitFor()
            ctx.info("serve「$serveName」集群代理已退出，收尾。")
        } finally {
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
            attach?.stop()
            logTail?.interrupt()
            consolePump?.interrupt()
            // 三重收尾兜底：bot（自停兜底 + 按 pid）+ 全部后端 + 代理，删 pid
            botProcesses.forEach { destroyBotQuietly(ctx, it) }
            if (botSpecs.isNotEmpty()) stopBots(ctx, serveName, botSpecs)
            backendProcesses.forEach { (name, proc) -> stopProcessQuietly(ctx, proc, layout.clusterBackendPidFile(name)) }
            proxyProcess?.let { stopProcessTreeQuietly(ctx, it, layout.proxyPidFile(proxy.name)) }
        }
    }

    /** 后台起一个集群 serve 后端：下发哨兵场景使桩空闲 + BACKEND_NAME；pid 落结果目录供收尾。不下发 RESULT_FILE。 */
    private fun startServeClusterBackend(
        ctx: TaskExecutionContext,
        backend: ResolvedBackend,
        runDir: File,
        sources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
        commandSenders: List<String> = emptyList(),
    ): Process {
        val layout = ctx.layout
        val jar = resolveBackendJar(ctx, backend, sources)
        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = runDir,
            key = backend.name,
            jvmArgs = backendJvmArgs(ctx, backend),
            serverArgs = backendServerArgs(backend.version),
            environment = mergeNodeEnvironment(
                backend.environment,
                mapOf(
                    McTestkitEnv.SCENARIO to McTestkitContract.SERVE_SCENARIO_ID,
                    McTestkitEnv.BACKEND_NAME to backend.name,
                ) + ctx.commandChannelEnv(commandSenders),
            ),
            javaPath = resolveBackendJava(ctx, backend),
            logger = { ctx.info(it) },
        )
        recordProcessedPid(
            ctx,
            layout.clusterBackendPidFile(backend.name),
            "$LEDGER_KEY_BACKEND/${backend.name}",
            process,
            backend.port,
        )
        // 启动即建真 JVM 追踪（包装还活着时快照子孙），供收尾穿透包装层
        trackServerProcess(process, backend.name)
        ctx.info("已起集群 serve 后端 ${backend.name} pid=${process.pid()} 端口=${backend.port}（桩空闲、不判定）")
        return process
    }

    // ── 任务体的实际副作用实现（均在 doLast 内被调用，配置期不执行）──

    /**
     * 使用已预检资源准备后端运行目录，避免目录清理后才发现其它节点资源缺失。
     *
     * @param opNames 本后端起服前要提为原版 OP 的 bot 用户名（ADR-0027；空表示不提权）。
     *   由各编排路径按自己的 bot 声明派生后传入，本函数不推导用户名。
     */
    private fun prepareRunDirectory(
        ctx: TaskExecutionContext,
        backend: ResolvedBackend,
        runDir: File,
        resources: BackendRuntimeResources,
        opNames: List<String> = emptyList(),
    ) {
        ctx.layout.resultsDir.mkdirs()
        val persistent = ctx.layout.isPersistentBackendRunDir(backend.name)
        if (persistent) {
            ctx.info("后端 ${backend.name} 使用持久运行目录（不清空，世界与插件数据保留）：${runDir.absolutePath}")
        }
        stageBackendRuntime(
            runDir,
            backend,
            // 只把「本后端要提权的用户名」并入资源，不改动预检结果里的模板 / 依赖插件
            resources.copy(opNames = opNames),
            cache = if (persistent) null else BackendRuntimeCache(ctx.layout, backend, ctx::readEnv),
            persistent = persistent,
        ) { ctx.info(it) }
        if (!persistent) ctx.outputService.get().preparedBackends.add(runDir)
    }

    /**
     * 前台起后端：provision 解析 jar → ServerLauncher 起子进程 → 等待自停（桩跑完关服）。
     *
     * 后端 BungeeCord 模式配置（经代理必需）由调用方在起后端前另行 [BackendBungeeCordConfig.apply]，
     * 本函数只负责"起后端 + 等自停"，不掺配置逻辑。
     *
     * 起服前做端口预检（见 [requirePortsAvailable]）：本函数是「前台起后端」的唯一入口，在此设闸可让
     * 所有调用方（直连 e2e / 经代理）自动获得保护，不必各自复制。
     *
     * 后端起来后登记进程台账：构建被强杀时它会比构建活得久，[McTestkitTaskNames.STOP_PROCESSES] 据此按身份收掉它。
     * 任务被取消（等待线程被中断）或等待途中出错时，`finally` 连同子进程一起收掉后端，不留到下一次构建。
     *
     * @param resultTimeoutSeconds 等桩写出结果文件的上限（场景的 `resultTimeoutSeconds`）。
     * @param stopTaskName 端口被占时报错文案里建议执行的收尾任务名；直连场景没有配套的停任务，默认给
     *   [McTestkitTaskNames.STOP_PROCESSES]。
     */
    private fun runBackendForeground(
        ctx: TaskExecutionContext,
        backend: ResolvedBackend,
        scenario: String,
        resultTimeoutSeconds: Long,
        sources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
        stopTaskName: String? = McTestkitTaskNames.STOP_PROCESSES,
        sharedMcbot: Boolean = false,
        onBackendReady: (() -> Unit)? = null,
        recordEnv: Map<String, String> = emptyMap(),
        commandSenders: List<String> = emptyList(),
    ) {
        val layout = ctx.layout
        val runDir = layout.backendRunDir(backend.name)
        requirePortsAvailable(listOf(PortTarget(backend.port, "后端 ${backend.name}")), stopTaskName = stopTaskName)
        // 起服前清掉上轮结果：直连与经代理共用同一个 <场景>.properties，而 prepare 一次构建只跑一次。
        // 少了这一步，同一条命令里的第二个入口一进轮询就看到上一个入口写下的旧文件，直接读成 PASS。
        ctx.clearResult(scenario)
        val jar = resolveBackendJar(ctx, backend, sources)
        // 桩↔编排交接：下发场景与结果文件绝对路径（= verify 读取处），桩据此选场景并写到对齐位置
        val resultFilePath = File(layout.resultsDir, McTestkitResultFile.fileName(scenario)).absolutePath
        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = runDir,
            key = backend.name,
            jvmArgs = backendJvmArgs(ctx, backend),
            serverArgs = backendServerArgs(backend.version),
            environment = mergeNodeEnvironment(
                backend.environment,
                mapOf(
                    McTestkitEnv.SCENARIO to scenario,
                    McTestkitEnv.RESULT_FILE to resultFilePath,
                    McTestkitEnv.BACKEND_NAME to backend.name,
                ) + recordEnv + ctx.commandChannelEnv(commandSenders),
            ),
            javaPath = resolveBackendJava(ctx, backend),
            logger = { ctx.info(it) },
        )
        val pidFile = provisionPidFile(runDir, backend.name)
        recordProcessedPid(ctx, pidFile, "$LEDGER_KEY_BACKEND/${backend.name}", process, backend.port)
        // 穿透包装层追踪真 JVM：判活与收尾都按进程树口径，不拿「直接子进程存活」当判据。
        // 否则包装（PTY 分配器 / 引导层）退出而真 JVM re-parent 仍在 boot 时，会被误判早夭、且真 JVM 漏杀占端口。
        val tracker = trackServerProcess(process, backend.name)
        try {
            // 分阶段拉起点：后端端口可连（≈服务端就绪）后回调，供 launchAfterReady driver 此刻起跑。
            // 判据与集群路径就绪门同源（awaitPortOpen）：端口迟迟不开等满上限即中文失败收尾。
            if (onBackendReady != null) {
                awaitPortOpen(ctx, backend.port, "后端 ${backend.name}", process = process)
                if (sharedMcbot) {
                    val report = File(resultFilePath)
                    withRoleFailureGrace({ report.isFile || !tracker.isServerAlive() }, onBackendReady)
                } else {
                    onBackendReady()
                }
            }
            // 等被测后端跑完：以「桩写出结果文件」为权威完成信号（结果文件是真源，见 verify/），
            // 而非死等 JVM 退出——真实后端的依赖（数据源 / Redis 连接池等非守护线程）常使 JVM 在
            // Bukkit.shutdown 后仍不退出。结果出现后给一小段优雅自停窗口，仍不退则强杀，避免空等到超时。
            //
            // 活性判据是「真 JVM（进程树）是否还活着」，与 boot 是否完成解耦：包装退出但真 JVM 仍在 boot
            // 时不判早夭，继续等结果文件直到 resultTimeoutSeconds。
            val resultFile = File(layout.resultsDir, McTestkitResultFile.fileName(scenario))
            val deadlineMs = System.currentTimeMillis() + resultTimeoutSeconds * 1000L
            while (tracker.isServerAlive() && !resultFile.exists() && System.currentTimeMillis() < deadlineMs) {
                Thread.sleep(2000)
            }
            if (resultFile.exists() && tracker.isServerAlive()) {
                // 结果已写出：给优雅自停窗口；到时仍活则强杀整棵树（非守护线程卡住 JVM 时不空等到超时）
                if (!tracker.awaitTreeGone(BACKEND_SELF_STOP_GRACE_SECONDS) && tracker.isServerAlive()) {
                    ctx.info(
                        "后端 ${backend.name} 结果已写出，但 JVM 未在 ${BACKEND_SELF_STOP_GRACE_SECONDS}s 内自停" +
                            "（常因依赖连接池非守护线程），强制结束，不影响结果判定。",
                    )
                    tracker.destroyTreeForcibly()
                    tracker.awaitTreeGone(15)
                }
            }
            if (!resultFile.exists()) {
                if (tracker.isServerAlive()) tracker.destroyTreeForcibly()
                throw GradleException(
                    "后端 ${backend.name} 在 ${resultTimeoutSeconds}s 内未写出结果文件" +
                        "（桩可能未正常收尾 / 启动失败；场景本身要跑更久时调大 resultTimeoutSeconds）；已强制结束。",
                )
            }
        } finally {
            stopProcessTreeQuietly(ctx, tracker, pidFile)
        }
    }

    /**
     * 常驻批量任务体：起服一次 → 逐场景循环{清结果→起 bot→等结果→收集→停 bot→清场} → 停服一次。
     *
     * 与 `runBackendForeground` 的本质区别：结果文件出现**不再**意味着「可以杀服」，只意味着
     * 「这一场景判定完」；进程树收尾延迟到全部成员跑完（或中止）后统一执行一次。
     * `runBackendForeground` 是单场景模型，逐字节保留——批量是它之外的独立方法（加法非破坏）。
     *
     * 收尾结构的两个刻意决策：
     * 1. `stopProcessTreeQuietly` 在内层 finally——即使中途某场景超时抛出，服务端也被统一收掉。
     *    批量里杀服的唯一时机是循环结束 / 中止，与单场景车道「结果出现即杀」的时机不同。
     * 2. `checkRunHealthy()` 放在进程收尾之后、after 钩子之前（与集群路径同位置同理由）：
     *    输出越限判本次执行不可信，即使结果文件全 PASS。
     */
    private fun runBatchForever(
        ctx: TaskExecutionContext,
        batch: top.wcpe.mc.testkit.dsl.BatchSpec,
        members: List<ScenarioSpec>,
        backend: ResolvedBackend,
        mavenSources: MavenCoordinateSources,
        beforeHooksUnion: List<ScenarioHook>,
        afterHooksUnion: List<ScenarioHook>,
        batchHookCtx: HookContext,
    ) {
        val layout = ctx.layout
        val runDir = layout.backendRunDir(backend.name)
        val allBotKeys = members.flatMap { BotProcessPlanner.expand(it.name, it.botSpecs).map { p -> p.key } }
        // ops.json 与 CMD_SENDERS 都是起服期一次性注入的静态名单，必须覆盖逐场景轮换的全部 bot 身份
        val opNamesUnion = members.flatMap { BotProcessPlanner.opUsernames(it.name, it.botSpecs) }.distinct()
        val sendersUnion = members.flatMap { BotProcessPlanner.commandSenders(it.name, it.botSpecs) }.distinct()
        val currentBots = mutableListOf<BotProcessHandle>()
        // 场景名 → 失败/缺席原因（聚合判定用）；LinkedHashMap 保持发现顺序，末尾报错按执行序列出
        val failures = LinkedHashMap<String, String>()
        var backendProcess: Process? = null
        try {
            // 开跑前健康检查放进 try 块开头（同集群路径注释：前置钩子起的资源泄漏防护——
            // 若此刻因监管判失败而抛出，外层 finally 的 after 钩子仍能收尾那些依赖）
            ctx.checkRunHealthy()
            val runtime = preflightRuntimeForTask(ctx, listOf(backend), mavenSources = mavenSources)
            layout.resultsDir.mkdirs()
            requirePortsAvailable(
                listOf(PortTarget(backend.port, "常驻批量后端 ${backend.name}")),
                stopTaskName = McTestkitTaskNames.stopBatch(batch.name),
            )
            // ① prepare 一次（不动既有 prepareE2e<Key> 任务；批量体内的 prepare 与集群同型）
            prepareRunDirectory(ctx, backend, runDir, runtime.backends.getValue(backend.name), opNames = opNamesUnion)
            // ② 批量级 before 钩子（一次，配对语义见 registerBatchTask 的钩子注释）
            runBeforeHooks(ctx, beforeHooksUnion, batchHookCtx)
            // ③ 起服一次：env 下发 PERSISTENT_BATCH + 首场景交接 + 命令通道双闸（senders 并集）
            val first = members.first()
            backendProcess = startBatchBackendOnce(ctx, backend, runDir, first, mavenSources, sendersUnion)
            val tracker = trackerOf(backendProcess)
            val pidFile = layout.clusterBackendPidFile(backend.name)
            // 场间清场钩子的进程监管寿命（逐迭代新建 HookContext 时传入）：批量级，覆盖逐场景等待 + 沉降总和
            val hookLifetimeMs = batchLifetimeMs(batch, members)
            try {
                // ④ 确定性就绪门（与集群同款 awaitPortOpen；守进程等，早夭即报）
                awaitPortOpen(ctx, backend.port, "常驻批量后端 ${backend.name}", process = backendProcess)
                // ⑤ 逐场景循环
                members.forEachIndexed { index, scenario ->
                    if (failures.isNotEmpty() && !batch.continueOnFail) {
                        ctx.warn("常驻批量「${batch.name}」因 continueOnFail=false 中止，跳过剩余 ${members.size - index} 个场景")
                        return@forEachIndexed
                    }
                    runBatchOneScenario(ctx, batch, scenario, backend, index == 0, tracker, failures, currentBots, hookLifetimeMs)
                }
            } finally {
                // ⑥ 停服一次（批量结束 / 中止的统一收尾点；runBackendForeground 里「结果出现即杀」的逻辑不进这里）
                try {
                    currentBots.forEach { destroyBotQuietly(ctx, it) }
                    stopOwnedBots(ctx, allBotKeys)
                    stopProcessTreeQuietly(ctx, tracker, pidFile)
                    ctx.checkRunHealthy()
                } finally {
                    // ⑦ 批量级 after 钩子配对执行（必执行，同集群路径注释——进程收尾 / 健康判定
                    //    抛异常也不跳过外部依赖收尾）
                    runAfterHooks(ctx, afterHooksUnion, batchHookCtx)
                }
            }
        } finally {
            // backendProcess 句柄路径的兜底（startBatchBackendOnce 抛在中途时的防泄漏双保险；
            // 正常路径已被内层 finally 收尾，此处是幂等 no-op）
            backendProcess?.let { runCatching { destroyProcessTreeQuietly(ctx, it) } }
        }
        // ⑧ 汇总判定（收尾之后）：任一成员失败 / 缺席即任务失败，报全部明细。
        //    一条报错列全部明细——批量场景多，逐个任务失败会让用户重跑 N 次才看全。
        if (failures.isNotEmpty()) {
            val detail = failures.entries.joinToString("\n") { (name, why) -> "  - $name：$why" }
            throw GradleException("常驻批量「${batch.name}」${failures.size}/${members.size} 个场景未通过：\n$detail")
        }
        ctx.info("常驻批量「${batch.name}」全部 ${members.size} 个场景通过（一次起停）")
    }

    /**
     * 后台起常驻批量后端（一次）：下发 PERSISTENT_BATCH + 首场景 SCENARIO/RESULT_FILE + 命令通道双闸。
     *
     * 为什么不复用 [startBackendBackground]：它把 scenario/resultFile 作为必传参数且不注入
     * PERSISTENT_BATCH，给它加参数会牵动集群调用点——加法原则下新方法更干净；两者主体高度相似
     * 是有意的（对照可读）。
     */
    private fun startBatchBackendOnce(
        ctx: TaskExecutionContext,
        backend: ResolvedBackend,
        runDir: File,
        firstScenario: ScenarioSpec,
        sources: MavenCoordinateSources,
        commandSenders: List<String>,
    ): Process {
        val layout = ctx.layout
        val jar = resolveBackendJar(ctx, backend, sources)
        val firstResultFile = File(layout.resultsDir, McTestkitResultFile.fileName(firstScenario.name))
        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = runDir,
            key = backend.name,
            jvmArgs = backendJvmArgs(ctx, backend),
            serverArgs = backendServerArgs(backend.version),
            environment = mergeNodeEnvironment(
                backend.environment,
                mapOf(
                    McTestkitEnv.SCENARIO to firstScenario.name,
                    McTestkitEnv.RESULT_FILE to firstResultFile.absolutePath,
                    McTestkitEnv.BACKEND_NAME to backend.name,
                    McTestkitEnv.PERSISTENT_BATCH to "true",
                ) + ctx.commandChannelEnv(commandSenders),
            ),
            javaPath = resolveBackendJava(ctx, backend),
            logger = { ctx.info(it) },
        )
        recordProcessedPid(ctx, layout.clusterBackendPidFile(backend.name), "$LEDGER_KEY_BACKEND/${backend.name}", process, backend.port)
        // 启动即建真 JVM 追踪（包装还活着时快照子孙），供就绪门 / 收尾穿透包装层判活与收尾
        trackServerProcess(process, backend.name)
        ctx.info("已启动常驻批量后端 ${backend.name} pid=${process.pid()} 端口=${backend.port}（首场景=${firstScenario.name}，桩常驻不关服）")
        return process
    }

    /**
     * 常驻批量循环的单场景迭代：清旧结果 → 起 bot → 等结果 → 收集判定（不抛）→ 停 bot → 场间清场。
     *
     * 判定结论写进 [failures]（PASS 不写），**绝不抛出**——中止语义由调用方按 continueOnFail 裁决。
     * 唯一例外是「结果文件超时缺席」：迟写污染风险下立即抛出中止整批（见 [awaitBatchScenarioResult]）。
     *
     * [isFirst] 只控制「不需要 rearm 沉降窗口」：首场景前没有「上一场景 finish 后的复位在途」，
     * 无需等沉降；首场景与后续场景在 bot 侧完全同构（统一走 rearm，重指到相同值是幂等 no-op）。
     */
    private fun runBatchOneScenario(
        ctx: TaskExecutionContext,
        batch: top.wcpe.mc.testkit.dsl.BatchSpec,
        scenario: ScenarioSpec,
        backend: ResolvedBackend,
        isFirst: Boolean,
        tracker: ServerProcessTracker,
        failures: LinkedHashMap<String, String>,
        currentBots: MutableList<BotProcessHandle>,
        batchLifetimeMs: Long,
    ) {
        val layout = ctx.layout
        val resultFile = File(layout.resultsDir, McTestkitResultFile.fileName(scenario.name))
        // a. 清旧结果（删不掉即抛，同 deleteStaleResult 严格口径——防旧文件被当本轮结果）
        ctx.clearResult(scenario.name)
        val iterBots = mutableListOf<BotProcessHandle>()
        try {
            // b. rearm 沉降窗口（首场景不需要——桩启动即该场景，无复位竞态）。
            //    【加固】落地（rearm 内联复位）后该窗口退化为纯保险丝（保留默认无害，可配 0）。
            if (!isFirst && batch.rearmSettleSeconds > 0) {
                Thread.sleep(batch.rearmSettleSeconds * 1000L)
            }
            // c. 起该场景全部 bot（重起进程即「跨场景重连」的最简落地；kernel 单次门不再是障碍——
            //    每一迭代都是全新 node 进程 + 全新玩家会话，bot 侧状态污染天然为零）。
            //    复用 launchScenarioBots，用其既有 sharedExtraEnv 参数注入批量三件套。
            iterBots += launchScenarioBots(
                ctx,
                scenario,
                backendVersion = backend.version,
                // 直连：bot 打后端端口（与直连车道一致）
                backendPort = backend.port,
                // 直连不固定协议版本（与直连车道一致）
                protocolVersion = null,
                sharedExtraEnv = mapOf(
                    McTestkitEnv.BATCH_SCENARIO to scenario.name,
                    McTestkitEnv.BATCH_RESULT_FILE to resultFile.absolutePath,
                    McTestkitEnv.BATCH_MODE to "true",
                ),
            )
            currentBots += iterBots
            // d. 等结果文件（守活 + 超时）；轮询口径照抄 runBackendForeground
            awaitBatchScenarioResult(ctx, resultFile, scenario, tracker)
            // e. 读取判定：PASS 收集成功日志；FAIL 记入 failures 不抛出（聚合语义）
            readBatchScenarioVerdict(ctx, scenario, failures)
        } finally {
            // f. 停该场景 bot（句柄精确停 + 按 key 双保险，同直连口径）
            iterBots.forEach { destroyBotQuietly(ctx, it) }
            currentBots.removeAll(iterBots)
            stopScenarioBots(ctx, scenario)
            // g. 场间清场钩子（隔离接缝）：在 bot 收净后、下一场景前执行；抛异常中止整批
            runBetweenHooks(ctx, batch, scenario, backend, batchLifetimeMs)
        }
    }

    /**
     * 轮询等某成员场景的结果文件写出（常驻批量循环内）。
     *
     * 与单场景车道的本质区别：服务端常驻，等待期间进程树死亡 = 桩 / 服务端崩溃（批量地基崩塌），
     * 必须立即中止整批；而单场景车道里「结果出现前进程退出」还可能是桩正常自停。
     *
     * 超时缺席必须中止整批而不是跳过：上一场景迟到的判定写**可能落在已被 rearm 的新结果文件上**
     * （污染后续场景结论），继续跑会得到不可信结果——宁可中止（用可用性换正确性，风险 R2）。
     */
    private fun awaitBatchScenarioResult(
        ctx: TaskExecutionContext,
        resultFile: File,
        scenario: ScenarioSpec,
        tracker: ServerProcessTracker,
    ) {
        ctx.info("常驻批量：等待场景 ${scenario.name} 的结果文件（上限 ${scenario.resultTimeoutSeconds}s）…")
        val deadlineMs = System.currentTimeMillis() + scenario.resultTimeoutSeconds * 1000L
        while (!resultFile.exists() && System.currentTimeMillis() < deadlineMs) {
            if (!tracker.isServerAlive()) {
                throw GradleException(
                    "常驻批量后端在等待场景 ${scenario.name} 结果期间死亡" +
                        "（桩常驻复用地基崩塌：服务端进程退出，后续场景无从判定）；将收尾全部进程。",
                )
            }
            Thread.sleep(2000)
        }
        if (!resultFile.exists()) {
            throw GradleException(
                "常驻批量场景 ${scenario.name} 在 ${scenario.resultTimeoutSeconds}s 内未写出结果文件" +
                    "（bot 未连上 / rearm 未生效 / 桩未判定）；中止整批以防迟写污染后续场景。",
            )
        }
    }

    /**
     * 读取某成员场景的判定并收集进 [failures]（不抛，聚合语义）。
     *
     * 用 [ResultReader.readLenient] 而非 [ResultReader.read]：批量要逐成员收集判定、末尾聚合报错，
     * 而不是首个 FAIL 就抛出。PASS 收集成功日志；FAIL / 缺席记入 failures，由 runBatchForever 末尾统一抛出。
     */
    private fun readBatchScenarioVerdict(ctx: TaskExecutionContext, scenario: ScenarioSpec, failures: LinkedHashMap<String, String>) {
        ctx.checkRunHealthy()
        val result = ResultReader.readLenient(ctx.layout.resultsDir, scenario.name)
        if (result.isPass) {
            ctx.info("常驻批量场景 ${scenario.name} PASS：${result.message}")
        } else {
            failures[scenario.name] = "status=${result.status.ifBlank { "<缺席>" }} ${result.message}".trim()
            ctx.warn("常驻批量场景 ${scenario.name} 未通过：${failures[scenario.name]}")
        }
    }

    /**
     * 执行常驻批量的场间清场钩子（隔离接缝）。
     *
     * 与 before/after 的失败语义不同：清场失败必须**中止整批**——在脏状态上继续跑后续场景得到的
     * 结论不可信（与超时缺席的中止理由同源）。因此这里不用 runAfterHooks 的「记 warn 继续」口径，
     * 而是让异常直接向上抛（runBatchOneScenario 的 finally 里调用，异常会中止整个批量循环）。
     *
     * HookContext 逐场景构造：scenarioName 是刚跑完的成员名而非批量名——钩子要知道自己在清哪一场的场，
     * 且 hook 日志 / pid 文件按场景名区分（`hook-<scenario>.log` 各场景独立，不互相覆盖）。
     * hookContext 每次迭代新建（它是廉价纯数据对象），不承担跨迭代状态。
     *
     * 注意：最后一迭代后也执行一次（统一执行更简单，消费方清场通常幂等；对「批量结束后服务端状态」
     * 也有意义，例如想保留干净现场给下一轮）。
     */
    private fun runBetweenHooks(
        ctx: TaskExecutionContext,
        batch: top.wcpe.mc.testkit.dsl.BatchSpec,
        scenario: ScenarioSpec,
        backend: ResolvedBackend,
        batchLifetimeMs: Long,
    ) {
        if (batch.betweenHooks.isEmpty()) return
        val iterCtx = hookContext(ctx, scenario.name, listOf(backend.name), null, batchLifetimeMs)
        iterCtx.attachOutputBudget(ctx.outputBudget())
        ctx.info("常驻批量：执行场间清场钩子（${batch.betweenHooks.size} 条，场景 ${scenario.name} 后）")
        batch.betweenHooks.forEach { it.run(iterCtx) }
    }

    /**
     * 只做单代理运行目录的 stage（清旧目录、铺框架配置、备平台模块），不起进程——
     * 返回代理实际使用版本。与集群 [stageClusterProxyRuntime] 同构：经代理任务把它与进程起动拆开，
     * 以便在「目录已铺好、进程未起」的窗口跑场景前钩子（钩子写入的接入配置 / 外部插件 jar
     * 不会被 stageProxyRuntime 的目录重建抹掉）。
     */
    private fun stageSingleProxyRuntime(
        ctx: TaskExecutionContext,
        proxy: ResolvedProxy,
        backend: ResolvedBackend,
        resources: ProxyRuntimeResources,
        proxyRunDir: File,
        localOnly: Boolean = false,
    ): String {
        val requestedVersion = proxyDownloadVersion(proxy, backend.version)
        stageProxyRuntime(
            proxyRunDir,
            resources,
            writeFrameworkConfiguration = {
                writeSingleProxyConfiguration(ctx, proxyRunDir, proxy, backend, localOnly)
            },
            preparePlatformRuntime = {
                provisionWaterfallModulesIfNeeded(ctx, proxy.platform, requestedVersion, proxyRunDir)
            },
            logger = { ctx.info(it) },
        )
        return requestedVersion
    }

    /**
     * 后台起代理：provision 解析代理 jar → ServerLauncher 起子进程。
     *
     * [preStagedVersion] 非空时跳过 stage（调用方已用 [stageSingleProxyRuntime] 铺好目录，
     * 通常为了在 stage 与起动之间插入场景前钩子）；为空时本函数自行 stage（serve 等无钩子的路径）。
     */
    private fun startProxyBackground(
        ctx: TaskExecutionContext,
        proxy: ResolvedProxy,
        backend: ResolvedBackend,
        resources: ProxyRuntimeResources,
        scenario: String? = null,
        sources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
        preStagedVersion: String? = null,
    ): Process {
        val layout = ctx.layout
        val proxyRunDir = layout.proxyRunDir
        val requestedVersion = preStagedVersion
            ?: stageSingleProxyRuntime(ctx, proxy, backend, resources, proxyRunDir)
        val jar = resolveNodeJar(ctx, proxy.platform.name.lowercase(), requestedVersion, proxy.mavenServer, sources)
        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = proxyRunDir,
            key = proxy.name,
            jvmArgs = proxyJvmArgs(ctx, proxy),
            environment = mergeNodeEnvironment(
                proxy.environment,
                scenario?.let {
                    mapOf(
                        McTestkitEnv.SCENARIO to it,
                        McTestkitEnv.RESULT_FILE to File(layout.resultsDir, McTestkitResultFile.fileName(it)).absolutePath,
                    )
                } ?: emptyMap(),
            ),
            javaPath = resolveProxyJava(ctx, proxy),
            logger = { ctx.info(it) },
        )
        // 代理同样登记进程台账（此前只写 pid 文件）。
        //
        // 少了台账这一路，e2e<Key>Via<Proxy> / 单 serve 经代理起的代理进程在 Gradle daemon 被强杀后
        // 会存活；而下一轮 stageProxyRuntime 会 deleteRecursively() 整个代理运行目录（pid 文件随之消失），
        // 台账里又没有记录 —— 代理永久占着代理端口，之后每轮都以 bind failed 失败。
        // 集群与压压测的代理早已走 recordProcessedPid，这里是同一件事漏了一处。
        recordProcessedPid(ctx, layout.proxyPidFile(proxy.name), "$LEDGER_KEY_PROXY/${proxy.name}", process, proxy.port)
        // 启动即建真 JVM 追踪（包装还活着时快照子孙），供收尾穿透包装层
        trackServerProcess(process, proxy.name)
        ctx.info("已启动代理 ${proxy.name} pid=${process.pid()} 监听端口=${proxy.port}（转发到后端 ${backend.name}:${backend.port}）")
        return process
    }

    /**
     * 起场景声明的全部 bot 进程（单场景多 bot）：按 [BotProcessPlanner.expand] 逐 plan 起进程。
     *
     * 进程数 >1 时**强制**下发唯一 `BOT_USERNAME`（末位合入，盖过消费方单值 override 以保证唯一）；
     * 同质复制（`count>1`）下发 `BOT_INDEX`（1..N）；并合入 [sharedExtraEnv]（如集群的 `CLUSTER_BACKENDS`，
     * 使每个 bot 都能经代理 `/server` 切换）。单 bot 时不强制 username（保留消费方 override，向后兼容）。
     *
     * **版本范围校验（多版本服务端拉起）**：[backendVersion] < 1.8（即 1.7.10）时跳过 bot 启动 + 日志告警，
     * 场景仍继续（不因无 bot 判 FAIL）。
     *
     * @return 全部已起进程（供调用方按需收尾；各自写了 `bot-<key>.pid` 并登记进程台账）。
     */
    internal fun launchScenarioBots(
        ctx: TaskExecutionContext,
        scenario: ScenarioSpec,
        backendVersion: String,
        backendPort: Int,
        protocolVersion: String?,
        sharedExtraEnv: Map<String, String> = emptyMap(),
    ): List<BotProcessHandle> =
        launchBots(
            ctx,
            scenario.name,
            scenario.botSpecs,
            backendVersion,
            backendPort,
            protocolVersion,
            lifetimeMs = scenarioProcessLifetimeMs(scenario),
            sharedExtraEnv = sharedExtraEnv,
        )

    /**
     * 场景内 bot / 钩子后台进程交给 run 进程监管的寿命上限（毫秒）。
     *
     * 监管期限只是兜底：编排最多等 `resultTimeoutSeconds`（压测先等 `stress.durationSeconds`）就会收尾这些进程，
     * 期限必须比它长，再留 [PROCESS_LIFETIME_SLACK_SECONDS] 覆盖起服、钩子与收尾；更短会抢在编排之前把仍在
     * 正常运行的 bot 判成 TIMEOUT。封顶 [RunOutputSupervisor.MAX_LIFETIME_MS]。
     */
    internal fun scenarioProcessLifetimeMs(scenario: ScenarioSpec): Long {
        val capSeconds = TimeUnit.MILLISECONDS.toSeconds(RunOutputSupervisor.MAX_LIFETIME_MS)
        val seconds = scenario.resultTimeoutSeconds.coerceAtMost(capSeconds) +
            (scenario.stressSpec?.durationSeconds ?: 0L).coerceIn(0L, capSeconds) +
            PROCESS_LIFETIME_SLACK_SECONDS
        return TimeUnit.SECONDS.toMillis(seconds.coerceAtMost(capSeconds))
    }

    /**
     * 常驻批量的钩子进程监管寿命上限（毫秒）：Σ每成员 resultTimeout + 每成员 rearmSettle + 宽限。
     *
     * 批量比单场景活得久（一次起停连续判定 N 个场景），直接复用单场景的 lifetime 会被监管误判
     * TIMEOUT——监管期限只是兜底，必须覆盖「逐场景等待 + 场间沉降」的总和再留宽限。
     * 封顶 [RunOutputSupervisor.MAX_LIFETIME_MS]（与 [scenarioProcessLifetimeMs] 同口径）。
     *
     * 注意：本值只喂给**钩子**进程监管；逐场景的 bot 只活在自己那一迭代里，仍用成员自己的
     * [scenarioProcessLifetimeMs]（场景粒度寿命正确，不需要批量级寿命）。
     */
    internal fun batchLifetimeMs(batch: top.wcpe.mc.testkit.dsl.BatchSpec, members: List<ScenarioSpec>): Long {
        val capSeconds = TimeUnit.MILLISECONDS.toSeconds(RunOutputSupervisor.MAX_LIFETIME_MS)
        val seconds = members.sumOf { it.resultTimeoutSeconds + batch.rearmSettleSeconds } +
            PROCESS_LIFETIME_SLACK_SECONDS
        return TimeUnit.SECONDS.toMillis(seconds.coerceAtMost(capSeconds))
    }

    /** [scenarioProcessLifetimeMs] 在编排自身等待之外留的宽限（秒）。 */
    internal const val PROCESS_LIFETIME_SLACK_SECONDS = 600L

    /**
     * driver 进程的唯一 key（日志 / pid / 台账基名）：`driver-<场景>`、多 driver 时追加
     * `-<role|index>`。场景名必带——结果目录一次构建可跑多场景，同名匿名 driver 会互相
     * 覆盖日志 / pid / 台账（复核发现的真实缺口）。
     */
    internal fun driverKey(scenario: ScenarioSpec, spec: DriverSpec, index: Int): String {
        val scenarioPart = scenario.name.replace(Regex("[^A-Za-z0-9_.-]"), "-")
        return when {
            spec.role != null -> "$scenarioPart-${spec.role}"
            scenario.driverSpecs.size == 1 -> scenarioPart
            else -> "$scenarioPart-${index + 1}"
        }
    }

    /**
     * 起一个场景的 driver 进程（driver 车道：真客户端 / 外部驱动与 bot 同口径生命周期）。
     *
     * 起在 launch<Key>Driver 任务里（服务端就绪之前），driver 自行重试等端口开放；
     * 「完成即退出」（如真客户端观测端口由开转关）由 driver 自己兑现，编排只负责场景收尾杀净。
     * 中途起失败时已起的先收掉再抛（同 [launchBots] 的防残留口径）。
     *
     * @param host driver 连接目标地址（直连为 127.0.0.1；经代理时为代理地址）。
     * @param port driver 连接目标端口（直连为后端端口；经代理为代理端口）。
     */
    private fun launchScenarioDrivers(
        ctx: TaskExecutionContext,
        scenario: ScenarioSpec,
        host: String,
        port: Int,
        backendName: String,
        staged: Boolean,
    ): List<BotProcessHandle> {
        val started = mutableListOf<BotProcessHandle>()
        try {
            scenario.driverSpecs.forEachIndexed { index, spec ->
                if (spec.launchAfterReady != staged) return@forEachIndexed
                val key = driverKey(scenario, spec, index)
                val workDir = spec.workDir?.takeIf { it.isNotBlank() }
                    ?.let { File(ctx.projectDir, it) }
                    ?: ctx.projectDir
                // 契约 env 在先、业务 env 在后：业务项可按场景需要覆盖同名片段（同 bot env 口径）
                val environment = mapOf(
                    McTestkitEnv.DRIVER_HOST to host,
                    McTestkitEnv.DRIVER_PORT to port.toString(),
                    McTestkitEnv.DRIVER_SCENARIO to scenario.name,
                    McTestkitEnv.DRIVER_BACKEND_NAME to backendName,
                    McTestkitEnv.DRIVER_ROLE to (spec.role ?: ""),
                    McTestkitEnv.DRIVER_RESULTS_DIR to ctx.layout.resultsDir.absolutePath,
                ) + spec.env + if (spec.recordEvidence) {
                    val recordDir = File(ctx.layout.resultsDir, "recordings")
                    mapOf(
                        McTestkitEnv.RECORD to "1",
                        McTestkitEnv.RECORD_DIR to recordDir.absolutePath,
                    )
                } else {
                    emptyMap()
                }
                val resolvedArgs = spec.args + spec.argsFiles.flatMap { argsFile ->
                    val file = File(ctx.projectDir, argsFile)
                    require(file.isFile) {
                        "场景 ${scenario.name} 的 driver「$key」声明的参数文件不存在：${file.absolutePath}" +
                            "（由构建期生成时请先跑生成它的任务）"
                    }
                    file.readLines()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                }
                started += DriverLauncher.launch(
                    key = key,
                    // 拓扑校验期已拦空白命令
                    command = spec.command!!,
                    args = resolvedArgs,
                    workDir = workDir,
                    environment = environment,
                    resultsDir = ctx.layout.resultsDir,
                    budget = ctx.outputBudget(),
                    lifetimeMs = scenarioProcessLifetimeMs(scenario),
                    logger = { ctx.info(it) },
                )
            }
        } catch (ex: Exception) {
            if (started.isNotEmpty()) {
                ctx.warn("有 ${started.size} 个 driver 已启动但后续 driver 启动失败，先收掉这些再报错")
                started.forEach { handle -> runCatching { handle.stop { ctx.info(it) } } }
            }
            throw ex
        }
        return started
    }

    /**
     * 停掉场景的全部 driver：先按该 driver 声明的 `killTimeoutSeconds` 给温和收尾窗口
     * （覆盖监管默认的短升级阈值），限时未退升级强杀——driver 可能正在落视觉证据，
     * 不打满窗口就强杀会截断证据文件。没起过或已自停的是安全 no-op。
     */
    private fun stopScenarioDrivers(ctx: TaskExecutionContext, scenario: ScenarioSpec) {
        val supervisor = ctx.runBudget().supervisor
        scenario.driverSpecs.forEachIndexed { index, spec ->
            val process = supervisor.stopLogWithGrace(
                driverLogFile(ctx.layout.resultsDir, driverKey(scenario, spec, index)),
                spec.killTimeoutSeconds * 1000,
            )
            if (process != null && !supervisor.awaitStopped(process, spec.killTimeoutSeconds * 1000)) {
                ctx.warn("driver「${driverKey(scenario, spec, index)}」在 ${spec.killTimeoutSeconds}s 收尾窗口后仍未退净")
            }
        }
    }

    /**
     * 起一组 bot 进程（单场景多 bot 多 bot 展开 + 每进程 env 装配；**场景与 serve 共用**，serve 人机混场）。
     *
     * 按 [BotProcessPlanner.expand] 逐 plan 起进程；进程数 >1 强制唯一 `BOT_USERNAME`、同质复制下发 `BOT_INDEX`、
     * 合入 [sharedExtraEnv]（如集群 `CLUSTER_BACKENDS`，使每个 bot 都能经代理 `/server` 切换）。
     *
     * **版本范围校验（多版本服务端拉起）**：[backendVersion] < 1.8（即 1.7.10）时跳过 bot 启动 + 日志告警，
     * 场景仍继续（不因无 bot 判 FAIL）。
     *
     * [lifetimeMs] 是各 bot 交给进程监管的寿命上限：场景取 [scenarioProcessLifetimeMs]，serve 人机混场传 null（随会话收尾）。
     */
    private fun launchBots(
        ctx: TaskExecutionContext,
        name: String,
        botSpecs: List<BotSpec>,
        backendVersion: String,
        backendPort: Int,
        protocolVersion: String?,
        lifetimeMs: Long?,
        sharedExtraEnv: Map<String, String> = emptyMap(),
    ): List<BotProcessHandle> {
        if (!MinecraftVersionGroup.isBotSupported(backendVersion)) {
            ctx.warn("$backendVersion 不支持 bot E2E，仅验服务端拉起（跳过 bot 启动）")
            return emptyList()
        }
        val plans = BotProcessPlanner.expand(name, botSpecs)
        // 每进程「追加 env」（唯一名 / 序号 / 共享 env）由纯函数装配，便于穷举单测
        val environments = BotProcessPlanner.extraEnvironments(plans, sharedExtraEnv)
        // 先累积到本地列表再返回：中途某个 bot 起失败时，已起的那些必须当场收掉。
        //
        // 原来直接 `map { launchBotProcess(...) }`：第 N 个抛异常时，前 N-1 个句柄随异常一起丢掉，
        // 而调用侧的 `botProcesses += launchBots(...)` 根本没执行到，finally 里的列表是空的
        // → 残留 node 进程继续重连服务端，干扰后续场景判定。压测的 launchStressBotsForServer 同型。
        val started = mutableListOf<BotProcessHandle>()
        try {
            plans.zip(environments).forEach { (plan, extraEnv) ->
                started += launchBotProcess(
                    ctx,
                    action = plan.action,
                    username = plan.username,
                    key = plan.key,
                    backendPort = backendPort,
                    protocolVersion = protocolVersion,
                    lifetimeMs = lifetimeMs,
                    extraEnv = extraEnv,
                )
            }
        } catch (ex: Exception) {
            if (started.isNotEmpty()) {
                ctx.warn("有 ${started.size} 个 bot 已启动但后续 bot 启动失败，先收掉这些再报错")
                started.forEach { handle ->
                    runCatching { handle.stop { ctx.info(it) } }
                }
            }
            throw ex
        }
        return started
    }

    /**
     * 停掉本次构建起的这些 bot（交给进程监管，先温和后强杀）。没起过或已自停的是安全 no-op；之前的构建留下的 bot
     * 由 stop 任务按进程台账核对身份后收尾（[stopTrackedProcesses]），bot 的 pid 文件只供排查，不交给只认 pid 的收尾路径。
     */
    private fun stopOwnedBots(ctx: TaskExecutionContext, keys: List<String>) {
        if (keys.isEmpty()) return
        val supervisor = ctx.runBudget().supervisor
        keys.forEach { supervisor.stopLog(botLogFile(ctx.layout.resultsDir, it)) }
    }

    /** 停掉场景的全部 bot，见 [stopOwnedBots]。 */
    private fun stopScenarioBots(ctx: TaskExecutionContext, scenario: ScenarioSpec) =
        stopBots(ctx, scenario.name, scenario.botSpecs)

    /** 按 plan key 停掉一组 bot（**场景与 serve 共用**，serve 人机混场），见 [stopOwnedBots]。 */
    private fun stopBots(ctx: TaskExecutionContext, name: String, botSpecs: List<BotSpec>) =
        stopOwnedBots(ctx, BotProcessPlanner.expand(name, botSpecs).map { it.key })

    /**
     * 起一个 bot 进程：env 由 [BotConnection] 建（含协议版本固定），[BotLauncher] 后台拉起。
     *
     * @param action 机器人场景分发动作（写入 `BOT_ACTION`，机器人内核据此分发）。
     * @param key 日志 / pid 唯一 key（`bot-<key>.log` / `bot-<key>.pid`，多 bot 时区分各进程）。
     * @return 已启动的进程（供调用方按需收尾）。
     */
    private fun launchBotProcess(
        ctx: TaskExecutionContext,
        action: String,
        username: String,
        key: String,
        backendPort: Int,
        protocolVersion: String?,
        lifetimeMs: Long?,
        extraEnv: Map<String, String> = emptyMap(),
    ): BotProcessHandle {
        val layout = ctx.layout
        val botDir = ctx.botDir
        val botScript = File(botDir, RunLayout.BOT_SCRIPT_RELATIVE)
        if (!botScript.isFile) {
            throw GradleException(
                "未找到机器人入口脚本：${botScript.absolutePath}。请把 template/bot 照抄到 $botDir（或用 -P$BOT_DIR_PROPERTY=<目录> 指定机器人目录）。",
            )
        }
        val connection = BotConnection(
            action = action,
            username = username,
            port = backendPort,
            version = protocolVersion,
        )
        // 业务 bot env（scenario { bot { env(...) } } 声明）作为追加项，可覆盖通用项
        val receiptFile = File(layout.resultsDir, "bot-$key.receipt.jsonl")
        val environment = connection.toEnvironment(
            extraEnvironment = extraEnv + mapOf(
                McTestkitEnv.BOT_RECEIPT_FILE to receiptFile.absolutePath,
                // console 命令通道令牌（与本 run 后端桩同一令牌；桩 fail-closed 鉴权）
                McTestkitEnv.CMD_TOKEN to ctx.commandChannelToken(),
            ),
            override = ctx::readEnv,
        )
        return BotLauncher.launch(
            context = BotProcessContext(botDir = botDir, botScript = botScript, resultsDir = layout.resultsDir),
            action = key,
            environment = environment,
            // 同一 run 的所有 bot 共享同一份预算：不因再次 launch 而重置
            budget = ctx.outputBudget(),
            lifetimeMs = lifetimeMs,
            logger = { ctx.info(it) },
        )
    }

    /** 只认结果文件判定（[ResultReader]）：缺失或失败抛中文错误，通过则打印 message。 */
    private fun verifyScenarioResult(ctx: TaskExecutionContext, scenario: String) {
        ctx.checkRunHealthy()
        val result = ResultReader.read(ctx.layout.resultsDir, scenario)
        ctx.checkRunHealthy()
        ctx.info("E2E 场景 $scenario 通过：${result.message}")
    }

    // ── 任务注册原语（用显式 Java API + Action，避免 kotlin-dsl 扩展在插件源里的重载歧义）──

    /**
     * 注册一个 [DefaultTask] 并配置之，返回 [TaskProvider]（懒注册：不立即创建任务）。
     *
     * 用「先 `register(name, type)` 再 `provider.configure(Action)`」两步式——避开 kotlin-dsl 扩展与
     * Gradle 多个 `register` 重载在插件 `src/main/kotlin` 里的解析歧义，显式可控。
     *
     * 统一声明 [outputsUpToDateWhenNever]：本插件任务全为副作用生命周期任务（起服 / 写运行目录 /
     * 收尾 / 回写缓存），不得因构建缓存或输入未变而跳过。
     *
     * [ownsRunOutput] 为 true 的任务开跑前接手结果目录的输出监管（[RunOutputService.attach]），开跑前与结束后
     * 都过健康检查。停进程、清理缓存、场景后钩子这类收尾任务传 false：不接手、不过健康检查，上一次构建
     * 没收好尾或本次已判失败时照样能跑，否则连收尾都做不了。
     */
    private fun registerTask(
        project: Project,
        name: String,
        ownsRunOutput: Boolean = true,
        preflightInBody: Boolean = false,
        configure: (Task) -> Unit,
    ): TaskProvider<DefaultTask> {
        val provider = project.tasks.register(name, DefaultTask::class.java)
        provider.configure(object : Action<DefaultTask> {
            override fun execute(task: DefaultTask) {
                outputsUpToDateWhenNever(task)
                val service = runOutputService(project)
                task.usesService(service)
                // preflightInBody 为 true 时不在 doFirst 做开跑前健康检查——那是 try/finally 之外的拦截点，
                // 一旦抛错整个 doLast（含收尾外部依赖的 finally 钩子）都不会执行。改由任务体 try 块开头
                // 显式 checkRunHealthy（见各场景路径），把拦截转化为体内异常，收尾钩子的 finally 仍能执行。
                if (ownsRunOutput && !preflightInBody) {
                    val results = layoutOf(project).resultsDir
                    task.doFirst {
                        service.get().attach(results)
                        service.get().checkHealthy()
                    }
                }
                configure(task)
                if (ownsRunOutput) task.doLast { service.get().checkHealthy() }
            }
        })
        return provider
    }

    private fun runOutputService(project: Project): Provider<RunOutputService> =
        project.gradle.sharedServices.registerIfAbsent(RUN_OUTPUT_SERVICE, RunOutputService::class.java) {}

    /**
     * 注册一个 [Exec] 任务并配置之，返回 [TaskProvider]（两步式，理由同 [registerTask]）。
     *
     * Exec 任务（npm install）不起 bot / 钩子进程、不写结果目录，不接手输出监管。
     */
    private fun registerExec(
        project: Project,
        name: String,
        configure: (Exec) -> Unit,
    ): TaskProvider<Exec> {
        val provider = project.tasks.register(name, Exec::class.java)
        provider.configure(object : Action<Exec> {
            override fun execute(task: Exec) {
                outputsUpToDateWhenNever(task)
                configure(task)
            }
        })
        return provider
    }

    /**
     * 声明副作用任务永不因「输出未变」跳过（兼容消费方开启 `--build-cache`）。
     *
     * e2e / serve / stop / sync 等任务无稳定可缓存产物，类型亦非 `@CacheableTask`；
     * 本声明额外钉死「不得 UP-TO-DATE」。若未来误改任务类型，构建缓存兼容集成测试会拦。
     */
    private fun outputsUpToDateWhenNever(task: Task) {
        task.outputs.upToDateWhen { false }
    }

    // ── 小工具 ──

    /** 解析场景运行于哪个后端：显式 `backend =` 引用 > 首个声明的后端（单后端默认）。 */
    private fun resolveScenarioBackend(topology: Topology, scenario: ScenarioSpec): ResolvedBackend {
        val ref = scenario.backend
        if (ref != null) {
            return topology.backends.firstOrNull { it.name == ref }
                ?: throw GradleException(
                    "mcTestkit 场景「${scenario.name}」引用的后端「$ref」不存在（应在 TopologyResolver 已拦截）。",
                )
        }
        return topology.backends.firstOrNull()
            ?: throw GradleException(
                "mcTestkit 场景「${scenario.name}」无可用后端：请用 backend(\"...\") 至少声明一个后端。",
            )
    }

    /** 用 Gradle `project` 解析三个根目录构造 [RunLayout]（不写死本机绝对路径）。 */
    private fun layoutOf(project: Project): RunLayout = RunLayout(
        buildDir = project.layout.buildDirectory.get().asFile,
        gradleUserHome = project.gradle.gradleUserHomeDir,
        rootDir = project.rootProject.projectDir,
    )

    /**
     * 一次性预检任务涉及的全部节点模板、代理插件与后端 dependencies（执行期 env 经 [TaskExecutionContext.readEnv]）。
     *
     * Maven 坐标在**这里**（执行期）才落成 jar：逐个坐标解析失败即抛中文错误（[resolveMavenCoordinates]），
     * 解析成功的结果注入 [preflightNodeRuntime] 与路径 / 环境变量声明合并校验。坐标声明为空时零开销。
     */
    private fun preflightRuntimeForTask(
        ctx: TaskExecutionContext,
        backends: List<ResolvedBackend>,
        proxies: List<ResolvedProxy> = emptyList(),
        mavenSources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
    ): NodeRuntimePreflight = preflightNodeRuntime(
        projectDirectory = ctx.projectDir,
        dependencies = ctx.dependencies,
        resolvedCoordinates = resolveMavenCoordinates(mavenSources.pluginCoordinates, mavenSources::pluginJarOf),
        backends = backends,
        proxies = proxies,
        readEnv = ctx::readEnv,
    )

    /**
     * 解析单个后端或代理平台 jar，统一复用现有 provision 模块。
     *
     * 传 [mavenCoordinate] 时由 provisioner 按「`*_JAR` 覆盖 > Maven 坐标（含镜像命中）> 内置下载」
     * 裁决来源；坐标来源经 [sources] 惰性取得（`*_JAR` 覆盖时不会被求值，故不会触碰依赖解析）。
     */
    private fun resolveNodeJar(
        ctx: TaskExecutionContext,
        platform: String,
        version: String,
        mavenCoordinate: String? = null,
        sources: MavenCoordinateSources = MavenCoordinateSources.EMPTY,
    ): File {
        val provisioner = ServerJarProvisioner.create(ctx.layout.jarCacheRoot, ctx::readEnv)
        val mavenServer = mavenCoordinate?.let(sources::serverJarOf)
        return provisioner.resolve(platform, version, mavenServer) { ctx.info(it) }
    }

    /** 解析后端服务端 jar（后端起服路径统一入口；`*_JAR` 覆盖 > Maven 坐标 > 内置下载）。 */
    private fun resolveBackendJar(
        ctx: TaskExecutionContext,
        backend: ResolvedBackend,
        sources: MavenCoordinateSources,
    ): File = resolveNodeJar(
        ctx = ctx,
        platform = backend.platform.name.lowercase(),
        version = backend.version,
        mavenCoordinate = backend.mavenServer,
        sources = sources,
    ).let { source ->
        if (ctx.layout.isPersistentBackendRunDir(backend.name)) return@let source
        val jar = BackendRuntimeCache(ctx.layout, backend, ctx::readEnv).stageLauncher(
            source,
            resolveBackendJava(ctx, backend),
            ctx::info,
        )
        if (LoomServerJar.find(ctx.layout, backend, jar)?.seed() == true) {
            ctx.info("后端 ${backend.name} 从 Loom 缓存复用原版服务端 ${backend.version}，Paperclip SHA-256 校验通过")
        }
        jar
    }

    /**
     * 解析后端应用的 `java` 可执行路径（多版本服务端拉起）。
     *
     * 显式声明了 [ResolvedBackend.javaVersion] 时走强制路径：必须由
     * `MC_TESTKIT_JAVA_HOME_<主版本>` 精确提供（不回退 `JAVA_HOME` / 当前 JVM），
     * 用于低版本服务端在插件运行于新 JVM 时锁定旧 JRE（如 1.16.5 的 patcher 拒绝 Java 17+）。
     * 未声明时维持既有解析链：`MC_TESTKIT_JAVA_HOME_<版本段>` > `JAVA_HOME` > 当前 JVM。
     */
    private fun resolveBackendJava(ctx: TaskExecutionContext, backend: ResolvedBackend): String =
        backend.javaVersion
            ?.let { javaVersion -> JavaRuntimeSelector.requiredExecutableForMajor(javaVersion, ctx::readEnv) }
            ?: JavaRuntimeSelector.executable(backend.version, ctx::readEnv)

    /** 显式代理 Java 主版本必须由专属环境变量提供，未声明时保留当前 JVM 行为。 */
    private fun resolveProxyJava(ctx: TaskExecutionContext, proxy: ResolvedProxy): String? =
        proxy.javaVersion?.let { javaVersion ->
            JavaRuntimeSelector.requiredExecutableForMajor(javaVersion, ctx::readEnv)
        }

    /** 所有后端启动入口共用的 JVM 参数拼装，避免各任务路径漂移。 */
    private fun backendJvmArgs(ctx: TaskExecutionContext, backend: ResolvedBackend): List<String> =
        composeNodeJvmArgs(
            FRAMEWORK_JVM_ARGS,
            backend.jvmArgs,
            resolveNodeJavaAgents(
                ctx.projectDir,
                "后端",
                backend.name,
                backend.javaAgents,
                ctx::readEnv,
            ),
        )

    /** 所有代理启动入口共用的 JVM 参数拼装，避免各任务路径漂移。 */
    private fun proxyJvmArgs(ctx: TaskExecutionContext, proxy: ResolvedProxy): List<String> =
        composeNodeJvmArgs(
            FRAMEWORK_JVM_ARGS,
            proxy.jvmArgs,
            resolveNodeJavaAgents(
                ctx.projectDir,
                "代理",
                proxy.name,
                proxy.javaAgents,
                ctx::readEnv,
            ),
        )

    /** 跨平台 npm 可执行名（Windows 为 `npm.cmd`）。 */
    private fun npmExecutable(): String =
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "npm.cmd" else "npm"

    /** 写单后端代理的框架权威配置。 */
    private fun writeSingleProxyConfiguration(
        ctx: TaskExecutionContext,
        runDirectory: File,
        proxy: ResolvedProxy,
        backend: ResolvedBackend,
        localOnly: Boolean,
    ) {
        when (proxy.platform) {
            ProxyPlatform.WATERFALL, ProxyPlatform.BUNGEECORD -> File(runDirectory, "config.yml").writeText(
                if (localOnly) {
                    localBungeeConfig(proxy.port, listOf("backend" to "127.0.0.1:${backend.port}"))
                } else {
                    bungeeProxyConfigYml(proxy.port, "127.0.0.1:${backend.port}")
                },
            )
            ProxyPlatform.VELOCITY -> writeVelocityProxyFiles(
                ctx,
                runDirectory,
                proxy.port,
                listOf(backend.name to "127.0.0.1:${backend.port}"),
                backend.version,
            )
        }
    }

    /** 写集群代理的框架权威配置。 */
    private fun writeClusterProxyConfiguration(
        ctx: TaskExecutionContext,
        runDirectory: File,
        proxy: ResolvedProxy,
        backends: List<ResolvedBackend>,
        localOnly: Boolean,
    ) {
        val servers = backends.map { it.name to "127.0.0.1:${it.port}" }
        when (proxy.platform) {
            ProxyPlatform.WATERFALL, ProxyPlatform.BUNGEECORD -> File(runDirectory, "config.yml").writeText(
                if (localOnly) localBungeeConfig(proxy.port, servers) else bungeeClusterProxyConfigYml(proxy.port, servers),
            )
            ProxyPlatform.VELOCITY -> writeVelocityProxyFiles(
                ctx,
                runDirectory,
                proxy.port,
                servers,
                backends.first().version,
            )
        }
    }

    /** 写压测代理的框架权威配置；Velocity 已在配置期拦截。 */
    private fun writeStressProxyConfiguration(
        runDirectory: File,
        proxy: ResolvedProxy,
        bindings: List<StressProxyBinding>,
    ) {
        if (proxy.platform == ProxyPlatform.VELOCITY) {
            error("压测不支持经 Velocity 代理（单端口无法钉服）：应在配置期已拦截，不应到此。")
        }
        File(runDirectory, "config.yml").writeText(bungeeStressProxyConfigYml(bindings))
    }

    /**
     * 代理下载版本：Velocity 用自有版本号（[McTestkitDefaults.VELOCITY_VERSION]，非 MC 版本），
     * 其余（Waterfall/BungeeCord）取后端 MC 版本（Waterfall 由 provision 层再归一为 major.minor）。
     * env `*_VERSION` 覆盖在 provision 层仍优先（见 ServerJarProvisioner.resolveVersion）。
     */
    private fun proxyDownloadVersion(proxy: ResolvedProxy, backendVersion: String): String =
        proxy.version ?: if (proxy.platform == ProxyPlatform.VELOCITY) McTestkitDefaults.VELOCITY_VERSION else backendVersion

    /** Waterfall 旧模块自下载仍打已 sunset 的 v2 API，启动前用 Fill v3 预置模块。 */
    private fun provisionWaterfallModulesIfNeeded(
        ctx: TaskExecutionContext,
        platform: ProxyPlatform,
        requestedVersion: String,
        proxyRunDir: File,
    ) {
        if (platform != ProxyPlatform.WATERFALL) return
        val waterfall = ProvisionPlatform.WATERFALL
        if (ctx.readEnv(waterfall.jarEnv).isNullOrBlank().not()) {
            ctx.info("使用 ${waterfall.jarEnv} 覆盖 Waterfall jar，跳过模块预下载")
            return
        }
        val version = ctx.readEnv(requireNotNull(waterfall.versionEnv))?.takeIf { it.isNotBlank() }
            ?: requestedVersion
        WaterfallModuleProvisioner().provision(waterfall.downloadVersion(version), proxyRunDir) {
            ctx.info(it)
        }
    }

    /**
     * 写 Velocity 代理运行目录的两个文件：`velocity.toml`（按后端版本选择 forwarding + N server + try）+
     * `forwarding.secret`（modern 模式与后端共享；legacy 保留该文件但不使用）。
     *
     * @param servers 有序 (server 名, 地址) 列表，首个为默认落地服、全部入 try 作 fallback（崩溃接管）。
     */
    private fun writeVelocityProxyFiles(
        ctx: TaskExecutionContext,
        proxyRunDir: File,
        listenPort: Int,
        servers: List<Pair<String, String>>,
        backendVersion: String,
    ) {
        File(proxyRunDir, "velocity.toml").writeText(
            velocityProxyConfigToml(listenPort, servers, velocityForwardingModeForBackend(backendVersion)),
        )
        File(proxyRunDir, VELOCITY_FORWARDING_SECRET_FILE).writeText(McTestkitDefaults.VELOCITY_FORWARDING_SECRET)
        ctx.info(
            "已写 Velocity 代理配置：velocity.toml + $VELOCITY_FORWARDING_SECRET_FILE" +
                "（servers: ${servers.joinToString(",") { it.first }}）",
        )
    }

    /**
     * 温和停一个进程（连同整棵真 JVM 进程树）并删除其 pid 文件（try/finally 双保险用，吞掉收尾异常不影响主流程结论）。
     *
     * 判活与收尾都按**真 JVM 进程树**口径（[ServerProcessTracker]）：包装（PTY 分配器 / 引导层）退出后
     * re-parent 的真 JVM 也会被一并收掉，不会漏杀残留占端口。先温和（服务端有机会跑关服钩子），
     * 期限内未退再强杀整棵树。
     */
    private fun stopProcessQuietly(ctx: TaskExecutionContext, process: Process, pidFile: File) {
        stopProcessQuietly(ctx, trackerOf(process), pidFile)
    }

    /** [stopProcessQuietly] 的追踪器形态：已持有追踪器的调用方直接复用，不重复查表。 */
    private fun stopProcessQuietly(ctx: TaskExecutionContext, tracker: ServerProcessTracker, pidFile: File) {
        try {
            if (tracker.isServerAlive()) {
                tracker.destroyTree()
                if (!tracker.awaitTreeGone(15) && tracker.isServerAlive()) {
                    tracker.destroyTreeForcibly()
                }
            }
        } catch (ex: Exception) {
            ctx.warn("收尾进程时异常（已忽略）：${ex.message}")
        } finally {
            if (pidFile.exists()) pidFile.delete()
            // 收尾完成后移除追踪与启动令牌登记：防 Gradle daemon 长期持有已退出进程条目，
            // 令牌失效后全表扫描兜底也不会再误认任何残留（见 untrackServerProcess）
            untrackServerProcess(tracker.process)
        }
    }
}

/**
 * 每次单后端场景启动前清理旧结果，结果文件只能代表当前进程。
 *
 * 直连 `e2e<场景>` 与经代理 `e2e<场景>Via<代理>` **共用**同一个 `<场景>.properties`，而
 * `prepareE2e<场景>` 一次构建只跑一次、跑在两者之前。因此清理点必须落在**每次起服前**
 * （见 `runBackendForeground`），只放在 prepare 里会让同一条命令里的第二个入口一进轮询就
 * 看到上一个入口写下的旧文件，直接读成 PASS。
 */
internal fun clearPreviousScenarioResult(resultsDir: File, scenario: String) {
    deleteStaleResult(File(resultsDir, McTestkitResultFile.fileName(scenario)), "场景「$scenario」")
}

/**
 * 删除一份上轮结果文件；删不掉即抛中文错。
 *
 * **为什么删不掉要抛**：轮询判定只看「结果文件是否存在」。文件删不掉时若继续跑，轮询会立刻
 * 命中这个旧文件并读它的 PASS——这正是最难发现的假通过。宁可在这里明确失败。
 *
 * 集群（`<场景>.properties`）与压测（per-server `<场景>-<后端>.properties`）共用本函数，
 * 保持同一严格口径。
 *
 * @param resultFile 待删的结果文件
 * @param description 中文描述（写进报错，指出是哪个场景 / 哪个服的结果）
 */
internal fun deleteStaleResult(resultFile: File, description: String) {
    if (resultFile.exists() && !resultFile.delete()) {
        throw GradleException(
            "无法删除上轮结果文件：${resultFile.absolutePath}（$description）。" +
                "该文件若被占用 / 只读，轮询会把它当成本轮结果而误判通过；" +
                "请关闭占用它的进程或手工删除后重试。",
        )
    }
}

/** 同一 Minecraft 版本的后端首次启动会准备共享运行库，后续节点须等前一节点就绪。 */
internal fun sameVersionStartupPredecessors(nodes: List<Pair<String, String>>): Map<String, String> {
    val latestByVersion = LinkedHashMap<String, String>()
    val predecessors = LinkedHashMap<String, String>()
    nodes.forEach { (name, version) ->
        latestByVersion[version]?.let { predecessor -> predecessors[name] = predecessor }
        latestByVersion[version] = name
    }
    return predecessors
}

/** 将已就绪后端的运行库复制给同版本后继节点，避免 Paper 重复下载同一官方基础 jar。 */
internal fun copyRuntimeCaches(sourceRunDirectory: File, targetRunDirectory: File) {
    // 只补缺失的原版引导包。插件库和版本补丁即使在同版本集群也属于各自的后端。
    val cache = sourceRunDirectory.resolve("cache")
    if (java.nio.file.Files.isSymbolicLink(cache.toPath())) return
    val destination = targetRunDirectory.resolve("cache")
    if (java.nio.file.Files.isSymbolicLink(destination.toPath())) return
    val copier = PrivateRuntimeCopy()
    cache.listFiles()?.filter { it.name.startsWith("mojang_") && it.extension == "jar" }?.forEach { source ->
        val target = destination.resolve(source.name)
        if (java.nio.file.Files.isRegularFile(source.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) && !target.exists()) {
            copier.copy(source, target)
        }
    }
}

/**
 * 枚举工作根下全部后端运行目录：后端名 → 目录。
 *
 * 后端运行目录的命名是 `run-<backendName>`（[RunLayout.backendRunDir]），
 * 但历史上还有共享的 `run/`。后者无法归属到某个后端，故不参与**按后端隔离**的缓存回写
 * （它没有对应的恢复下标；归给任一后端都会让该后端拿到别的版本的运行库）。
 *
 * 代理运行目录 `run-proxy` 同样以 `run-` 开头，必须显式排除：否则会被当成本名叫 `proxy`
 * 的后端，凭空造出一个 `server-base/proxy/` 并把代理的库混进后端缓存。
 *
 * 这条排除与配置期的「`proxy` 是保留后端名」（[McTestkitRunDirectories.isReservedBackendName]）
 * **互为配套**：排除保证代理不被误当后端，保留字保证不会有名为 `proxy` 的真后端被这条排除吃掉
 * （否则它的缓存会既不回写也不恢复，且完全静默）。二者缺一都会留下缺口，改一处须同步另一处。
 * 故这里的排除**复用保留字判定**（大小写不敏感 + 去首尾空白）而不是比字面量：撞名由文件系统
 * 决定，Windows / macOS 上 `run-Proxy` 与 `run-proxy` 本就是同一目录。
 *
 * 只读工作根的一层子目录，不做递归——后端运行目录恒为一级子目录。
 */
internal fun backendRunDirsByName(layout: RunLayout): Map<String, File> {
    val prefix = McTestkitRunDirectories.BACKEND_RUN_DIR_PREFIX
    return layout.workRoot.listFiles()
        ?.filter {
            it.isDirectory &&
                it.name.startsWith(prefix) &&
                // 恰好等于前缀的是历史共享目录之外的残名，不含后端名，无恢复下标可用
                it.name.length > prefix.length &&
                !McTestkitRunDirectories.isReservedBackendName(it.name.removePrefix(prefix))
        }
        ?.associate { it.name.removePrefix(prefix) to it }
        ?: emptyMap()
}

/** 只处理当前拓扑且在本版本准备过的默认运行目录。手动同步不回收运行副本。 */
internal fun syncBackendRuntimeCaches(
    layout: RunLayout,
    backends: List<ResolvedBackend>,
    readEnv: (String) -> String? = { null },
    release: (File) -> Boolean = { false },
): Map<String, List<String>> {
    val runs = backendRunDirsByName(layout)
    val written = linkedMapOf<String, List<String>>()
    for (backend in backends) {
        val run = runs[backend.name] ?: continue
        if (layout.isPersistentBackendRunDir(backend.name)) continue
        val entries = BackendRuntimeCache(layout, backend, readEnv).sync(release(run))
        if (entries.isNotEmpty()) written[backend.name] = entries.toList()
    }
    return written
}
