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

    private fun allocatePort(): Int = ServerSocket(0).use { it.localPort }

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
}
