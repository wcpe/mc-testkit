package top.wcpe.mc.testkit.contract

/**
 * 对外契约②：自动生成任务的命名约定。
 *
 * 任务名一经发布即视为契约、保持稳定。场景名（kebab / camel 皆可）统一折成 PascalCase 中缀，
 * 代理名同理。具体任务由 任务自动编排 按消费方 `mcTestkit { }` 声明数据驱动地注册，此处只定名字怎么拼。
 */
object McTestkitTaskNames {
    /** 安装机器人 mineflayer 依赖。 */
    const val NPM_INSTALL_BOT = "npmInstallE2eBot"

    /** 运行库 / 下载缓存回写到持久缓存。 */
    const val SYNC_RUNTIME_CACHE = "syncE2eRuntimeCache"

    /** 统计共享缓存和按需回收。 */
    const val RUNTIME_CACHE_INFO = "e2eRuntimeCacheInfo"
    const val PRUNE_RUNTIME_CACHE = "pruneE2eRuntimeCache"

    const val PREVIEW_RETENTION = "previewE2eRetention"
    const val PRUNE_RETENTION = "pruneE2eRetention"

    /** 清空当前工程的持久缓存清单。 */
    const val PURGE_RUNTIME_CACHE = "purgeE2eRuntimeCache"

    /**
     * 收掉之前的构建留下的全部后端、代理、bot 与钩子进程：只认进程台账与 `output-run.state` 里身份核对得上的，
     * 不接手结果目录。
     *
     * 不论声明了哪些拓扑都注册（只有直连场景的工程没有别的 stop 任务，结果目录被拒绝接手时靠它恢复）；
     * 同一条命令里的场景与 serve 任务都排在它之后。
     */
    const val STOP_PROCESSES = "stopE2eProcesses"

    /** 准备任务：`prepareE2e<Key>`。 */
    fun prepare(scenario: String): String = "prepareE2e" + scenario.toTaskKey()

    /** 验证任务（直连后端）：`e2e<Key>`。 */
    fun verify(scenario: String): String = "e2e" + scenario.toTaskKey()

    /** 经代理验证任务：`e2e<Key>Via<Proxy>`。 */
    fun verifyVia(scenario: String, proxy: String): String =
        verify(scenario) + "Via" + proxy.toTaskKey()

    /** 启动机器人任务：`launch<Key>Bot`。 */
    fun launchBot(scenario: String): String = "launch" + scenario.toTaskKey() + "Bot"

    /** 启动进程驱动任务（driver 车道）：`launch<Key>Driver`。 */
    fun launchDriver(scenario: String): String = "launch" + scenario.toTaskKey() + "Driver"

    /** 一键「启动机器人 + 验证」任务：`e2e<Key>WithBot`。 */
    fun withBot(scenario: String): String = verify(scenario) + "WithBot"

    /** 一键「启动进程驱动 + 验证」任务：`e2e<Key>WithDriver`。 */
    fun withDriver(scenario: String): String = verify(scenario) + "WithDriver"

    /**
     * 场景前钩子任务：`before<Key>Scenario`（仅当场景声明了 `beforeScenario` 时注册）。
     *
     * 置于 prepare 之后、任何场景活动之前，保证外部依赖就绪后才起服务端 / 机器人。
     */
    fun beforeScenario(scenario: String): String = "before" + scenario.toTaskKey() + "Scenario"

    /**
     * 场景后钩子任务：`after<Key>Scenario`（仅当场景声明了 `afterScenario` 时注册）。
     *
     * 由各场景任务 `finalizedBy`，正常 / 失败 / 中断三路径都执行，用于收尾外部依赖。
     */
    fun afterScenario(scenario: String): String = "after" + scenario.toTaskKey() + "Scenario"

    /** 集群验证任务（多后端 + 代理 + 切换机器人）：`e2e<Key>Cluster`（集群编排，ADR-0008）。 */
    fun cluster(scenario: String): String = verify(scenario) + "Cluster"

    /** 集群收尾任务（停全部集群后端、代理与 bot，按进程监管、pid 文件与进程台账收尾）：`stop<Key>Cluster`。 */
    fun stopCluster(scenario: String): String = "stop" + scenario.toTaskKey() + "Cluster"

    /** 压测验证任务（N 服 × M bot 钉服持续施压 + 聚合判定）：`e2e<Key>Stress`（压测编排，ADR-0008）。 */
    fun stress(scenario: String): String = verify(scenario) + "Stress"

    /** 压测收尾任务（停全部压测后端、代理与 bot，收尾方式同 `stop<Key>Cluster`）：`stop<Key>Stress`。 */
    fun stopStress(scenario: String): String = "stop" + scenario.toTaskKey() + "Stress"

    /** 常驻批量验证任务（一次起停连续判定一组场景，常驻批量复用）：`e2eBatch<Name>`。 */
    fun batch(batchName: String): String = "e2eBatch" + batchName.toTaskKey()

    /** 常驻批量收尾任务（停该批后端与 bot，收尾方式同 `stop<Key>Cluster`）：`stopBatch<Name>`。 */
    fun stopBatch(batchName: String): String = "stopBatch" + batchName.toTaskKey()

    /** 持久手测起服任务（前台起后端 + 可选代理并挂住，持久手测 serve，ADR-0011）：`serve<Key>`。 */
    fun serve(serveName: String): String = "serve" + serveName.toTaskKey()

    /** 持久手测收尾任务（停 serve 后端、代理与 bot，收尾方式同 `stop<Key>Cluster`）：`stop<Key>Serve`。 */
    fun stopServe(serveName: String): String = "stop" + serveName.toTaskKey() + "Serve"

    /**
     * 版本矩阵串行聚合任务：`e2eMatrix<Key>`（如 `versionMatrix("nms")` → `e2eMatrixNms`）。
     * dependsOn 矩阵内全部场景任务，并以 mustRunAfter 链强制串行。
     */
    fun versionMatrix(matrixName: String): String = "e2eMatrix" + matrixName.toTaskKey()

    /** 版本矩阵仅 smoke 子集聚合：`e2eMatrix<Key>SmokeOnly`。 */
    fun versionMatrixSmokeOnly(matrixName: String): String =
        versionMatrix(matrixName) + "SmokeOnly"
}

/** 把场景 / 代理名（kebab-case / camelCase / 空格分隔）折成任务名用的 PascalCase 中缀。 */
internal fun String.toTaskKey(): String =
    split('-', '_', ' ')
        .filter { it.isNotEmpty() }
        .joinToString("") { part -> part.replaceFirstChar { it.uppercaseChar() } }
