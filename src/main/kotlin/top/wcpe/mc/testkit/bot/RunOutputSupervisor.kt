package top.wcpe.mc.testkit.bot

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 本次构建启动的 bot 与钩子进程的监管表：只管经 [register] 登记的进程，以及观察到的它们的子孙进程。
 *
 * 负责到期判 TIMEOUT、按需停止（先温和，[ESCALATE_AFTER_MS] 后强杀）和构建结束时的收尾确认（[survivors]）。
 * 子孙进程每 [SCAN_INTERVAL_MS] 扫一遍本 JVM 的进程树，沿父进程链归到各自的登记进程下：逐个登记进程调
 * [ProcessHandle.descendants] 每次都要全量扫一遍进程表，几百个 bot 同时在跑时监控线程会吃满一个核。
 *
 * 进程身份交给 [ProcessHandle]：它记着启动时刻，isAlive 与 destroy 都先核对，pid 被复用时不会误判、误杀。
 */
internal class RunOutputSupervisor(
    private val budget: OutputBudget,
    private val maxDescendants: Int = MAX_DESCENDANTS,
) : AutoCloseable {
    private class Child(val handle: BotProcessHandle, val deadline: Long?) {
        val process: Process = handle.process
        val log: File = handle.logFile.canonicalFile

        /**
         * 观察到的子孙进程句柄（收尾时按它连子孙一起收）。**只增不删会把死进程也算进溢出口径**：
         * fork 密集型但良性的长寿命子孙（守护看守件反复 fork 短命子进程）即便同一时刻只存活几个，
         * 累计见过的不同 pid 也会越过 [MAX_DESCENDANTS] 被误判溢出。故每次 [refresh] 会把**确认已死**的条目
         * 剔除（见 [RunOutputSupervisor.pruneTree]），使溢出口径落到「当前存活多少」而非「累计过多少」。
         * pid 复用防护由句柄自身保证：`ProcessHandle` 实例内部绑着启动时刻，`isAlive` / `destroy` 都先核对，
         * 复用了同一 pid 的新进程由快照以新句柄重新登记、不会被这条已剔除的旧句柄误代表。
         */
        val tree = LinkedHashSet<ProcessHandle>()

        /** 累计准入过观察树的不同子孙数（不随剔除减少）：仅供测试确认「回归条件确曾触发」，生产逻辑不读。 */
        var admittedTotal = 0
        var stopping = false
        var stoppedAt = 0L
        var escalated = false

        /** 温和收尾的升级阈值（毫秒）；默认 [ESCALATE_AFTER_MS]，可按进程声明放宽（如 driver 的 killTimeoutSeconds）。 */
        var escalateAfterMs: Long = ESCALATE_AFTER_MS
        var exitedAt = 0L
        var pidFile: File? = null
        var retired = false
    }

    private val children = mutableListOf<Child>()

    /** 进程到父进程 pid 的缓存。只缓存仍在本 JVM 进程树里的进程，它们的父进程不会变，每个只查一次。 */
    private val parents = HashMap<ProcessHandle, Long>()
    private var monitor: Thread? = null

    @Volatile
    private var closed = false

    @Volatile
    private var survivors: List<ProcessIdentity>? = null
    private val shutdown = Thread({ closeChildren(false) }, "mc-testkit-output-shutdown")

    /**
     * [timeoutMs] 是兜底期限，必须长于编排器自己等这个进程的时间；为 null 时不设期限，由所属会话（serve）和 [close] 收尾。
     * [cleanup] 为 true 表示收尾用的进程（场景后钩子）：本次构建已判失败时照样登记，收尾不因前面的失败而做不成。
     */
    @Synchronized
    fun register(handle: BotProcessHandle, timeoutMs: Long?, cleanup: Boolean = false) {
        require(timeoutMs == null || timeoutMs in 1..MAX_LIFETIME_MS) { "进程寿命上限须在 1 到 $MAX_LIFETIME_MS 毫秒之间，实际为 $timeoutMs" }
        if (!cleanup) budget.checkHealthy()
        check(!closed) { "本次构建的进程监管已经收尾，不能再登记新进程" }
        val child = Child(handle, timeoutMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) })
        check(children.none { it.log == child.log && (!it.handle.pump.isFinished() || it.process.isAlive) }) {
            "日志 ${child.log.name} 还有进程在写，不能交给新进程"
        }
        children += child
        if (monitor == null) {
            Runtime.getRuntime().addShutdownHook(shutdown)
            monitor = Thread({ watch() }, "mc-testkit-output-owner").apply {
                isDaemon = true
                start()
            }
        }
    }

    @Synchronized
    fun requestStopAll() {
        if (children.none { !it.retired }) return
        refresh(scan())
        children.forEach { if (!it.retired) requestStop(it) }
    }

    private fun requestStop(c: Child) {
        if (!c.stopping && !c.process.isAlive && c.process.exitValue() != 0) {
            budget.fail("CHILD_EXIT code=${c.process.exitValue()}")
        }
        if (!c.stopping) {
            c.stopping = true
            c.stoppedAt = System.nanoTime()
        }
        kill(c, force = c.escalated)
    }

    private fun kill(c: Child, force: Boolean) {
        c.tree.forEach { if (force) it.destroyForcibly() else it.destroy() }
        if (force) c.process.destroyForcibly() else c.process.destroy()
    }

    @Synchronized
    fun stop(process: Process) {
        val c = child(process)
        refresh(scan())
        requestStop(c)
    }

    /**
     * 等 [process] 及其已观察到的子孙进程都结束，超过 [ESCALATE_AFTER_MS] 就强杀。发出停止不等于已经停下：Linux 上
     * destroy() 只是 SIGTERM，被杀的进程在被回收之前对 ProcessHandle 仍显示存活。
     */
    fun awaitStopped(process: Process, timeoutMs: Long): Boolean {
        val tree = synchronized(this) { child(process).tree.toList() }
        val start = System.nanoTime()
        val deadline = start + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        awaitGone(process, tree, minOf(deadline, start + TimeUnit.MILLISECONDS.toNanos(child(process).escalateAfterMs)))
        tree.forEach { it.destroyForcibly() }
        process.destroyForcibly()
        awaitGone(process, tree, deadline)
        return !process.isAlive && tree.none { it.isAlive }
    }

    private fun awaitGone(process: Process, tree: List<ProcessHandle>, deadline: Long) {
        val rootWaitMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        if (rootWaitMs > 0) process.waitFor(rootWaitMs, TimeUnit.MILLISECONDS)
        while (deadline - System.nanoTime() > 0 && tree.any { it.isAlive }) Thread.sleep(10)
    }

    private fun child(process: Process): Child =
        children.firstOrNull { it.process === process } ?: throw IllegalStateException("进程 ${process.pid()} 不是本次构建登记的")

    @Synchronized
    fun bindPidFile(process: Process, file: File) {
        child(process).pidFile = file.canonicalFile
    }

    @Synchronized
    fun stopPidFile(file: File): Boolean {
        val pidFile = file.canonicalFile
        val c = children.lastOrNull { it.pidFile == pidFile } ?: return false
        refresh(scan())
        requestStop(c)
        return true
    }

    @Synchronized
    fun stopLog(logFile: File): Boolean {
        val log = logFile.canonicalFile
        val c = children.lastOrNull { it.log == log } ?: return false
        refresh(scan())
        requestStop(c)
        return true
    }

    /**
     * 按日志文件找受监管进程、先把该进程的温和收尾窗口放宽到 [escalateAfterMs] 再请求停止，
     * 返回该进程供调用方 [awaitStopped] 等净——driver 的 `killTimeoutSeconds` 语义走这条路
     * （默认阈值是快照级场景优化，不适合还在落证据的进程）。未登记返回 null。
     */
    @Synchronized
    fun stopLogWithGrace(logFile: File, escalateAfterMs: Long): Process? {
        val log = logFile.canonicalFile
        val c = children.lastOrNull { it.log == log } ?: return null
        c.escalateAfterMs = escalateAfterMs
        refresh(scan())
        requestStop(c)
        return c.process
    }

    /** [pid] 是否是本次构建登记且仍在运行的进程。它活着，这个 pid 就不会被别的进程占用。 */
    @Synchronized
    fun owns(pid: Long): Boolean = children.any { !it.retired && it.process.pid() == pid && it.process.isAlive }

    /**
     * [process] 这棵登记进程累计准入过观察树的不同子孙数（不随剔除减少）。仅测试用以确认
     * 「回归条件（累计观察越旧上限）确曾触发」——否则负向用例可能因观察不足而空转通过。未登记返回 0。
     */
    @Synchronized
    fun admittedTotalOf(process: Process): Int =
        children.firstOrNull { it.process === process }?.admittedTotal ?: 0

    /** 仅供回归测试等待指定子孙的真实登记，不向监管器注入句柄。 */
    @Synchronized
    fun observes(process: Process, descendant: ProcessHandle): Boolean = descendant in child(process).tree

    /**
     * 测试诊断探针：当前观察树的尺寸与快照对照，用于排查平台相关的计数异常。
     * 返回每个登记进程的「观察树尺寸 / 累计准入 / 树内句柄仍存活数」。生产逻辑不读。
     */
    @Synchronized
    fun diagnosticOf(process: Process): String {
        val c = children.firstOrNull { it.process === process } ?: return "未登记"
        val aliveInTree = c.tree.count { it.isAlive }
        return "tree=${c.tree.size} admitted=${c.admittedTotal} aliveInTree=$aliveInTree" +
            " retired=${c.retired} rootAlive=${c.process.isAlive} pumpDone=${c.handle.pump.isFinished()}" +
            " failure=${budget.failureReason() ?: "无"} stopping=${c.stopping}"
    }

    /** 本 JVM 当前全部子孙进程；一次调用只扫一遍进程表。 */
    private fun scan(): List<ProcessHandle> = ProcessHandle.current().descendants().use { it.toList() }

    /** 把 [snapshot] 里的进程归到仍存活的登记进程下。 */
    private fun refresh(snapshot: List<ProcessHandle>) {
        val roots = HashMap<Long, Child>()
        children.forEach { if (!it.retired && it.process.isAlive) roots[it.process.pid()] = it }
        if (roots.isEmpty()) return
        val byPid = HashMap<Long, ProcessHandle>(snapshot.size * 2)
        snapshot.forEach { byPid[it.pid()] = it }
        // 快照只覆盖当前仍能沿父子关系找到的进程。根退出后，已登记的子孙可能脱离这棵树。
        val aliveSet = snapshot.toHashSet()
        // 先剔除观察树里确认已死的子孙，使 [MAX_DESCENDANTS] 溢出口径反映「当前存活多少」而非「累计过多少」
        // （见 Child.tree 注解）。对于已退出的根，仍须按句柄核对已脱离进程树的子孙。
        children.forEach { if (!it.retired) pruneTree(it, aliveSet) }
        if (snapshot.isEmpty()) return
        parents.keys.retainAll(aliveSet)
        val owners = HashMap<Long, Child?>()
        var overflow = false
        snapshot.forEach { ph ->
            if (ph.pid() in roots) return@forEach
            val c = ownerOf(ph, roots, byPid, owners) ?: return@forEach
            // 去重按完整 ProcessHandle 身份（pid 相等）而非「此刻是否存活」：快照在遍历前抓取，
            // 候选进程可能在剔除之后、遍历到它之前退出——若把存活当去重条件，已退出的旧条目仍占名额、
            // 同一进程又被当新候选，恰好顶到上限时即便没有第 max+1 个也会误报超限。
            if (ph in c.tree) return@forEach
            // 已退出的候选不计：它只是快照抓过之后正常退出的进程，不该占名额也不该触发超限。
            if (!ph.isAlive) return@forEach
            if (c.tree.size < maxDescendants) {
                if (c.tree.add(ph)) c.admittedTotal++
            } else if (!tryAdmitOrOverflow(c, ph, aliveSet)) {
                overflow = true
            }
        }
        if (overflow) budget.fail("RUN_FAIL descendant-count")
    }

    /**
     * 候选 [ph] 在表尺寸达上限时的准入裁决，返回 true 表示已妥善处置（准入或本就不该算溢出），false 表示真溢出。
     *
     * 快照是过去式，遍历期间表内条目可能已退出，「尺寸达上限」可能是死条目占位造成的假象。故先把 [c] 的树
     * 再剔一遍死条目：剔除后腾出名额则准入 [ph]（不是溢出）；仍满员才数**仍存活**的条目——只有存活数仍达上限、
     * 且 [ph] 此刻仍是与之不同的**新**存活进程，才是真的第 max+1 个并发存活子孙（返回 false）。恰好顶在上限、
     * 有进程在剔除后正常退出的情形，复核后腾出名额被准入，不误报。
     */
    private fun tryAdmitOrOverflow(c: Child, ph: ProcessHandle, aliveSet: Set<ProcessHandle>): Boolean {
        pruneTree(c, aliveSet)
        if (!ph.isAlive) return true
        if (c.tree.size < maxDescendants) {
            if (c.tree.add(ph)) c.admittedTotal++
            return true
        }
        return false
    }

    /**
     * 把 [c] 观察树里**确认已死**的子孙条目剔除，使 [MAX_DESCENDANTS] 溢出口径反映当前存活数而非累计值。
     *
     * 根进程仍在时，同时检查两个来源：
     * 1. **快照比对**——`current().descendants()` 是「此刻哪些子孙活着」的名单，句柄不在其中即已退出；
     * 2. **`ProcessHandle.isAlive`**——直接问句柄本身。
     *
     * 之所以要**两者取交集**而不是任一单独用：实测 Windows 上二者各有失效场景。
     * - 只用 isAlive：Windows 进程对象按引用计数存活，进程退出后只要还有打开句柄对象就不销毁，
     *   isAlive 对已退出进程可能仍返回 true，死条目永远占着名额；
     * - 只用快照：Windows 枚举进程表时，已退出但尚未从系统列表移除的进程会出现在 descendants() 里，
     *   死条目同样剔不掉（实测诊断输出 `tree=4 aliveInTree=0` —— 树满 4 个、按 isAlive 全是死的，
     *   却因仍在快照中而逃过剔除）。
     *
     * 根退出后，另一棵树触发的扫描可能已看不到继承管道的进程。此时保留仍存活的已登记句柄，
     * 直到退出或主动收尾。`ProcessHandle.equals` 核对 pid 与启动时刻，pid 复用的旧句柄不会与快照里的新进程混淆。
     */
    private fun pruneTree(c: Child, aliveSet: Set<ProcessHandle>) {
        if (c.tree.isEmpty()) return
        c.tree.removeIf { handle -> !handle.isAlive || (handle !in aliveSet && c.process.isAlive) }
    }

    private fun ownerOf(
        start: ProcessHandle,
        roots: Map<Long, Child>,
        byPid: Map<Long, ProcessHandle>,
        owners: MutableMap<Long, Child?>,
    ): Child? {
        val path = ArrayList<Long>()
        var current: ProcessHandle? = start
        var owner: Child? = null
        while (path.size < MAX_DEPTH) {
            val node = current ?: break
            val pid = node.pid()
            if (pid in owners) {
                owner = owners[pid]
                break
            }
            path += pid
            val ppid = parents[node] ?: node.parent().map { it.pid() }.orElse(-1L).also { if (it >= 0) parents[node] = it }
            owner = roots[ppid]
            if (owner != null) break
            current = byPid[ppid]
        }
        path.forEach { owners[it] = owner }
        return owner
    }

    private fun watch() {
        try {
            var nextScan = System.nanoTime()
            while (!closed) {
                val now = System.nanoTime()
                if (now - nextScan >= 0) {
                    nextScan = now + TimeUnit.MILLISECONDS.toNanos(SCAN_INTERVAL_MS)
                    if (synchronized(this) { children.any { !it.retired && it.process.isAlive } }) {
                        val snapshot = scan()
                        synchronized(this) { refresh(snapshot) }
                    }
                }
                synchronized(this) { children.forEach { check(it, now) } }
                Thread.sleep(TICK_MS)
            }
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (ex: Exception) {
            budget.fail("RUN_FAIL supervisor ${ex.javaClass.simpleName}")
        }
    }

    private fun check(c: Child, now: Long) {
        if (c.retired) return
        if (!c.stopping && !c.process.isAlive) {
            val code = c.process.exitValue()
            if (code != 0) {
                budget.fail("CHILD_EXIT code=$code")
            } else if (c.handle.pump.isFinished() && c.tree.none { it.isAlive } && budget.failureReason() == null) {
                // 句柄、子孙进程与输出用量都留作证据，只让它退出期限监控。
                c.retired = true
                return
            }
            if (c.exitedAt == 0L) c.exitedAt = now
            // 根进程正常退出后，继承了管道的子孙进程仍可能在写。
            if (now - c.exitedAt > TimeUnit.MILLISECONDS.toNanos(INHERITED_GRACE_MS) &&
                (!c.handle.pump.isFinished() || c.tree.any { it.isAlive })
            ) {
                budget.fail("RUN_FAIL inherited-pipe-or-descendant")
            }
        }
        if (!c.stopping && c.deadline != null && now - c.deadline >= 0) budget.fail("TIMEOUT log=${c.log.name.take(100)}")
        if (c.stopping && !c.escalated && now - c.stoppedAt >= TimeUnit.MILLISECONDS.toNanos(c.escalateAfterMs)) {
            c.escalated = true
            kill(c, force = true)
        }
    }

    private fun closeChildren(markDetached: Boolean) {
        val snapshot = synchronized(this) {
            if (closed) return
            if (markDetached && children.any { !it.stopping && it.process.isAlive }) budget.fail("RUN_FAIL detached-child-at-build-end")
            requestStopAll()
            closed = true
            children.filter { !it.retired }.map { it to it.tree.toList() }
        }
        // 整个构建共用一个期限，不是每个进程各等一轮。
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLOSE_DEADLINE_MS)
        snapshot.forEach { (c, tree) ->
            tree.forEach { it.destroyForcibly() }
            c.process.destroyForcibly()
        }
        val left = mutableListOf<ProcessIdentity>()
        var known = true
        snapshot.forEach { (c, tree) ->
            awaitGone(c.process, tree, deadline)
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
            c.handle.pumpThread?.join(remaining)
            val alive = tree.filter { it.isAlive } + listOfNotNull(c.process.toHandle().takeIf { c.process.isAlive })
            val pumping = c.handle.pumpThread?.isAlive == true
            if (pumping || alive.isNotEmpty()) budget.fail("RUN_FAIL cleanup-deadline")
            if (pumping) known = false
            alive.forEach { ph ->
                val identity = ProcessIdentity.of(ph)
                if (identity == null) known = false else left += identity
            }
        }
        survivors = if (known) left else null
    }

    /**
     * 收尾结果：期限到时仍存活的受监管进程，正常为空。还没收尾、有泵没排空（观察树之外可能还有进程握着
     * 管道），或有存活进程取不到启动时刻时返回 null，表示无法确认。
     */
    fun survivors(): List<ProcessIdentity>? = survivors

    override fun close() {
        closeChildren(true)
        monitor?.interrupt()
        if (Thread.currentThread() !== shutdown) runCatching { Runtime.getRuntime().removeShutdownHook(shutdown) }
    }

    companion object {
        /** [register] 期限的上限，也让 nanoTime() 加期限远离溢出。 */
        const val MAX_LIFETIME_MS = 7L * 24 * 3600 * 1000
        private const val TICK_MS = 20L
        private const val SCAN_INTERVAL_MS = 100L
        private const val ESCALATE_AFTER_MS = 200L
        private const val INHERITED_GRACE_MS = 300L
        private const val CLOSE_DEADLINE_MS = 2000L

        /** 单个登记进程可观察的**存活**子孙进程数上限，超过判失败：防止 fork 风暴把监控表撑爆。 */
        internal const val MAX_DESCENDANTS = 1024
        private const val MAX_DEPTH = 64
    }
}
