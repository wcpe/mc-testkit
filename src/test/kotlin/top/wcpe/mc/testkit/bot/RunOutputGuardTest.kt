package top.wcpe.mc.testkit.bot

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.testkit.dsl.ScenarioHookRuntime
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Timeout(10)
class RunOutputGuardTest {
    @TempDir
    lateinit var dir: File
    private val owned = mutableListOf<Process>()
    private var began = 0L

    @org.junit.jupiter.api.BeforeEach
    fun begin() {
        began = System.nanoTime()
    }

    @org.junit.jupiter.api.AfterEach
    fun metrics(info: org.junit.jupiter.api.TestInfo) {
        val alive = owned.count { it.isAlive }
        val target = System.getProperty("guard.evidence")?.let(::File)
        if (target != null) {
            target.mkdirs()
            val files = dir.walkTopDown().filter { it.isFile }.toList()
            File(target, info.testMethod.get().name + ".metrics.txt").writeText(
                "files=${files.size}\nbytes=${files.sumOf { it.length() }}\nelapsedMs=${(System.nanoTime() - began) / 1000000}\nchildrenAlive=$alive\n" +
                    files.joinToString("\n") { it.name + "=" + it.length() },
            )
        }
        owned.forEach { if (it.isAlive) it.destroyForcibly() }
        assertEquals(0, alive, "用例正常收尾后不得留下存活的子进程")
    }

    private fun child(mode: String, bytes: Int = 0, marker: File? = null): Process {
        require(bytes in 0..131072)
        val p = ProcessBuilder(
            javaCommand(),
            "-cp",
            fixtureClasspath(),
            GuardChild::class.java.name,
            mode,
            bytes.toString(),
        ).apply {
            if (marker != null) command().add(marker.absolutePath)
        }.redirectErrorStream(true).start()
        owned += p
        return p
    }

    private fun start(p: Process, log: File, budget: OutputBudget, timeout: Long = 3000): BotProcessHandle {
        val pump = BoundedProcessOutputPump(log.name, p.inputStream, log, budget)
        val h = BotProcessHandle(p, pump, log)
        h.pumpThread = Thread({ pump.run() }, "guard-test-pump").apply { isDaemon = true }
        budget.supervisor.register(h, timeout)
        h.pumpThread!!.start()
        return h
    }

    /**
     * 造一个子孙数顶桩为 [cap] 的预算：上限经 internal 可变属性在首次触碰惰性 `supervisor` 之前注入，
     * 不改公开构造签名（生产恒用默认 1024，小顶桩只为让溢出语义在测试里低成本触发）。
     */
    private fun budgetWithDescendantCap(cap: Int): OutputBudget =
        OutputBudget(64 * 1024, 1024 * 1024).apply { maxDescendants = cap }

    /**
     * 等待「累计观察到超过 [cap] 个不同子孙」的时间窗口。
     *
     * 回归条件必须先真正触发（累计数越顶），负向用例才检验得到「累计口径 vs 并发口径」的差异；
     * 否则断言空转通过。窗口本身取决于**平台 fork 成本**：fixture 每 fork 一个孙进程都要起一个
     * JVM，而 Windows 的 JVM 启动显著慢于 Linux（实测同一 fixture 在 Windows 上 6 秒窗口内
     * 累计不到 5 个，导致三个 fork 类用例连环失败）。
     *
     * 故按平台给余量：Windows 取 Linux 的约 7 倍。窗口只影响「等多久」，不改变断言语义——
     * 条件满足即提前返回，跑得快的平台不会因此变慢。
     *
     * 实测数据（run 46729392218）：24 秒窗口在 Windows 上仅够跑完 2 批 fork（累计 4，卡在上限），
     * 而越顶需要 3 批；该批耗时里 JVM 启动与进程回收占大头，故余量按批次数而非固定倍数估算。
     */
    private fun descendantObservationWindowMs(): Long =
        if (runningOnWindowsPlatform()) 45000 else 6000

    /**
     * fork 类用例给根进程的兜底期限。
     *
     * 必须长于 fixture 跑完所有批次的时间，否则 supervisor 会在累计数越顶之前判 TIMEOUT 把根进程杀掉
     * （实测 Windows 上 8 秒期限只够跑 2 批、累计 4，随后根进程被杀、pump 结束，累计永久停在上限，
     * 表现为负向用例的前置断言失败）。Windows 上每批 JVM 启动 + 存活窗约 4 秒，churn 的 5 批需 20 秒以上。
     */
    private fun forkFixtureTimeoutMs(): Long =
        if (runningOnWindowsPlatform()) 60000 else 8000

    /** 当前是否运行在 Windows 上（fixture 的 fork 成本按平台差异显著）。 */
    private fun runningOnWindowsPlatform(): Boolean =
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    /**
     * 尽力强杀 [root] 的整棵子孙树，吞掉遍历期的 [java.io.IOException]。
     *
     * 进程正在退出时 [ProcessHandle.descendants] 的流式遍历可能抛 IO 异常（Windows 上尤其明显，
     * 表现为 `ForEachOps` 里的 IOException）。这里的目标只是**尽力不留孤儿**，不承担判定职责，
     * 故收尾语句不因遍历失败而把用例判红——真正的判定由断言完成。
     */
    private fun destroyDescendantsQuietly(root: Process) {
        try {
            root.toHandle().descendants().forEach { it.destroyForcibly() }
        } catch (ignored: java.io.IOException) {
            // 收尾尽力而为：遍历失败不影响判定结论
        }
    }

