package top.wcpe.mc.testkit

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.ServerSocket
import java.util.Properties
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 场景生命周期钩子的**端到端**保留证据（Devin Review 回归锚点）。
 *
 * dry-run 只能验证「钩子任务不入图」——把体内调用删了它照样假通过。本套件用
 * [NodeRuntimeProbeMain] 探针进程冒充服务端 / 代理（与 [NodeRuntimeInjectionFunctionalTest] 同一夹具）：
 * 钩子在运行目录写 `hook-sentinel.txt`，探针进程**起动时刻**读取该文件并记进
 * `runtime-probe.properties`——探针读到哨兵内容，证明钩子的写入存活过了全部
 * prepare / stage 目录重建、一直到进程起动。若钩子仍在 stage 之前执行（未修复形态），
 * 哨兵文件会被整目录重建抹掉，探针读不到、断言失败。
 */
class ScenarioHookEndToEndFunctionalTest {

    @TempDir
    lateinit var projectDir: File

    private fun write(name: String, text: String) {
        File(projectDir, name).apply { parentFile?.mkdirs() }.writeText(text)
    }

    private fun file(relativePath: String): File = File(projectDir, relativePath).apply { parentFile?.mkdirs() }

    // 避免探针启动前被出站连接抢占系统临时端口，同一用例的代理和后端也不能复用端口。
    private val candidates = (27900..28400).iterator()

    private fun allocatePort(): Int {
        while (candidates.hasNext()) {
            val port = candidates.nextInt()
            try {
                ServerSocket(port).use { return it.localPort }
            } catch (ignored: java.io.IOException) {
                // 已被其他本地服务占用，继续探测。
            }
        }
        error("无法在 27900-28400 内分配到空闲端口")
    }

