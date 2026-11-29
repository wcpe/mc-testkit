package top.wcpe.mc.testkit.provision

import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * 穿透包装层追踪服务端真 JVM 的活性与收尾（进程生命周期 高风险区）。
 *
 * ## 为什么需要它
 *
 * [ServerLauncher] 返回的 [Process] 是**启动命令的直接子进程**，但「直接子进程」不一定就是
 * 跑服务端的那个 JVM：
 *
 * - **PTY 形态**（serve 附加控制台）：pty4j 起的是**分配器进程**，`java` 是它的子进程——
 *   分配器退出 ≠ 服务端退出；
 * - **包装 / re-exec 形态**：任何经引导层 fork 出真服务端再自行退出的启动方式，真 JVM 会
 *   re-parent 到 init，直接子进程（包装）退出后，`process.isAlive` 变成 false——但服务端
 *   其实还在 boot / 还在跑。
 *
 * 若拿「直接子进程存活」当判据，会在包装退出后**误判服务端早夭**（提前放弃等待结果文件），
 * 且收尾只 `process.destroyForcibly()` 直接子进程，**漏杀 re-parent 的真 JVM**——残留进程
 * 占着端口，之后每轮起服都以 bind failed 失败。本类把「判活」与「收尾」统一改成**进程树**口径。
 *
 * ## 工作原理
 *
 * 关键约束来自操作系统语义：子孙进程一旦 re-parent（包装退出），就无法再经
 * [ProcessHandle.descendants] 归属回包装进程。因此必须在**包装还活着时**持续快照它的子孙，
 * 把每个观察到的子孙连同**启动时刻**存进 [tracked]；之后无论包装是否退出，这些记录都能
 * 独立判活与收尾。
 *
 * **pid 复用防护**：判活与收尾都要求「pid 仍存活 **且** 启动时刻与快照一致」——与
 * `contract/McTestkitPidFile`、`bot/ProcessLedger` 同一套身份核对口径，防止旧子孙退出后
 * pid 被无关进程复用而误判 / 误杀。
 *
 * - 判活 [isServerAlive]：直接进程活着，或任一已追踪子孙活着 → 服务端仍活着。
 *   **与 boot 完成解耦**：端口未开 / 结果文件未写出不代表进程死了，只看进程活性。
 * - 收尾 [destroyTree] / [destroyTreeForcibly]：对直接进程与全部已追踪子孙一起动手，不漏杀。
 *
 * 每次判活 / 收尾前都会先 [refresh]：只要直接进程还活着就重扫一遍子孙树，把 fork 出来的
 * 新子孙并入追踪集——这使得「运行途中才 fork 真 JVM」的包装形态同样被覆盖。
 */