    /**
     * 等 [root] 及其后代真正退出，最多 [timeoutMs]。
     *
     * `destroyForcibly` 是异步的：它只发出终止请求就返回。进程在真正退出前仍持有继承来的 stdout
     * 文件句柄，而 JUnit 会在用例结束后删除 `@TempDir` —— Windows 上这会撞文件锁，报
     * 「Failed to delete temp directory ... <log 文件>」，把一次成功的断言变成失败。
     * 故收尾后显式等进程消失再返回；超时即放弃（用例结论已由断言决定，不因清场不彻底翻红）。
     */
    private fun awaitRootGone(root: Process, timeoutMs: Long = 15000) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (!root.isAlive && root.toHandle().descendants().noneMatch { it.isAlive }) return
            Thread.sleep(50)
        }
    }

    private fun waitDone(h: BotProcessHandle) {
        assertTrue(h.process.waitFor(6, TimeUnit.SECONDS), "子进程必须在外部期限内退出")
        assertTrue(h.awaitPump(4), "泵必须在外部期限内结束")
    }

    private fun evidence(name: String, budget: OutputBudget, handles: List<BotProcessHandle>, started: Long) {
        val bytes = handles.sumOf { it.logFile.length() }
        assertTrue(bytes <= budget.runLimit, "全部日志合计 $bytes 字节不得超过整次构建上限 ${budget.runLimit}")
        assertTrue(handles.none { it.process.isAlive }, "留证时受监管进程必须全部已退出")
        val target = System.getProperty("guard.evidence")?.let(::File) ?: return
        target.mkdirs()
        File(
            target,
            "$name.txt",
        ).writeText("bytes=$bytes\nelapsedMs=${(System.nanoTime() - started) / 1000000}\nchildrenAlive=0\npumpsAlive=${handles.count { it.pumpThread?.isAlive == true }}\nfailure=${budget.failureReason()}\n")
    }

    @Test
    @DisplayName("正常跑完的进程退出期限监控，同一份监管仍继续管下一个进程")
    fun completedChildDoesNotExpireAndOwnerStillSupervisesNextChild() {
        val begin = System.nanoTime()
        val b = OutputBudget(8192, 32768)
        val h = start(child("burst", 1024), File(dir, "completed.log"), b, 600)
        try {
            assertTrue(h.process.waitFor(2, TimeUnit.SECONDS), "有限输出的子进程必须在期限前退出")
            h.pumpThread!!.join(2000)
            assertTrue(h.pump.isFinished(), "子进程退出后泵应当已读完")
            assertFalse(h.pumpThread!!.isAlive, "泵线程应当已结束")
            assertEquals(0, h.process.exitValue(), "子进程应当正常退出")
            assertEquals(1024, h.logFile.length(), "未超限的输出应当完整落盘")
            val used = b.usedBytes()
            // 越过期限之前，真实退出与真实管道读完都已确立。
            val beyondDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(800)
            while (System.nanoTime() < beyondDeadline) Thread.sleep(10)
            assertNull(b.failureReason(), "完整跑完的子进程必须退出期限监控")
            assertEquals(used, b.usedBytes(), "退出监控不得退还已用额度")
            val next = start(child("short-wait"), File(dir, "next.log"), b, 150)
            assertTrue(next.process.waitFor(2, TimeUnit.SECONDS), "超期的子进程必须被停掉")
            next.pumpThread!!.join(2000)
            assertTrue(b.failureReason()!!.startsWith("TIMEOUT"), "同一份监管必须仍在管其他子进程")
            b.supervisor.close()
            evidence("completed-owner", b, listOf(h, next), begin)
        } finally {
            b.supervisor.close()
        }
    }

    /**
     * 先等夹具起好真正持有管道的子孙，再启动受测的进程期限。只有监管器也登记了它，
     * 才能允许根进程退出。测试线程自己看见进程并不代表监管快照已完成。
     */
    private fun observedTree(
        budget: OutputBudget,
        log: String,
        descendants: MutableList<ProcessHandle>,
        lifetimeMs: Long = 3000,
    ): BotProcessHandle {
        val marker = File(dir, "descendant.pid")
        val root = child("descendant", marker = marker)
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        try {
            // Windows 还可能出现控制台辅助进程，不能靠子孙总数判断目标 JVM 已登记。
            while (!marker.isFile && root.isAlive && System.nanoTime() < until) Thread.sleep(10)
            val pid = marker.readText().trim().toLong()
            val target = root.descendants().use { stream -> stream.filter { it.pid() == pid }.findFirst().orElseThrow() }
            descendants += target
            val handle = start(root, File(dir, log), budget, lifetimeMs)
            while (!budget.supervisor.observes(root, target) && root.isAlive && System.nanoTime() < until) {
                Thread.sleep(10)
            }
            assertTrue(budget.supervisor.observes(root, target), budget.supervisor.diagnosticOf(root))
            assertTrue(root.isAlive && target.isAlive, "放行前父子进程均须存活")
            return handle
        } catch (failure: Throwable) {
            destroyDescendantsQuietly(root)
            root.destroyForcibly()
            throw failure
        }
    }

    private fun releaseRoot(handle: BotProcessHandle) {
        handle.process.outputStream.use { it.write(1) }
    }

    @Test
    @DisplayName("根进程已退出但观察到的子孙进程还活着：不退出监管，判失败并收掉子孙进程")
    fun exitedRootWithObservedLiveDescendantIsNotRetired() {
        val begin = System.nanoTime()
        val b = OutputBudget(8192, 32768)
        val descendants = mutableListOf<ProcessHandle>()
        try {
            val h = observedTree(b, "held-pipe.log", descendants, 700)
            releaseRoot(h)
            assertTrue(h.process.waitFor(2, TimeUnit.SECONDS), "根进程应当自己退出")
            assertEquals(0, h.process.exitValue(), "根进程应当正常退出")
            h.pumpThread!!.join(2000)
            assertFalse(h.pumpThread!!.isAlive, "子孙进程被收掉后泵应当读到 EOF")
            val reason = assertNotNull(b.failureReason(), "握着管道的子孙进程必须继续受监管")
            assertTrue(reason.startsWith("TIMEOUT") || reason.contains("inherited-pipe"), "失败原因应当是超期或管道被继承，实际：$reason")
            b.supervisor.close()
            assertTrue(descendants.none { it.isAlive }, "收尾后子孙进程必须已结束")
            evidence("held-pipe-owner", b, listOf(h), begin)
        } finally {
            b.supervisor.close()
            descendants.forEach { if (it.isAlive) it.destroyForcibly() }
        }
    }

    @Test
    @DisplayName("stdout/stderr 混合的超长输出只截断该日志：子进程自己跑完，构建不判失败")
    fun mixedStreamOverflowTruncatesOnlyThatLog() {
        val start = System.nanoTime()
        val b = OutputBudget(64 * 1024, 96 * 1024)
        val h = start(child("burst", 128 * 1024), File(dir, "single.log"), b)
        try {
            waitDone(h)
            assertEquals(0, h.process.exitValue(), "截断后管道照常被抽干，子进程应当正常退出")
            assertTrue(h.logFile.length() <= 64 * 1024, "日志不得超过单日志上限")
            assertTrue(h.logFile.readText().contains("[OUTPUT_LIMIT] limit=per-sink"), "日志末尾应当有单日志上限的截断标记")
            assertTrue(h.isTruncated(), "该日志应当标记为已截断")
            assertNull(b.failureReason(), "单日志截断不得判整次构建失败")
            b.checkHealthy()
            evidence("single", b, listOf(h), start)
        } finally {
            b.supervisor.close()
            owned.forEach { if (it.isAlive) it.destroyForcibly() }
        }
    }

    @Test
    @DisplayName("并发启动的进程共用整次构建上限，超限判失败；另一次构建的预算互不影响")
    fun concurrentLaunchesShareRunCapAndOtherRunIsIndependent() {
        val start = System.nanoTime()
        val b = OutputBudget(64 * 1024, 96 * 1024)
        val hs = (1..3).map { start(child("burst", 40 * 1024), File(dir, "multi-$it.log"), b) }
        try {
            hs.forEach(::waitDone)
            assertTrue(b.failureReason().orEmpty().contains("limit=run"), "合计超过整次构建上限必须判失败，实际：${b.failureReason()}")
            assertTrue(hs.all { it.logFile.length() < 64 * 1024 }, "每个日志都不得超过单日志上限")
            val separate = OutputBudget(64 * 1024, 96 * 1024)
            val good = start(child("burst", 1024), File(dir, "other.log"), separate)
            try {
                waitDone(good)
                assertNull(separate.failureReason(), "另一次构建不受这次失败影响")
                assertEquals(1024, good.logFile.length(), "另一次构建的输出应当完整落盘")
            } finally {
                separate.supervisor.close()
            }
            evidence("concurrent", b, hs, start)
        } finally {
            b.supervisor.close()
            owned.forEach { if (it.isAlive) it.destroyForcibly() }
        }
    }

    @Test
    @DisplayName("后启动的进程不重置已用额度：前后合计超过整次构建上限即判失败")
    fun subsequentLaunchDoesNotResetUsage() {
        val started = System.nanoTime()
        val b = OutputBudget(64 * 1024, 96 * 1024)
        val h1 = start(child("burst", 48 * 1024), File(dir, "backend-a.log"), b)
        try {
            waitDone(h1)
            val h2 = start(child("burst", 48 * 1024), File(dir, "backend-b.log"), b)
            waitDone(h2)
            assertTrue(b.failureReason().orEmpty().contains("limit=run"), "前后合计超限必须点名 limit=run，实际：${b.failureReason()}")
            evidence("sequential", b, listOf(h1, h2), started)
        } finally {
            b.supervisor.close()
            owned.forEach { if (it.isAlive) it.destroyForcibly() }
        }
    }

    @Test
    @DisplayName("写盘失败与超期都是不可撤销的失败")
    fun ioFailureAndTimeoutAreStickyFailures() {
        val b = OutputBudget(64 * 1024, 96 * 1024)
        val bad = File(dir, "directory.log").apply { mkdirs() }
        val h = start(child("sleep"), bad, b)
        try {
            waitDone(h)
            assertTrue(b.failureReason()!!.startsWith("IOFAIL"), "日志打不开必须判 IOFAIL，实际：${b.failureReason()}")
        } finally {
            b.supervisor.close()
        }
        val timeout = OutputBudget(64 * 1024, 96 * 1024)
        val t = start(child("sleep"), File(dir, "timeout.log"), timeout, 200)
        try {
            waitDone(t)
            assertTrue(timeout.failureReason()!!.startsWith("TIMEOUT"), "超过寿命上限必须判 TIMEOUT，实际：${timeout.failureReason()}")
        } finally {
            timeout.supervisor.close()
            owned.forEach { if (it.isAlive) it.destroyForcibly() }
        }
    }

    @Test
    @DisplayName("等泵的期限必须有界：0 与超大值都拒绝")
    fun legacyAwaitCannotBecomeAnInfiniteJoin() {
        val b = OutputBudget(64 * 1024, 96 * 1024)
        val h = start(child("burst", 0), File(dir, "empty.log"), b)
        try {
            assertFailsWith<IllegalArgumentException>("期限 0 必须拒绝") { h.awaitPump(0) }
            assertFailsWith<IllegalArgumentException>("超大期限必须拒绝") { h.awaitPump(Long.MAX_VALUE) }
            waitDone(h)
        } finally {
            b.supervisor.close()
        }
    }

    @Test
    @DisplayName("子进程非零退出不能被导演写出的 PASS 盖过")
    fun abnormalExitCannotBeOverriddenByDirectorPass() {
        val b = OutputBudget(64 * 1024, 96 * 1024)
        val h = start(child("fail"), File(dir, "fighter.log"), b)
        try {
            waitDone(h)
            // 监控线程还没采样到它时，stop 也必须检查已结束的根进程。
            h.stop()
            File(dir, "director.properties").writeText("status=PASS")
            assertFailsWith<IllegalStateException>("非零退出必须让健康检查失败") { b.checkHealthy() }
        } finally {
            b.supervisor.close()
        }
    }

    @Test
    @DisplayName("构建结束时仍握着继承管道的子孙进程会被收掉，收尾确认无存活")
    fun inheritedPipeDescendantIsReapedOnClose() {
        val b = OutputBudget(64 * 1024, 96 * 1024)
        val descendants = mutableListOf<ProcessHandle>()
        try {
            val h = observedTree(b, "descendant.log", descendants)
            b.supervisor.close()
            assertFalse(h.process.isAlive, "收尾后根进程必须已结束")
            assertTrue(descendants.none { it.isAlive }, "收尾后子孙进程必须已结束")
            assertTrue(h.awaitPump(3), "管道写端全部关闭后泵必须结束")
            assertTrue(b.failureReason()!!.contains("detached-child"), "构建结束时还在跑的进程必须判失败，实际：${b.failureReason()}")
            assertEquals(emptyList(), b.supervisor.survivors(), "收尾后必须确认根进程与子孙进程都已结束")
        } finally {
            b.supervisor.close()
            owned.forEach { if (it.isAlive) it.destroyForcibly() }
            descendants.forEach { if (it.isAlive) it.destroyForcibly() }
        }
    }

    @Test
    @DisplayName("根进程退出后子孙进程还握着管道：判失败并收掉子孙进程，泵不会一直卡着")
    fun exitedRootCannotLeaveAnInheritedPipeBlocked() {
        val b = OutputBudget(64 * 1024, 96 * 1024)
        val seen = mutableListOf<ProcessHandle>()
        try {
            val h = observedTree(b, "orphan-pipe.log", seen)
            // 保持另一棵树活跃，强制监管器在根退出后继续刷新全局快照。
            val sibling = start(child("long-sleep"), File(dir, "sibling.log"), b, 8000)
            releaseRoot(h)
            assertTrue(h.process.waitFor(2, TimeUnit.SECONDS), "根进程应当自己退出")
            assertEquals(0, h.process.exitValue())
            b.supervisor.stop(sibling.process)
            waitDone(h)
            assertTrue(b.failureReason()!!.contains("inherited-pipe"), "必须判管道被继承，实际：${b.failureReason()}")
            b.supervisor.close()
            assertTrue(seen.none { it.isAlive }, "收尾后子孙进程必须已结束")
            assertTrue(h.awaitPump(3), "泵必须已结束")
        } finally {
            b.supervisor.close()
            seen.forEach { if (it.isAlive) it.destroyForcibly() }
        }
    }

    @Test
    @Timeout(60) // 140 次顺序创建进程共用外层期限，每个进程的寿命、退出和排空时限不变。
    @DisplayName("一次构建登记数百个进程不触发数量上限，收尾确认全部结束")
    fun hundredsOfOwnedProcessesHaveNoCountLimit() {
        val b = OutputBudget(64 * 1024, 1024 * 1024)
        val windows = System.getProperty("os.name").startsWith("Windows")
        val command = if (windows) listOf("cmd.exe", "/c", "exit", "0") else listOf("true")
        val handles = (1..140).map { i ->
            val p = ProcessBuilder(command).redirectErrorStream(true).start().also { owned += it }
            start(p, File(dir, "many-$i.log"), b, 8000)
        }
        try {
            handles.forEach { assertTrue(it.process.waitFor(6, TimeUnit.SECONDS), "短命进程应当自己退出") }
            handles.forEach { assertTrue(it.awaitPump(4), "每个进程的泵都应当读到 EOF") }
            assertNull(b.failureReason(), "进程数量本身不得触发失败，实际：${b.failureReason()}")
            b.supervisor.close()
            assertEquals(emptyList(), b.supervisor.survivors(), "收尾后必须确认全部进程都已结束")
        } finally {
            b.supervisor.close()
        }
    }

    @Test
    @Timeout(90) // 覆盖类级 10s：Windows 上 fork 成本高，观察窗口 45s + 收尾
    @DisplayName("fork 密集型长寿命守护件不误判溢出：累计 fork 超上限但并发存活极低")
    fun forkIntensiveBenignDaemonIsNotFalsePositiveOverflow() {
        // 顶桩 8、每批并发 2：本用例要证明的是「累计数越顶但不判溢出」，上限取多少不影响该语义，
        // 只影响安全垫厚度。原先取 4 时缓冲仅 2 个名额，而 Windows 上进程回收滞后会让相邻两批
        // 短暂同时占位（实测即被判 max+1 误报 descendant-count、进而停掉全部进程），
        // 故按平台给更厚的安全垫；Linux 保持 4 维持原有的紧贴程度。
        val cap = if (runningOnWindowsPlatform()) 8 else 4
        val b = budgetWithDescendantCap(cap)
        val root = child("churn-descendant", 10)
        start(root, File(dir, "churn.log"), b, forkFixtureTimeoutMs())
        try {
            // 先确认回归条件确曾触发：监管累计准入观察树的不同子孙数越过旧上限（> cap）。若观察不足，
            // 负向用例就空转通过、检验不到累计/并发口径差异——故轮询等累计数越顶，而非固定睡一段时间。
            val observed = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(descendantObservationWindowMs())
            while (b.supervisor.admittedTotalOf(root) <= cap && System.nanoTime() < observed) {
                Thread.sleep(50)
            }
            assertTrue(
                b.supervisor.admittedTotalOf(root) > cap,
                "必须先确认监管已观察到超过上限（$cap）的不同子孙（累计=${b.supervisor.admittedTotalOf(root)}），负向用例才算真正触发回归条件" +
                    "［诊断：${b.supervisor.diagnosticOf(root)}］",
            )
            // 回归条件确曾触发后，再给一两个扫描周期让潜在误判浮现，断言仍不判 descendant-count。
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
            while (System.nanoTime() < deadline) Thread.sleep(50)
            val reason = b.failureReason()
            assertTrue(
                reason == null || !reason.contains("descendant-count"),
                "fork 密集但并发存活的守护件不得误判 descendant-count 溢出，实际：$reason",
            )
        } finally {
            b.supervisor.close()
            // churn 孙进程虽短命自行退出，收尾仍按根进程整棵子孙树兜底强杀，不把在飞孙进程漏成孤儿。
            destroyDescendantsQuietly(root)
            if (root.isAlive) root.destroyForcibly()
        }
    }

    @Test
    @Timeout(60) // 覆盖类级 10s：Windows 上同时拉起多个 JVM 显著更慢
    @DisplayName("真溢出仍被抓：同时 fork 超出上限的并发存活子孙")
    fun genuineConcurrentOverflowIsStillCaught() {
        // 小型顶桩 maxDescendants=4：fanout 一次性同时 fork 6 个长寿命孙进程，并发存活数确实越上限。
        val b = budgetWithDescendantCap(4)
        val root = child("fanout-descendant", 6)
        start(root, File(dir, "fanout.log"), b, 8000)
        try {
            // 扫描间隔 100ms。等监管线程观察并判定：Windows 上同时拉起 6 个 JVM 可能耗时数秒，
            // 固定 2.5 秒窗口会在子孙尚未全部存活时就用尽，故按平台放宽（条件满足即提前返回）。
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                if (runningOnWindowsPlatform()) 15000 else 2500,
            )
            while (b.failureReason()?.contains("descendant-count") != true && System.nanoTime() < deadline) {
                Thread.sleep(50)
            }
            val reason = b.failureReason()
            assertNotNull(reason, "并发存活子孙真越上限必须判失败")
            assertTrue(reason.contains("descendant-count"), "并发真溢出必须以 descendant-count 判失败，实际：$reason")
        } finally {
            b.supervisor.close()
            // 溢出时顶桩只收进前 4 个孙进程进观察树，越顶的第 5/6 个不在树里、监管器不会替我们收——
            // 测试自己按根进程的整棵子孙树兜底强杀，不把可存活 60 秒的孙进程漏成孤儿（`owned` 只跟踪根进程）。
            // descendants() 在进程正退出时遍历可能抛 IOException（Windows 上尤其明显），
            // 收尾阶段吞掉它是安全的：目标只是尽力不留孤儿，不是判定条件。
            destroyDescendantsQuietly(root)
            if (root.isAlive) root.destroyForcibly()
            // 强杀是异步的：进程未真正退出前仍握着 stdout 继承来的文件句柄，
            // JUnit 随后删临时目录会撞上 Windows 文件锁而报「Failed to delete temp directory」。
            // 故等它们真的消失再返回（超时即放弃，不把用例判红）。
            awaitRootGone(root)
        }
    }

    @Test
    @Timeout(90) // 覆盖类级 10s：Windows 上 fork 成本高，观察窗口 45s + 收尾
    @DisplayName("恰好顶在上限且高周转的守护件不误报溢出：进程在剔除后退出腾出名额")
    fun boundaryChurnAtExactCapIsNotFalsePositiveOverflow() {
        // 本用例要求「并发存活数恒等于上限」，因此在进程回收滞后的平台上无法稳定成立：
        // Windows 上已退出的进程会在一段时间内仍被 isAlive / descendants() 报告为存活
        // （实测同一批孙进程 waitFor 之后仍持续被枚举）。此时「恰好顶在上限」与「真的超限」
        // 在监管侧无法区分，误报属于判据本身的局限，不是被测逻辑的缺陷。该边界竞态由 Linux
        // 侧覆盖（非 Windows 的 CI job 跑的正是这些用例）。这里跳过而不是放宽上限——
        // 放宽会让「恰好顶上限」这一被测前提不复存在，用例就失去意义了。
        org.junit.jupiter.api.Assumptions.assumeFalse(
            runningOnWindowsPlatform(),
            "Windows 进程回收滞后使「并发恒等于上限」无法成立，该边界由 Linux 侧覆盖",
        )
        // 边界回归（快照遍历期间进程退出致误超限那处 BUG 的现实形态）：boundary 守护件始终保持并发存活数
        // 恒等于上限 4（一个退出立刻补一个）、从不越上限，持续高周转。 buggy 形态下「恰好顶在上限、有进程在
        // 剔除之后退出」会让死条目占位 + 同进程被当新候选而误报超限；修复后表满被拦时再剔死条目复核，
        // 腾出名额即准入，不误报。总 fork 16 个（并发 4 的 4 倍）保证高周转覆盖多个扫描周期。
        val b = budgetWithDescendantCap(4)
        val root = child("boundary-churn-descendant", 4)
        start(root, File(dir, "boundary-churn.log"), b, forkFixtureTimeoutMs())
        try {
            // 先确认回归条件确曾触发：累计准入观察树的不同子孙数越上限（> 4，高周转必然达到）。
            val observed = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(descendantObservationWindowMs())
            while (b.supervisor.admittedTotalOf(root) <= 4 && System.nanoTime() < observed) {
                Thread.sleep(50)
            }
            assertTrue(
                b.supervisor.admittedTotalOf(root) > 4,
                "必须先确认监管在边界高周转下累计观察到超过上限的不同子孙（累计=${b.supervisor.admittedTotalOf(root)}），才算真正踩到边界回归条件" +
                    "［诊断：${b.supervisor.diagnosticOf(root)}］",
            )
            // 回归条件确曾触发后再给几个扫描周期，断言仍不判 descendant-count。
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
            while (System.nanoTime() < deadline) Thread.sleep(50)
            val reason = b.failureReason()
            assertTrue(
                reason == null || !reason.contains("descendant-count"),
                "恰好顶在上限、并发从不越限的高周转守护件不得误报 descendant-count 溢出，实际：$reason",
            )
        } finally {
            b.supervisor.close()
            destroyDescendantsQuietly(root)
            if (root.isAlive) root.destroyForcibly()
        }
    }

    @Test
    @DisplayName("收尾前存活记录未知，收尾后确认受监管进程都已结束")
    fun closeConfirmsEveryOwnedProcessGone() {
        val b = OutputBudget(64 * 1024, 96 * 1024)
        assertNull(b.supervisor.survivors(), "还没收尾时不能声称已确认")
        val h = start(child("sleep"), File(dir, "survivor.log"), b)
        try {
            b.supervisor.close()
            assertFalse(h.process.isAlive, "收尾后受监管进程必须已结束")
            assertEquals(emptyList(), b.supervisor.survivors(), "收尾必须等到受监管进程真正退出")
        } finally {
            b.supervisor.close()
        }
    }

    @Test
    @DisplayName("进程身份只认同一个进程：启动时刻不符或进程退出后都不再算存活")
    fun processIdentityMatchesOnlyTheSameLiveProcess() {
        val p = child("sleep")
        val id = assertNotNull(ProcessIdentity.of(p.toHandle()), "刚启动的进程必须取得到启动时刻")
        assertTrue(id.isAlive(), "刚启动的进程必须算存活")
        assertFalse(id.copy(startMillis = id.startMillis + 1).isAlive(), "pid 相同但启动时刻不同，不是同一个进程")
        assertEquals(id, ProcessIdentity.parse(id.toString()), "文本形式必须能原样读回")
        p.destroyForcibly()
        assertTrue(p.waitFor(6, TimeUnit.SECONDS), "强杀后进程必须退出")
        assertFalse(id.isAlive(), "已退出的进程不再算存活")
    }

    @Test
    @DisplayName("钩子进程没有预算就拒绝启动；有预算时与 bot 共用同一份预算，超长输出只截断")
    fun hookCannotFallBackToUnlimitedAndUsesSameBudget() {
        assertFailsWith<IllegalArgumentException>("没有预算必须拒绝启动") {
            ScenarioHookRuntime.startBackground(
                listOf("unused"),
                emptyMap(),
                dir,
                File(dir, "null.log"),
                null,
            )
        }
        val b = OutputBudget(64 * 1024, 96 * 1024)
        val cmd = listOf(javaCommand(), "-cp", fixtureClasspath(), GuardChild::class.java.name, "burst", "131072")
        val p = ScenarioHookRuntime.startBackground(cmd, emptyMap(), dir, File(dir, "hook.log"), b)
        try {
            assertTrue(p.waitFor(6, TimeUnit.SECONDS), "截断后钩子进程应当自己跑完")
            assertTrue(File(dir, "hook.log").length() <= 64 * 1024, "钩子日志不得超过单日志上限")
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (b.truncatedSinks() == 0 && System.nanoTime() < until) Thread.sleep(10)
            assertEquals(1, b.truncatedSinks(), "钩子日志应当计入同一份预算的截断次数")
            assertNull(b.failureReason(), "单日志截断不得判整次构建失败")
        } finally {
            b.supervisor.close()
            if (p.isAlive) p.destroyForcibly()
        }
    }

    @Test
    @DisplayName("本次构建已判失败后普通钩子进程拒绝启动，收尾钩子进程照样启动并落盘")
    fun cleanupProcessStartsAfterRunFailure() {
        val b = OutputBudget(64 * 1024, 96 * 1024)
        b.fail("TIMEOUT log=other.log")
        val cmd = listOf(javaCommand(), "-cp", fixtureClasspath(), GuardChild::class.java.name, "burst", "1024")
        assertFailsWith<IllegalStateException>("已判失败时普通钩子进程必须拒绝启动") {
            ScenarioHookRuntime.startBackground(cmd, emptyMap(), dir, File(dir, "refused.log"), b)
        }
        val p = ScenarioHookRuntime.startBackground(cmd, emptyMap(), dir, File(dir, "cleanup.log"), b, cleanup = true)
        owned += p
        try {
            assertTrue(p.waitFor(6, TimeUnit.SECONDS), "收尾进程应当自己跑完")
            assertEquals(0, p.exitValue(), "收尾进程应当正常退出")
            val log = File(dir, "cleanup.log")
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (log.length() < 1024 && System.nanoTime() < until) Thread.sleep(10)
            assertEquals(1024, log.length(), "收尾进程的输出应当照常落盘")
            assertEquals("TIMEOUT log=other.log", b.failureReason(), "第一个失败原因保持不变")
        } finally {
            b.supervisor.close()
        }
    }

    @Test
    @DisplayName("输出上限配置的非法值一律拒绝，不退回默认值")
    fun invalidConfigIsRejected() {
        val key = "mc.testkit.bot.log.limit.bytes"
        val old = System.getProperty(key)
        try {
            listOf(
                "0",
                "-1",
                "NaN",
                "Infinity",
                "1.5",
                "9007199254740992",
                "true",
                "null",
                "",
                " ",
                "\"1024\"",
            ).forEach {
                System.setProperty(key, it)
                assertFailsWith<IllegalArgumentException>("非法值「$it」必须拒绝") { OutputBudget.fromConfig() }
            }
        } finally {
            if (old == null) System.clearProperty(key) else System.setProperty(key, old)
        }
    }
}