    private fun createProbeJar(target: File): File {
        val classPath = listOf(
            codeSourceFile(NodeRuntimeProbeMain::class.java),
            codeSourceFile(Unit::class.java),
        ).map { it.toURI().toString() }.joinToString(" ")
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.MAIN_CLASS] = NodeRuntimeProbeMain::class.java.name
            mainAttributes[Attributes.Name.CLASS_PATH] = classPath
        }
        target.parentFile?.mkdirs()
        JarOutputStream(target.outputStream(), manifest).use { }
        return target
    }

    private fun codeSourceFile(clazz: Class<*>): File = File(clazz.protectionDomain.codeSource.location.toURI())

    private fun probe(relativeDirectory: String): Map<String, String> {
        val properties = Properties().apply {
            file("$relativeDirectory/runtime-probe.properties").inputStream().use(::load)
        }
        return properties.stringPropertyNames().associateWith(properties::getProperty)
    }

    private fun run(task: String, environment: Map<String, String>) =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withEnvironment(environment)
            .withArguments(task, "--stacktrace")
            .build()

    /**
     * 消费方工程的 mcTestkit 块公共片段：探针 jar 冒充服务端与代理、钩子写 hook-sentinel.txt。
     * 钩子 lambda 用 [java.io.File] 写哨兵内容到**钩子上下文给出的运行目录**——
     * 正是 beaconBroker 类钩子写接入配置的同一路径形态。
     */
    private fun writeConsumer(scenarioDsl: String, extraBackends: String = "", proxyDsl: String = "") {
        val backendPort = allocatePort()
        val backendPlugin = file("backend-plugin-sentinel.jar").apply { writeText("backend-plugin-sentinel") }
        write("settings.gradle.kts", """rootProject.name = "hook-e2e-sentinel"""")
        write(
            "build.gradle.kts",
            """
            import java.io.File
            plugins { id("top.wcpe.mc-testkit") }
            mcTestkit {
                backend("s1") {
                    port = $backendPort
                    env("NODE_SENTINEL", "backend-node-sentinel")
                    env("PROBE_PORTS", "$backendPort")
                    env("PROBE_EXIT_MILLIS", "3000")
                }
                $extraBackends
                $proxyDsl
                $scenarioDsl
                dependencies {
                    pluginUnderTest = "${backendPlugin.invariantSeparatorsPath}"
                }
            }
            """.trimIndent(),
        )
    }

    private fun probeEnvironment(probeJar: File): Map<String, String> = System.getenv() + mapOf(
        "MC_TESTKIT_E2E_PAPER_JAR" to probeJar.absolutePath,
        "MC_TESTKIT_E2E_WATERFALL_JAR" to probeJar.absolutePath,
    )

    /** 写哨兵文件的 beforeScenario 片段：向后端与代理（若有）运行目录各写一份。 */
    private val hookWritingSentinel = """
                beforeScenario {
                    it.backendRunDirs.values.forEach { dir ->
                        File(dir, "hook-sentinel.txt").writeText("backend-hook-alive")
                    }
                    it.proxyRunDir?.let { dir ->
                        File(dir, "hook-sentinel.txt").writeText("proxy-hook-alive")
                    }
                }
    """.trimIndent()

    @Test
    @DisplayName("经代理场景：钩子写入后端与代理运行目录的产物应存活到两端进程起动（体内 stage 后执行）")
    fun viaProxyHookWritesSurviveUntilProcessStart() {
        val probeJar = createProbeJar(file("runtime-probe.jar"))
        val proxyPort = allocatePort()
        writeConsumer(
            scenarioDsl = """
                scenario("proxied") {
                    backend = "s1"
                    via = "wf"
                    $hookWritingSentinel
                }
            """.trimIndent(),
            proxyDsl = """
                proxy("wf") {
                    port = $proxyPort
                    routesTo("s1")
                    env("NODE_SENTINEL", "proxy-node-sentinel")
                    env("PROBE_PORTS", "$proxyPort")
                    env("PROBE_EXIT_MILLIS", "3000")
                }
            """.trimIndent(),
        )

        // 不声明 bot：本用例验证的是钩子产物在两端进程起动时刻的保留，不涉及 bot 通道
        val result = run("e2eProxiedViaWf", probeEnvironment(probeJar))

        assertEquals(
            TaskOutcome.SUCCESS,
            result.task(":e2eProxiedViaWf")?.outcome,
            "经代理任务应成功：${result.output.takeLast(1500)}",
        )
        // 端到端证据：后端探针进程起动时读到了钩子写入后端运行目录的哨兵
        assertEquals(
            "backend-hook-alive",
            probe("build/mc-testkit/run-s1")["hook-sentinel"],
            "后端进程起动时刻钩子产物应存在（存活过 prepare 重建）",
        )
        // 代理探针进程起动时读到了钩子写入代理运行目录的哨兵——这是断点 2 的核心证据：
        // 钩子若在 stageProxyRuntime 整目录重建之前跑（未修复形态），这份产物必然已被抹掉
        assertEquals(
            "proxy-hook-alive",
            probe("build/mc-testkit/run-proxy")["hook-sentinel"],
            "代理进程起动时刻钩子产物应存在（存活过 stageProxyRuntime 整目录重建）",
        )
    }

    @Test
    @DisplayName("压测场景：钩子写入后端运行目录的产物应存活到后端进程起动（体内 prepare 后执行）")
    fun stressHookWritesSurviveUntilProcessStart() {
        val probeJar = createProbeJar(file("runtime-probe.jar"))
        writeConsumer(
            scenarioDsl = """
                scenario("load") {
                    backends("s1")
                    stress {
                        botsPerServer = 1
                        durationSeconds = 1
                    }
                    $hookWritingSentinel
                }
            """.trimIndent(),
        )

        val result = run("e2eLoadStress", probeEnvironment(probeJar))

        assertEquals(
            TaskOutcome.SUCCESS,
            result.task(":e2eLoadStress")?.outcome,
            "压测任务应成功：${result.output.takeLast(1500)}",
        )
        // 断点 2 压测形态的核心证据：钩子若在 stress 任务层跑（未修复形态），其写入必然被
        // 体内 prepareRunDirectory 的目录清理抹掉——探针起动时读不到即失败
        assertEquals(
            "backend-hook-alive",
            probe("build/mc-testkit/run-s1")["hook-sentinel"],
            "压测后端进程起动时刻钩子产物应存在（存活过体内 prepare 重建）",
        )
    }

    @Test
    @DisplayName("直连场景：钩子写入后端运行目录的产物应存活到后端进程起动（prepare 后任务层执行）")
    fun directHookWritesSurviveUntilProcessStart() {
        val probeJar = createProbeJar(file("runtime-probe.jar"))
        writeConsumer(
            scenarioDsl = """
                scenario("solo") {
                    backend = "s1"
                    $hookWritingSentinel
                }
            """.trimIndent(),
        )

        val result = run("e2eSolo", probeEnvironment(probeJar))

        assertEquals(
            TaskOutcome.SUCCESS,
            result.task(":e2eSolo")?.outcome,
            "直连任务应成功：${result.output.takeLast(1500)}",
        )
        assertEquals(
            "backend-hook-alive",
            probe("build/mc-testkit/run-s1")["hook-sentinel"],
            "直连后端进程起动时刻钩子产物应存在（before 钩子在 prepare 之后执行）",
        )
    }

    /**
     * 同场景双入口的收尾配对验收（Devin Review 第二轮第 5 条）。
     *
     * 同一构建请求直连入口（`e2e<Key>`）与经代理入口（`e2e<Key>Via<Proxy>`）：
     * - `afterScenario` 在体内 `finally` **按入口配对**执行——两个入口各跑各的场景、各收尾各的，
     *   故 trace 里应出现**两次** after（一轮直连、一轮经代理），而非任务去重后只剩一次；
     * - 因两入口共享同一后端、被串行链排为串行，第一个入口的 after 必须出现在第二个入口的起服之前
     *   （否则就是「第一个还没收尾、第二个已起服」的失配）。
     *
     * 钩子把每次 before / after 以一行追加进 `resultsDir/hook-trace.log`（追加共享同一文件，
     * 行序即真实时序），并同步写 before 的递增计数到 `before-count.txt`——after 钩子据此把
     * 「本次收尾对应第几次 before」也写进 trace，使配对关系可直接断言。
     */
    @Test
    @DisplayName("同场景双入口（直连+经代理）：两轮收尾都执行，且第一次收尾先于第二次起服")
    fun dualEntryAfterHooksRunOncePerEntryAndFirstCleanupPrecedesSecondStartup() {
        val probeJar = createProbeJar(file("runtime-probe.jar"))
        val proxyPort = allocatePort()
        writeConsumer(
            scenarioDsl = """
                scenario("dual") {
                    backend = "s1"
                    via = "wf"
                    beforeScenario {
                        val resultsDir = it.resultsDir
                        resultsDir.mkdirs()
                        val countFile = File(resultsDir, "before-count.txt")
                        val n = (countFile.takeIf { f -> f.isFile }?.readText()?.trim()?.toIntOrNull() ?: 0) + 1
                        countFile.writeText(n.toString())
                        File(resultsDir, "hook-trace.log").appendText("before#" + n + "\n")
                    }
                    afterScenario {
                        val resultsDir = it.resultsDir
                        val countFile = File(resultsDir, "before-count.txt")
                        val started = countFile.takeIf { f -> f.isFile }?.readText()?.trim()?.toIntOrNull() ?: 0
                        val doneFile = File(resultsDir, "after-count.txt")
                        val done = (doneFile.takeIf { f -> f.isFile }?.readText()?.trim()?.toIntOrNull() ?: 0) + 1
                        doneFile.writeText(done.toString())
                        File(resultsDir, "hook-trace.log").appendText("after#" + done + "(started=" + started + ")\n")
                    }
                }
            """.trimIndent(),
            proxyDsl = """
                proxy("wf") {
                    port = $proxyPort
                    routesTo("s1")
                    env("NODE_SENTINEL", "proxy-node-sentinel")
                    env("PROBE_PORTS", "$proxyPort")
                    env("PROBE_EXIT_MILLIS", "3000")
                }
            """.trimIndent(),
        )

        // 同一构建请求两个入口：直连 e2eDual + 经代理 e2eDualViaWf。
        // 不声明 bot——本用例验证的是 before/after 收尾配对，不涉及 bot 通道（避免 npm install）。
        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withEnvironment(probeEnvironment(probeJar))
            .withArguments("e2eDual", "e2eDualViaWf", "--stacktrace")
            .build()

        assertEquals(
            TaskOutcome.SUCCESS,
            result.task(":e2eDual")?.outcome,
            "直连入口应成功：${result.output.takeLast(1200)}",
        )
        assertEquals(
            TaskOutcome.SUCCESS,
            result.task(":e2eDualViaWf")?.outcome,
            "经代理入口应成功：${result.output.takeLast(1200)}",
        )

        val traceFile = file("build/mc-testkit/results/hook-trace.log")
        assertTrue(traceFile.isFile, "钩子 trace 文件应存在（results/hook-trace.log）")
        val trace = traceFile.readText().lines().filter { it.isNotBlank() }

        // 两轮收尾都执行：after 出现两次（一轮直连、一轮经代理），任务去重不会把它并成一次
        val afterCount = trace.count { it.startsWith("after#") }
        assertEquals(
            2,
            afterCount,
            "双入口应执行两轮收尾（after 各一次）——若只出现一次说明被任务去重漏收。trace=\n${trace.joinToString("\n")}",
        )

        // 第一次收尾先于第二次起服：串行链下第一个入口收尾完成后，第二个入口才起动。
        // before 的次数取决于「直连任务层去重 + 经代理体内」的实际接线——以 trace 为准：
        // 第一行 after 的行号必须早于最后一行 before 的行号（即存在「先收尾、后再起」的先后）。
        val firstAfterIdx = trace.indexOfFirst { it.startsWith("after#") }
        val lastBeforeIdx = trace.indexOfLast { it.startsWith("before#") }
        assertTrue(
            firstAfterIdx >= 0 && firstAfterIdx < lastBeforeIdx,
            "第一次收尾应早于第二次起动（firstAfter=$firstAfterIdx lastBefore=$lastBeforeIdx）。trace=\n${trace.joinToString("\n")}",
        )
    }

    /**
     * 评论 1 的端到端防回归钉：进程监管判失败（健康检查拦截）时，after 钩子仍执行收尾。
     *
     * 故障路径：直连前置钩子起了一个外部进程；该进程随后**非零退出**，进程监管器观测到后
     * `budget.fail("CHILD_EXIT")`；场景的健康检查因此抛出。**核心断言**：无论拦截点在启动前还是场景中途，
     * after 钩子的 finally 都必须执行收尾——否则 before 起的外部资源（命名空间、控制面登记等）泄漏。
     *
     * 时序设计：进程存活时间（[flakySurvivalMillis]）须落在「before 任务的 doLast 检查时仍存活、verify 起跑
     * 检查时已退出并已被监管判失败」的窗口内。before 任务在直连是独立任务、体量极小（起进程即返回），
     * 其 doLast 检查距进程启动仅毫秒级；verify 起跑需经 prepare → before → 任务调度切换，通常在进程启动后
     * 数百毫秒到一秒以上。取 1200ms：before 检查时进程大概率仍活（before 不因依赖失败而跳过 verify），
     * verify 起跑时进程已非零退出、监管（SCAN_INTERVAL 100ms 量级）已判失败——启动前健康检查因此抛出。
     * 该窗口在 CI 上有余量但非数学严格；钉的回归价值在于「健康检查拦截 → after 仍收尾」这条路径本身。
     */
    @Test
    @DisplayName("直连：前置钩子起的进程在 verify 起跑前非零退出致启动检查拦截时，场景后钩子仍执行收尾")
    fun afterHookStillRunsWhenStartupHealthCheckBlocks() {
        val probeJar = createProbeJar(file("runtime-probe.jar"))
        // 跨平台的「存活约 flakySurvivalMillis 毫秒再非零退出」进程：java 单源文件（Windows 无 sh，
        // java 单源文件全平台可用，与 OutputBudgetTest 起子进程的方式一致）。
        val flakySurvivalMillis = 1200
        val flakyChild = file("FlakyChild.java").apply {
            writeText(
                """
                public class FlakyChild {
                    public static void main(String[] args) throws Exception {
                        Thread.sleep($flakySurvivalMillis);
                        System.exit(1);
                    }
                }
                """.trimIndent(),
            )
        }
        val javaExe = run {
            val javaHome = System.getProperty("java.home")
            val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
            java.io.File(java.io.File(javaHome, "bin"), if (isWindows) "java.exe" else "java").absolutePath
        }.let { java.io.File(it).invariantSeparatorsPath }
        writeConsumer(
            scenarioDsl = """
                scenario("fragile") {
                    backend = "s1"
                    beforeScenario(top.wcpe.mc.testkit.dsl.ExecHook(listOf("$javaExe", "${flakyChild.invariantSeparatorsPath}")))
                    afterScenario {
                        it.resultsDir.mkdirs()
                        File(it.resultsDir, "after-cleanup-sentinel.txt").writeText("after-ran")
                    }
                }
            """.trimIndent(),
        )

        // 启动检查应拦截（构建失败）；关键是 after 钩子是否在拦截后仍执行收尾。
        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withEnvironment(probeEnvironment(probeJar))
            .withArguments("e2eFragile", "--stacktrace")
            .buildAndFail()

        assertTrue(
            result.output.contains("RUN_FAIL") || result.output.contains("CHILD_EXIT"),
            "构建应因子进程非零退出被判失败（RUN_FAIL/CHILD_EXIT）：${result.output.takeLast(800)}",
        )
        // 防回归核心：即便启动检查在任务开跑前拦截，after 钩子也必须执行收尾。
        // 修复前（健康检查挂在 doFirst），doLast 整体被跳过、这个哨兵永远不会被写出来。
        assertTrue(
            file("build/mc-testkit/results/after-cleanup-sentinel.txt").isFile,
            "启动检查拦截后，场景后钩子仍应执行收尾写出哨兵（否则外部资源泄漏）\n" +
                "==== 子构建输出尾部 ====\n${result.output.takeLast(2500)}",
        )
    }
}