internal class ServerProcessTracker(
    /** 启动命令的直接子进程（可能是真 JVM，也可能是包装 / 分配器）。 */
    val process: Process,
    /**
     * 真 JVM 命令行特征：用于在「包装退出且没能快照到子孙」的极端竞态下，仍能从全量进程表
     * 认出 re-parent 的真 JVM。**必须传本轮唯一的启动标识**（见 [ServerLauncher] 注入的
     * 启动令牌系统属性），而不是只按节点名——否则同账号另一项目的同名后端会被误并进来误杀。
     *
     * re-exec / PTY 形态的真 JVM 命令行继承本轮启动令牌，故按「命令行包含全部特征片段」匹配。
     * 特征为空时退化：只按 pid 树快照判活（覆盖绝大多数 fork 与退出之间有窗口的真实形态）。
     */
    private val jvmCommandMarkers: List<String> = emptyList(),
) {
    /**
     * 已追踪的子孙进程：**pid → 快照到的启动时刻**（epoch 毫秒；取不到时为 null）。
     *
     * 只存 pid + 启动时刻而不直接持有 [ProcessHandle]：句柄的 `isAlive` 只按 pid 判存，
     * pid 复用时会误判；以启动时刻为身份凭据，判活 / 收尾前重新按 pid 解析并核对，
     * 与台账路径的安全等级一致。
     */
    private val tracked = LinkedHashMap<Long, Long?>()

    init {
        // 启动即快照一次：覆盖「启动瞬间就 fork 真 JVM」的包装形态（如 PTY 分配器）
        refresh()
    }

    /**
     * 直接进程（包装 / 根）的 [ProcessHandle]，按 pid 解析。
     *
     * **不能用 [Process.toHandle]**：pty4j 的 `UnixPtyProcess` / `WinConPtyProcess` / `WinPtyProcess`
     * 只覆盖了 `pid()`，**没有覆盖 `toHandle()`**——它继承自 JDK 基类 [Process] 的默认实现，
     * 直接抛 [UnsupportedOperationException]。PTY 形态（serve 附加控制台）下若在构造时调
     * `process.toHandle()`，启动即崩。按 pid 经 [ProcessHandle.of] 解析则与具体 `Process`
     * 实现无关，各类进程（含 PTY 分配器）都能拿到句柄；进程已退出 / 实现不支持时返回 null。
     */
    private fun rootHandle(): ProcessHandle? = runCatching { ProcessHandle.of(process.pid()).orElse(null) }.getOrNull()

    /**
     * 重扫直接进程的子孙树，把新出现的子孙并入追踪集；包装已退出时退回命令行特征扫描兜底。
     *
     * 两条发现路径互补：
     * - **pid 树**（包装活着时）：子孙还没 re-parent，[ProcessHandle.descendants] 能归属它们；
     * - **命令行特征**（包装已退、或 fork 与退出之间几乎没有窗口的极端竞态）：re-parent 的真 JVM
     *   虽然不再算子孙，但命令行仍带本轮启动令牌，可按 [jvmCommandMarkers] 从全量进程表认回。
     *
     * 命令行匹配**带启动时刻下界**：只认不早于直接进程启动时刻出现的进程，避免把上一轮残留
     * （同一 jar 路径的旧服务端）误并进来——它们有各自的上轮追踪 / 台账负责，不归本轮。
     */
    @Synchronized
    fun refresh() {
        if (process.isAlive) {
            rootHandle()?.descendants()?.use { stream ->
                stream.forEach { handle -> trackNew(handle) }
            }
            return
        }
        if (jvmCommandMarkers.isEmpty()) return
        // 直接进程已退：只有「一个已追踪子孙都没有，或全部已退出」时才值得扫全表——
        // 已追踪到活子孙时，包装退出不影响判活，无需付出全表扫描代价。
        val anyAlive = tracked.entries.any { (pid, start) -> descendantAlive(pid, start) }
        if (anyAlive) return
        val rootStart = rootHandle()?.info()?.startInstant()?.map(Instant::toEpochMilli)?.orElse(null)
        ProcessHandle.allProcesses().use { stream ->
            stream.forEach { handle ->
                if (handle.pid() == process.pid()) return@forEach
                if (!matchesServerCommand(handle)) return@forEach
                // 启动时刻下界：只认不早于本轮直接进程启动的进程，上一轮同路径残留不归本轮
                if (rootStart != null) {
                    val started = handle.info().startInstant().map(Instant::toEpochMilli).orElse(null)
                    if (started == null || started < rootStart) return@forEach
                }
                trackNew(handle)
            }
        }
    }

    /** 进程命令行是否命中全部真 JVM 特征片段（认回 re-parent 真 JVM 的判据）。 */
    private fun matchesServerCommand(handle: ProcessHandle): Boolean {
        val commandLine = handle.info().commandLine().orElse("")
        if (commandLine.isBlank()) return false
        return jvmCommandMarkers.all { marker -> commandLine.contains(marker) }
    }

    /** 把新发现的进程并入追踪集（记录启动时刻作身份凭据；已追踪的同 pid 不覆盖）。 */
    private fun trackNew(handle: ProcessHandle) {
        if (!tracked.containsKey(handle.pid())) {
            tracked[handle.pid()] = handle.info().startInstant().map(Instant::toEpochMilli).orElse(null)
        }
    }

    /**
     * 某个已追踪子孙是否**仍是当初那个进程且仍存活**。
     *
     * 判据与 pid 文件 / 台账一致：pid 仍存活 **且** 启动时刻与快照一致。快照里没有启动时刻
     * （平台取不到）时退化为只按 pid 判存——宁可沿用旧口径也不放弃追踪能力。
     */
    private fun descendantAlive(pid: Long, expectedStart: Long?): Boolean {
        val handle = ProcessHandle.of(pid).orElse(null) ?: return false
        if (!handle.isAlive) return false
        if (expectedStart == null) return true
        val actual = handle.info().startInstant().map(Instant::toEpochMilli).orElse(null) ?: return false
        return actual == expectedStart
    }

    /**
     * 服务端真 JVM 是否仍存活：直接进程活着，或任一已追踪子孙活着。
     *
     * 判定前先 [refresh] 捕捉运行途中新 fork 的子孙。**与 boot 进度无关**：即使端口未开、
     * 结果文件未写出，只要进程树里还有活进程就判活——调用方据此决定「继续等」而非「判早夭」。
     */
    fun isServerAlive(): Boolean {
        refresh()
        return synchronized(this) {
            process.isAlive || tracked.entries.any { (pid, start) -> descendantAlive(pid, start) }
        }
    }

    /**
     * 当前仍存活且身份对得上的已追踪子孙句柄快照（供收尾逐个处理）。
     */
    @Synchronized
    private fun liveDescendants(): List<ProcessHandle> = tracked.entries.mapNotNull { (pid, start) ->
        ProcessHandle.of(pid).orElse(null)?.takeIf { descendantAlive(pid, start) }
    }

    /**
     * 温和结束整棵进程树（先子孙后直接进程，[ProcessHandle.destroy]）。
     *
     * 不阻塞等待——调用方需要「等到真退」时配合 [awaitTreeGone] 使用。已退出 / 身份不符的安全跳过。
     */
    fun destroyTree() {
        refresh()
        synchronized(this) { liveDescendants() }.forEach { runCatching { it.destroy() } }
        if (process.isAlive) runCatching { process.destroy() }
    }

    /**
     * 强制结束整棵进程树（先子孙后直接进程，[ProcessHandle.destroyForcibly]）。已退出 / 身份不符的安全跳过。
     */
    fun destroyTreeForcibly() {
        refresh()
        synchronized(this) { liveDescendants() }.forEach { runCatching { it.destroyForcibly() } }
        if (process.isAlive) runCatching { process.destroyForcibly() }
    }

    /**
     * 整棵树是否已全部退出（直接进程 + 全部已追踪子孙都不活）。
     */
    private fun treeGone(): Boolean = synchronized(this) {
        !process.isAlive && tracked.entries.none { (pid, start) -> descendantAlive(pid, start) }
    }

    /**
     * 有界等待整棵进程树全部退出（直接进程 + 全部已追踪子孙）。
     *
     * @return true 表示期限内已全部退出；false 表示超时仍有存活
     */
    fun awaitTreeGone(timeoutSeconds: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline) {
            if (treeGone()) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return treeGone()
    }

    /**
     * 真 JVM 的代表性 pid（仅供日志 / 排查）：优先取存活子孙中命令行像 `java` 的那个，
     * 取不到则退回直接进程 pid。仅用于展示，不作判活或收尾依据。
     */
    fun describeServerPid(): Long {
        val javaLike = synchronized(this) { liveDescendants() }.firstOrNull { handle ->
            handle.info().command().map { it.endsWith("java") || it.endsWith("java.exe") }.orElse(false)
        }
        return javaLike?.pid() ?: process.pid()
    }

    private companion object {
        /** 进程树轮询间隔（毫秒）：等待按此节拍，避免自旋吃满 CPU。 */
        private const val POLL_INTERVAL_MS = 50L
    }
}