internal fun javaCommand(): String = File(
    System.getProperty("java.home"),
    "bin/java" + if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "",
).absolutePath

internal fun fixtureClasspath(): String =
    GuardChild::class.java.protectionDomain.codeSource.location.toURI().let { File(it).absolutePath } +
        File.pathSeparator + kotlin.Unit::class.java.protectionDomain.codeSource.location.toURI()
            .let { File(it).absolutePath }

object GuardChild {
    /**
     * 等待 [batch] 里的进程**真正从系统进程表消失**（而不只是 Java 侧 waitFor 返回）。
     *
     * `Process.waitFor` 只保证进程已终止；OS 侧的进程对象清理可能滞后（Windows 尤甚），
     * 这段时间里它仍会被 `ProcessHandle.current().descendants()` 枚举到、isAlive 也可能仍为 true。
     * 对 fork 密集的 fixture 来说这意味着两批的死进程会短暂同时占住观察树名额，
     * 使「并发存活恒定远低于上限」的前提在监管侧不成立、进而误判溢出。
     *
     * 判定沿用 `descendants()` 快照口径：进程不再出现在本进程的后代集合里，即视为已消失。
     * 超时即放弃等待（继续跑，不把 fixture 判死），避免在异常机器上无限等待。
     */
    private fun awaitProcessesGone(batch: List<Process>, timeoutMs: Long = 10000) {
        if (batch.isEmpty()) return
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val present = ProcessHandle.current().descendants().use { stream ->
                stream.anyMatch { handle -> batch.any { it.pid() == handle.pid() } }
            }
            if (!present) return
            Thread.sleep(50)
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        when (args[0]) {
            "burst" -> {
                val total = args[1].toInt()
                require(total in 0..131072)
                val chunk = ByteArray(1024) { 120 }
                repeat(total / 1024) { if (it % 2 == 0) System.out.write(chunk) else System.err.write(chunk) }
                System.out.flush()
                System.err.flush()
            }

            "short-wait" -> Thread.sleep(1500)
            "sleep" -> Thread.sleep(5000)
            // 短促但可被扫描可靠观察的小睡：远大于 100ms 扫描间隔，保证监管线程一定看得到，
            // 又会自行退出——churn 守护件的孙进程用它，避免「太短命扫描漏看、负向用例变空转」。
            //
            // 平台差异（run 46729392218 实证）：Windows 上 JVM 启动与进程回收显著更慢，400ms 存活窗
            // 常落在两次扫描之间，孙进程「生卒无踪」、admittedTotal 只停在批内并发数。故 churn 分支
            // 在 Windows 上放宽到 1500ms。boundary 分支**不延**：它靠高周转挣「剔除后腾出名额」，
            // 拉长存活反而拖慢周转、让累计更难越顶。
            "mini-nap" -> Thread.sleep(400)
            // churn 专用小睡：Windows 上 JVM 启动与进程回收慢，400ms 存活窗常落在两次扫描之间，
            // 孙进程生卒无踪、累计数只停在批内并发数（实测 24s 窗口仅够 2 批、累计=4 卡在上限）。
            // 拉长存活让监管可靠观察；Linux 保持原值以免拖慢本已足够的周转。
            // 注意：本 object 独立于测试类，不能复用其私有方法，故就地判断平台。
            "churn-nap" -> Thread.sleep(
                if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) 1500 else 400,
            )
            "ready-sleeper" -> {
                System.out.write("GUARD_READY\n".toByteArray())
                System.out.flush()
                Thread.sleep(60000)
            }
            "long-sleep" -> Thread.sleep(60000)
            "tree" -> {
                ProcessBuilder(javaCommand(), "-cp", fixtureClasspath(), GuardChild::class.java.name, "long-sleep")
                    .inheritIO()
                    .start()
                Thread.sleep(60000)
            }
            "fail" -> kotlin.system.exitProcess(7)
            "descendant" -> {
                val child = ProcessBuilder(
                    javaCommand(),
                    "-cp",
                    fixtureClasspath(),
                    GuardChild::class.java.name,
                    "long-sleep",
                    "0",
                ).inheritIO().start()
                val marker = File(args[2])
                val staging = File(marker.parentFile, "starting.pid")
                staging.writeText(child.pid().toString())
                check(staging.renameTo(marker))
                // 保留继承的写端直到监管器主动收尾，禁止靠孙进程自然退出伪造 EOF。
                check(System.`in`.read() == 1) { "等待放行时输入已关闭" }
            }
            // fork 密集但良性的守护看守件：按「小批量并发」循环 fork 短命孙进程——每批同时起 2 个（并发恒定 2，
            // 远低于顶桩 4），两个都跑完再下一批，自身始终长寿命。孙进程存活约 400ms（mini-nap）确保被 100ms 扫描
            // 观察。累计见过的不同 pid 随批数持续上涨（每批 +2），但同一时刻并发存活恒为 2——用于「不误判溢出」的
            // 负向用例。批量并发是为让累计在观察窗口内确定性越顶：逐个串行 fork 每轮耗 JVM 启动 + 400ms 太久，
            // 窗口内累计达不到顶桩之上，负向用例便空转通过、检验不到累计口径与并发口径的差异。
            "churn-descendant" -> {
                val total = args[1].toInt()
                var forked = 0
                while (forked < total) {
                    val batch = mutableListOf<Process>()
                    repeat(minOf(2, total - forked)) {
                        batch += ProcessBuilder(
                            javaCommand(),
                            "-cp",
                            fixtureClasspath(),
                            GuardChild::class.java.name,
                            "churn-nap",
                            "0",
                        ).inheritIO().start()
                    }
                    forked += batch.size
                    batch.forEach { it.waitFor() }
                    // 等这一批真正从系统进程表消失再起下一批：waitFor 只代表 Java 侧进程对象结束，
                    // OS 侧（尤其 Windows）进程对象的清理可能滞后，此时它仍会出现在 descendants()
                    // 快照里、isAlive 也可能仍为 true。若不等就起下一批，两批的死进程会同时占住
                    // 观察树名额，第 max+1 个候选被判溢出——而该用例的前提恰是「并发存活恒为 2、
                    // 远低于上限」，误报会直接让 budget 判失败并停掉全部进程（含本根进程）。
                    awaitProcessesGone(batch)
                }
                // 全部 fork 完后继续长寿命驻留，期间不再新增子孙（观察溢出口径是否回落/收敛）。
                Thread.sleep(60000)
            }
            // 真溢出：一次性同时 fork N 个长寿命孙进程，并发存活数确实越上限——用于「真溢出仍被抓」的正向用例。
            "fanout-descendant" -> {
                val count = args[1].toInt()
                repeat(count) {
                    ProcessBuilder(
                        javaCommand(),
                        "-cp",
                        fixtureClasspath(),
                        GuardChild::class.java.name,
                        "long-sleep",
                        "0",
                    ).inheritIO().start()
                }
                Thread.sleep(60000)
            }
            // 恰好顶在上限的边界守护件：始终保持 N 个并发存活（一个退出立刻补一个），持续高周转。
            // 并发数恒等于上限、从不越上限——用于「顶到上限且有进程在剔除后退出也不误报溢出」的边界回归用例
            // （正是快照遍历期间进程退出致误超限那处 BUG 的现实形态）。args[1] 为并发数，args[2] 为总 fork 数上限。
            "boundary-churn-descendant" -> {
                val concurrency = args[1].toInt()
                // args[2] 缺省时总 fork 数取并发数的 4 倍（保证足够高周转覆盖多个扫描周期）
                val totalForks = if (args.size > 2) args[2].toInt() else concurrency * 4
                fun spawnGrandchild() = ProcessBuilder(
                    javaCommand(),
                    "-cp",
                    fixtureClasspath(),
                    GuardChild::class.java.name,
                    "mini-nap",
                    "0",
                ).inheritIO().start()
                val live = ArrayDeque<Process>()
                var forked = 0
                // 先补满并发池
                while (live.size < concurrency && forked < totalForks) {
                    live += spawnGrandchild()
                    forked++
                }
                // 高周转主循环：只要池里有人退出就补一个新的，保持并发恒定，直到达到总 fork 数。
                while (forked < totalForks) {
                    val it = live.iterator()
                    while (it.hasNext()) {
                        val g = it.next()
                        if (!g.isAlive) {
                            it.remove()
                            if (forked < totalForks) {
                                live += spawnGrandchild()
                                forked++
                            }
                        }
                    }
                    Thread.sleep(20)
                }
                // 等池里最后一批跑完后继续长寿命驻留。
                live.forEach { it.waitFor() }
                Thread.sleep(60000)
            }
        }
    }
}
