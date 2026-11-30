package top.wcpe.mc.testkit.task

import top.wcpe.mc.testkit.contract.McTestkitTaskNames
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import top.wcpe.mc.testkit.topology.Topology

/**
 * 计算「共用同一后端的场景」之间应存在的顺序约束（纯函数，便于穷举测试，ADR-0026）。
 *
 * 一个后端名对应唯一的运行目录（`run-<backendName>`）与端口，故共用该后端的场景必须串行：否则它们
 * 会并发往同一目录复制服务端运行库（实测 `FileAlreadyExistsException`）、在对方服务端运行期间清空
 * 该目录，或争同一端口。**不同后端之间不加任何约束**——它们有独立目录与端口，可以安全并行。
 *
 * ## 为什么还要按代理名分组
 *
 * 只按后端名分组会漏掉一类真实踩踏：**代理的运行目录是全局唯一的 `run-proxy`**（不像后端按名分目录），
 * `stageProxyRuntime` 每轮整删该目录，且所有代理共用同一个 `proxy.port`。
 *
 * 反例（未修前会并行）：
 * ```
 * scenario("a") { backend = "s1"; via = "wf" }
 * scenario("b") { backend = "s2"; via = "wf" }
 * ```
 * 两者后端名不同 → 分组不同 → 无边 → `./gradlew e2eA e2eB` 并行执行：A 的 `stageProxyRuntime`
 * 删掉 B 刚铺好的 `config.yml`（两者的路由目标还不同），两者同时 bind 同一端口 →
 * 随机 `bind failed`，或请求被转发到错误的后端。
 *
 * 因此再加一组「共用同一代理名的场景必须串行」。两组边取并集（`mustRunAfter` 只保证顺序，
 * 多一条约束只会更慢，不会改变执行内容）。
 *
 * @param topology 已解析的拓扑（后端名、代理路由）
 * @param scenarios 按**声明顺序**排列的场景
 */
fun sharedBackendOrderEdges(
    topology: Topology,
    scenarios: List<ScenarioSpec>,
): Map<String, List<String>> {
    val edges = LinkedHashMap<String, MutableList<String>>()

    fun addEdge(nextTask: String, previousTasks: List<String>) {
        if (previousTasks.isEmpty()) return
        val bucket = edges.getOrPut(nextTask) { mutableListOf() }
        previousTasks.forEach { predecessor -> if (predecessor !in bucket) bucket += predecessor }
    }

    fun addChain(groups: Collection<List<ScenarioSpec>>) {
        groups.forEach { group ->
            if (group.size < 2) return@forEach
            // 组内**全序对**加边（i < j 时 j 的全部运行期任务排在 i 的全部运行期任务之后），
            // 而不是只把相邻场景连成链：mustRunAfter 是点对点约束、**不传递**——链式串行依赖
            // 「中间场景也在本次运行集」这一隐含前提。反例（链式会漏）：stressA(s1,s2) → directX(s2)
            // → stressB(s2,s3) 只声明出相邻边后，`./gradlew e2eStressAStress e2eStressBStress`
            // 选择性运行两个压测时 directX 不在执行图里，链断裂，两个压测并行、在共享后端 s2 上
            // 互清运行目录、互争端口。全序对边让任意子集的运行集都保有直接约束。
            // 组规模通常很小（同一后端上的场景屈指可数），O(n²) 的边数量可控；
            // 同一场景被多组归组时会多次成为 next：边取并集去重（多一条约束只会更慢，漏串才会踩踏）。
            group.forEachIndexed { index, next ->
                val nextTasks = scenarioRuntimeTaskNames(next)
                if (nextTasks.isEmpty()) return@forEachIndexed
                val previousTasks = group.subList(0, index).flatMap { scenarioRuntimeTaskNames(it) }
                nextTasks.forEach { nextTask ->
                    addEdge(nextTask, previousTasks.filter { it != nextTask })
                }
            }
        }
    }

    addChain(scenariosByBackend(topology, scenarios).values)
    // 代理运行目录全局唯一：任意两个经代理的场景同样不能并发（见上方反例）
    addChain(listOf(scenariosViaProxy(scenarios)))

    // 同一场景的直连入口与经代理入口写同一运行目录、同一结果文件、争同一后端端口：
    // 两个入口同被请求时（`./gradlew e2e<Key> e2e<Key>Via<Proxy>`）必须串行，否则双方并发起服、
    // 互删运行目录并争端口。方向取「经代理排在直连之后」——直连更轻，先跑完先释放。
    scenarios.forEach { scenario ->
        scenario.via?.let { proxy ->
            addEdge(
                McTestkitTaskNames.verifyVia(scenario.name, proxy),
                listOf(McTestkitTaskNames.verify(scenario.name)),
            )
        }
    }

    return edges
}

