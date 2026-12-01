package top.wcpe.mc.testkit.dsl

/**
 * 常驻批量车道声明（常驻批量复用，加法非破坏）。
 *
 * 引用一组**直连单后端**场景，让它们共享一次服务端起停：桩判定写结果文件后不关服、复位幂等门待命，
 * 编排逐场景重起 bot 进程、经 `mc-testkit-rearm` 把桩重指到下一幕，连续判定整组成员。
 * 相比逐场景 `e2e<Key>` 串行，省掉的是 (N-1) 次服务端起停——这正是批量存在的全部理由。
 *
 * ## 为什么是「按名引用场景」而不是「在场景上加属性」
 *
 * 分组与执行顺序是**批量独有**的信息，不属于任何单个场景：`versionMatrix` 已示范「顶层块承载分组语义」，
 * `serve` 示范「顶层块声明一个独立编排入口」。而场景成员资格是**引用**而非**属性**——同一幕既能被
 * `e2e<Key>` 单独跑（原车道），也能被 `batch` 引用（新车道），两条车道并存正是「加法非破坏」总原则。
 * 组内执行顺序 = [scenarios] 的声明顺序，与 `backends(...)` 的既有惯例一致。
 *
 * ## 消费方声明示例
 *
 * ```kotlin
 * mcTestkit {
 *     backend("paper") { version = "1.20.1" }
 *     scenario("chest-open") { bot { } }
 *     scenario("chest-take") { bot { } }
 *     scenario("chest-put")  { bot { } }
 *
 *     batch("chest-suite") {
 *         scenarios("chest-open", "chest-take", "chest-put")
 *         rearmSettleSeconds = 5
 *         betweenScenarios(CleanupChestHook())   // 消费方具名钩子类
 *     }
 * }
 * ```
 *
 * 实现 [java.io.Serializable]：注册期声明定形后可被任务动作闭包安全捕获
 * （配置缓存要求动作捕获图可序列化，不得含 `Project`）。
 */
@McTestkitDsl
class BatchSpec(val name: String) : java.io.Serializable {

    /** 参与本批的场景引用（按声明顺序，执行顺序即此顺序）；每个名字须与已声明的 scenario 一致。 */
    private val mutableScenarios = mutableListOf<String>()

    /** 已声明的成员场景引用（只读快照，声明顺序）。 */
    val scenarioRefs: List<String> get() = mutableScenarios.toList()

    /** 声明参与本批的场景（按名引用，可多次调用累加；执行顺序即声明顺序）。 */
    fun scenarios(vararg names: String) {
        mutableScenarios += names
    }

    /**
     * rearm 与复位之间的安全沉降窗口（秒），默认 [DEFAULT_REARM_SETTLE_SECONDS]。
     *
     * 用途：桩在 `finish()` 写结果文件后按 `shutdownDelayTicks`（默认 20tick ≈ 1s）延迟调度复位，
     * 而编排轮询到结果文件后即推进下一幕、重起 bot。若 bot 的断言抢在复位落定前到达，会被仍是
     * true 的 finished 门挡死、静默忽略。本窗口把「重起 bot」推到复位落定之后。【加固】落地
     * （rearm 内联复位）后该竞态结构性消除，本窗口退化为纯保险丝——保留默认无害，可配 0。
     */
    var rearmSettleSeconds: Long = DEFAULT_REARM_SETTLE_SECONDS

    /**
     * 单成员场景失败（结果文件写 FAIL）后是否继续跑剩余成员。
     *
     * 默认 true（聚合跑完）：批量的价值恰在多场景一览，首个 FAIL 就中止会把批量退化成串行单场景。
     * 注意「结果文件**超时缺席**」永远中止整批（与本开关无关）——迟到的判定写可能落在已被 rearm 的
     * 新结果文件上污染后续场景，继续跑得到的是不可信结论（迟写污染，见编排设计风险 R2）。
     */
    var continueOnFail: Boolean = true

    private val mutableBetweenHooks = mutableListOf<ScenarioHook>()

    /** 每场景结束后、下一场景开始前的清场钩子（隔离接缝；按声明顺序）。 */
    val betweenHooks: List<ScenarioHook> get() = mutableBetweenHooks.toList()

    /**
     * 声明「场间清场」钩子：每个成员场景判定结束、bot 收净之后执行，再进下一场景。
     *
     * 框架只定义这个接缝——**清什么**（数据库重置、世界状态还原、插件数据清理）由消费方决定，
     * 对齐「钩子内的副作用由消费方负责」的既有原则。典型动作：经 console 命令通道或直接连数据库
     * 清表、删插件数据文件、重置世界区域。
     *
     * 钩子抛异常即**中止整批**（在脏状态上继续跑后续场景只会得到误导性结果，与超时缺席的中止理由同源）。
     *
     * 注意参数类型是 `fun interface ScenarioHook`：消费方必须传**具名类**而非 lambda
     * （Kotlin 的 SAM 转换产物不是 `Serializable`，配置缓存红线，ADR-0017/0020 同款约束）。
     *
     * 执行次数：每迭代末尾都执行一次（含最后一迭代之后）——统一执行更简单，且消费方清场通常幂等；
     * 最后一迭代后的清场对「批量结束后服务端状态」也有意义（例如想保留干净现场给下一轮）。
     */
    fun betweenScenarios(hook: ScenarioHook) {
        mutableBetweenHooks += hook
    }

    companion object {
        /** rearm 沉降窗口默认值（秒）：覆盖默认 20tick 判定空隙（≈1s）+ 轮询延迟（≈2s）+ 主线程排队余量。 */
        const val DEFAULT_REARM_SETTLE_SECONDS = 5L
    }
}