/**
 * 声明了 `via` 的场景（保持声明顺序）。
 *
 * **不按代理名分组**：代理运行目录恒为 `run-proxy`（见 `McTestkitRunDirectories.PROXY_RUN_DIR_NAME`），
 * 与代理名无关——`proxy("wf1")` 与 `proxy("wf2")` 写的是**同一个**目录，`stageProxyRuntime` 每轮
 * 都会把它整删重建。按名字分组只能覆盖「共用同一个代理」那一种，而「代理名不同、后端名也不同」的
 * 两个场景仍会落进不同组、无边、并行，然后互相删掉对方刚铺好的配置。
 *
 * 因此这里直接把全部经代理场景归入同一组：既然目录只有一份，就得整体串行。
 * 不设 `via` 的场景不碰该目录，故不列入。
 */
private fun scenariosViaProxy(scenarios: List<ScenarioSpec>): List<ScenarioSpec> =
    scenarios.filter { it.via != null }

/**
 * 后端名 → 涉及该后端的场景（保持声明顺序）。
 *
 * 集群 / 压测场景（声明 `backends(...)`）会出现在**每一个**涉及后端的组里，而不是只归首后端：
 * 两个集群场景 `backends("s1","s2")` 与 `backends("s2","s3")` 共享 s2 的运行目录与端口——
 * 若只按首后端归组，两者落进 s1 组与 s2 组、毫无交集、并行，然后在 s2 上互清目录、互争端口。
 * 同一场景进多组后，任一共享后端的组内链都会把两者串起来（边取并集，多串只会慢，漏串才会踩踏）。
 */
private fun scenariosByBackend(
    topology: Topology,
    scenarios: List<ScenarioSpec>,
): Map<String, List<ScenarioSpec>> = scenarios
    .flatMap { scenario ->
        backendNamesOfScenario(topology, scenario).map { backendName -> backendName to scenario }
    }
    .distinct()
    .groupBy({ it.first }, { it.second })

/**
 * 场景的**运行期任务名**：会写同一后端运行目录 / 占同一端口 / 依赖其进程状态的全部任务，
 * 按固定顺序返回。未注册的名字由调用侧按 `project.tasks.names` 过滤（各场景形态注册的任务不同）。
 *
 * - `prepare`：清理并重建运行目录（`cleanRunDirPreservingRuntimeCaches`）、注入插件；
 * - `launch<Key>Bot` / `launch<Key>Driver`：机器人 / 进程驱动，须与后端进程的时间窗对齐
 *   （跨场景并行时 driver 会连上另一个场景的服务端，bot 会在对方时间窗里超时退出）；
 * - 各终态入口：直连判定、一键带机器人 / 进程驱动、集群、压测，以及声明 `via` 时的经代理判定。
 *
 * 场景前 / 后钩子不列入：它们由上述任务 `dependsOn` / `finalizedBy` 带出，且可能刻意要「跨场景共存」
 * （例如共用同一个控制面进程），框架不替消费方决定它们的串行关系。
 */
fun scenarioRuntimeTaskNames(scenario: ScenarioSpec): List<String> = buildList {
    add(McTestkitTaskNames.prepare(scenario.name))
    add(McTestkitTaskNames.launchBot(scenario.name))
    add(McTestkitTaskNames.launchDriver(scenario.name))
    add(McTestkitTaskNames.verify(scenario.name))
    add(McTestkitTaskNames.withBot(scenario.name))
    add(McTestkitTaskNames.withDriver(scenario.name))
    add(McTestkitTaskNames.cluster(scenario.name))
    add(McTestkitTaskNames.stress(scenario.name))
    // 经代理场景除 e2e<Key>Via<Proxy> 外仍会注册并跑直连的 e2e<Key>，两者写同一运行目录，都要在链上
    scenario.via?.let { proxy -> add(McTestkitTaskNames.verifyVia(scenario.name, proxy)) }
}

/**
 * 场景涉及的全部后端名（保持声明顺序）：集群 / 压测取**全部** `backendRefs`，其余场景取单一后端
 * （显式 `backend` > 经代理路由的第一个后端 > 首个声明的后端）。
 *
 * 取不到任何后端时返回空列表（拓扑无后端的错误由拓扑解析报出，这里不重复报）。
 *
 * **经代理的路由分支只是保守归组**：单场景经代理时框架实际起的是
 * [McTestkitTasks.resolveScenarioBackend] 选出的「显式 backend 或首个后端」，并不按代理路由挑。
 * 归组取路由的第一个后端，是为了代理路由与首个后端不一致时也能把它们串起来——把一个不会并发的
 * 组合多串一次只会慢，漏串才会踩踏。
 */
fun backendNamesOfScenario(topology: Topology, scenario: ScenarioSpec): List<String> {
    if (scenario.backendRefs.isNotEmpty()) {
        // 集群 / 压测场景：全部声明后端都是真实踩踏点（运行目录 + 端口一一对应），一个都不能漏
        return scenario.backendRefs
    }
    val viaProxy = scenario.via
        ?.let { proxyName -> topology.proxies.firstOrNull { it.name == proxyName } }
    return listOfNotNull(
        scenario.backend
            ?: viaProxy?.routes?.firstOrNull()
            ?: topology.backends.firstOrNull()?.name,
    )
}
