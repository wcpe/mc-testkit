package top.wcpe.mc.testkit

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 常驻批量车道（常驻批量复用）的**配置期校验 V1-V10**与任务注册契约测试（Gradle TestKit）。
 *
 * 校验在 `afterEvaluate` 内（`register()` → `registerBatchTask`）执行——配置期求值即触发，
 * 不需要真起服务端，故用 `tasks` / `help` 驱动 `buildAndFail` 锚定中文报错，开销远小于功能测试。
 *
 * 反面用例（合法批量）须能成功配置（`tasks` 列出 `e2eBatch<Name>` / `stopBatch<Name>`）。
 */
class BatchValidationFunctionalTest {

    @TempDir
    lateinit var projectDir: File

    private fun write(name: String, text: String) =
        File(projectDir, name).apply { parentFile?.mkdirs() }.writeText(text)

    private fun runner(vararg arguments: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitGradleUserHome)
            .withPluginClasspath()
            .withArguments(arguments.toList())

    /** 最小骨架：一个后端 + 若干场景，body 内联进 mcTestkit 块。 */
    private fun writeBuild(mcTestkitBody: String) {
        write("settings.gradle.kts", """rootProject.name = "batch-validation"""")
        write(
            "build.gradle.kts",
            """
            plugins { id("top.wcpe.mc-testkit") }
            mcTestkit {
            $mcTestkitBody
            }
            """.trimIndent(),
        )
    }

    private fun assertConfigError(mcTestkitBody: String, expectedSubstring: String, caseDesc: String) {
        writeBuild(mcTestkitBody)
        val result = runner("tasks", "--stacktrace").buildAndFail()
        assertTrue(
            result.output.contains(expectedSubstring),
            "$caseDesc：配置期应报含「$expectedSubstring」的中文错误\n---- 输出 ----\n${result.output}",
        )
    }

    // ── 反面：合法批量应能配置成功并注册批量任务 ──

    @Test
    @DisplayName("合法批量应配置成功并注册 e2eBatch / stopBatch 任务")
    fun validBatchRegistersTasks() {
        writeBuild(
            """
                backend("s1") { port = 25565 }
                scenario("chest-open") { backend = "s1"; bot { } }
                scenario("chest-take") { backend = "s1"; bot { } }
                batch("chest-suite") {
                    scenarios("chest-open", "chest-take")
                }
            """.trimIndent(),
        )
        val result = runner("tasks", "--all").build()
        assertTrue(
            result.output.contains("e2eBatchChestSuite"),
            "应注册 e2eBatchChestSuite\n---- 输出 ----\n${result.output}",
        )
        assertTrue(
            result.output.contains("stopBatchChestSuite"),
            "应注册 stopBatchChestSuite\n---- 输出 ----\n${result.output}",
        )
    }

    // ── V1：成员名必须存在于 declaredScenarios ──

    @Test
    @DisplayName("V1：批量引用不存在的场景应配置期报错")
    fun v1RejectsDanglingScenarioReference() {
        assertConfigError(
            """
                backend("s1") { port = 25565 }
                scenario("chest-open") { backend = "s1"; bot { } }
                batch("suite") { scenarios("chest-open", "ghost") }
            """.trimIndent(),
            "ghost",
            "V1 引用悬空",
        )
    }

    // ── V2：成员必须是直连单后端形态（via/backendRefs/stressSpec 拒绝）──

    @Test
    @DisplayName("V2：批量引用经代理场景应配置期报错")
    fun v2RejectsViaProxyMember() {
        assertConfigError(
            """
                backend("s1") { port = 25565 }
                proxy("wf") { port = 25577; routesTo("s1") }
                scenario("proxied") { backend = "s1"; via = "wf"; bot { } }
                batch("suite") { scenarios("proxied") }
            """.trimIndent(),
            "直连单后端",
            "V2 经代理成员",
        )
    }

    @Test
    @DisplayName("V2：批量引用集群场景应配置期报错")
    fun v2RejectsClusterMember() {
        assertConfigError(
            """
                backend("s1") { port = 25565 }
                backend("s2") { port = 25566 }
                proxy("wf") { port = 25577; routesTo("s1", "s2") }
                scenario("clustered") { backends("s1", "s2"); via = "wf"; bot { } }
                batch("suite") { scenarios("clustered") }
            """.trimIndent(),
            "直连单后端",
            "V2 集群成员",
        )
    }

    // ── V3：全部成员解析到同一个后端 ──

    @Test
    @DisplayName("V3：成员解析到不同后端应配置期报错")
    fun v3RejectsCrossBackendMembers() {
        assertConfigError(
            """
                backend("s1") { port = 25565 }
                backend("s2") { port = 25566 }
                scenario("a") { backend = "s1"; bot { } }
                scenario("b") { backend = "s2"; bot { } }
                batch("suite") { scenarios("a", "b") }
            """.trimIndent(),
            "同一个后端",
            "V3 跨后端成员",
        )
    }

    // ── V4：每个成员至少声明一个 bot ──

    @Test
    @DisplayName("V4：成员无 bot 应配置期报错")
    fun v4RejectsMemberWithoutBot() {
        assertConfigError(
            """
                backend("s1") { port = 25565 }
                scenario("no-bot") { backend = "s1" }
                batch("suite") { scenarios("no-bot") }
            """.trimIndent(),
            "没有声明任何 bot",
            "V4 无 bot 成员",
        )
    }

    // ── V5：成员场景名不得含空白字符 ──

    @Test
    @DisplayName("V5：成员场景名含空白应配置期报错")
    fun v5RejectsWhitespaceScenarioName() {
        assertConfigError(
            """
                backend("s1") { port = 25565 }
                scenario("has space") { backend = "s1"; bot { } }
                batch("suite") { scenarios("has space") }
            """.trimIndent(),
            "空白",
            "V5 含空白名",
        )
    }

    // ── V6：成员间不得重复引用同一场景 ──

    @Test
    @DisplayName("V6：批量重复引用同一场景应配置期报错")
    fun v6RejectsDuplicateMember() {
        assertConfigError(
            """
                backend("s1") { port = 25565 }
                scenario("a") { backend = "s1"; bot { } }
                batch("suite") { scenarios("a", "a") }
            """.trimIndent(),
            "重复引用",
            "V6 重复成员",
        )
    }

    // ── V7：v1 拒绝成员含 driverSpecs ──

    @Test
    @DisplayName("V7：成员含 driver 应配置期报错")
    fun v7RejectsMemberWithDriver() {
        assertConfigError(
            """
                backend("s1") { port = 25565 }
                scenario("with-driver") {
                    backend = "s1"
                    bot { }
                    driver { command = "echo" }
                }
                batch("suite") { scenarios("with-driver") }
            """.trimIndent(),
            "driver",
            "V7 含 driver 成员",
        )
    }

    // ── V8：成员的 readyScenario 钩子声明拒绝 ──

    @Test
    @DisplayName("V8：成员声明 readyScenario 钩子应配置期报错")
    fun v8RejectsMemberWithReadyHook() {
        // 注意：直连场景本身不允许 readyScenario（validateScenarioHooks 会先拦），
        // 但批量 V8 针对的是「批量没有每场景就绪时刻」。这里借集群可声明 ready 的形态绕过 validateScenarioHooks
        // 不可行（集群又被 V2 拦），故改为直接验证：直连场景声明 ready 本就被拦，报错即契约防线存在。
        // 为准确锚定 V8 自身，构造一个 validateScenarioHooks 放行的形态不存在——故本用例只断言
        // 「ready 钩子与批量组合必在配置期报错」这一防线存在（无论被哪条规则拦下）。
        writeBuild(
            """
                backend("s1") { port = 25565 }
                scenario("with-ready") {
                    backend = "s1"
                    bot { }
                    readyScenario(top.wcpe.mc.testkit.dsl.SleepHook(1))
                }
                batch("suite") { scenarios("with-ready") }
            """.trimIndent(),
        )
        val result = runner("tasks", "--stacktrace").buildAndFail()
        assertTrue(
            result.output.contains("readyScenario") || result.output.contains("就绪"),
            "V8 ready 钩子组合应配置期报错\n---- 输出 ----\n${result.output}",
        )
    }

    // ── V9：成员场景的 bot.action 须等于场景名 ──

    @Test
    @DisplayName("V9：成员 bot 显式 action 异于场景名应配置期报错")
    fun v9RejectsMismatchedBotAction() {
        assertConfigError(
            """
                backend("s1") { port = 25565 }
                scenario("chest-open") {
                    backend = "s1"
                    bot { action = "different-action" }
                }
                batch("suite") { scenarios("chest-open") }
            """.trimIndent(),
            "action",
            "V9 action 错位",
        )
    }

    // ── V10：后端版本须支持 bot ──

    @Test
    @DisplayName("V10：后端版本过低不支持 bot 应配置期报错")
    fun v10RejectsTooLowBackendVersion() {
        assertConfigError(
            """
                backend("s1") { port = 25565; version = "1.7.10" }
                scenario("a") { backend = "s1"; bot { } }
                batch("suite") { scenarios("a") }
            """.trimIndent(),
            "不支持 bot",
            "V10 版本过低",
        )
    }

    // ── 任务接线（--dry-run 验证任务图，不真跑任务体；真实跑通属实机维度）──

    @Test
    @DisplayName("批量主任务应 finalizedBy stopBatch 并 dependsOn npmInstall")
    fun batchTaskWiresFinalizerAndNpmDependency() {
        writeBuild(
            """
                backend("s1") { port = 25565 }
                scenario("a") { backend = "s1"; bot { } }
                batch("suite") { scenarios("a") }
            """.trimIndent(),
        )
        val output = runner("e2eBatchSuite", "--dry-run", "--stacktrace").build().output
        assertTrue(
            output.contains(":stopBatchSuite"),
            "e2eBatchSuite 应 finalizedBy stopBatchSuite（收尾后端与 bot）\n$output",
        )
        assertTrue(
            output.contains(":npmInstallE2eBot"),
            "e2eBatchSuite 应 dependsOn npmInstallE2eBot（逐场景重起 bot 的前提）\n$output",
        )
    }

    @Test
    @DisplayName("同命令行请求批量与同后端场景时批量应排在场景之后（串行边）")
    fun batchRunsAfterSameBackendScenario() {
        writeBuild(
            """
                backend("s1") { port = 25565 }
                scenario("a") { backend = "s1"; bot { } }
                batch("suite") { scenarios("a") }
            """.trimIndent(),
        )
        // dry-run 任务图里场景任务与批量任务都被请求时，批量必须排在场景之后（chainBatchSharingBackend 的单向边）。
        // dry-run 按调度顺序逐行列出 ":任务名 状态"：e2eA 一键入口应出现在 e2eBatchSuite 之前。
        val output = runner("e2eA", "e2eBatchSuite", "--dry-run", "--stacktrace").build().output
        // 取任务名出现的首个行号：行首 ":e2eA"（后跟空白）才算，避免子串误配。

        fun lineIndexOf(task: String): Int =
            output.lineSequence().indexOfFirst { it.trimStart().startsWith("$task ") || it.trimStart() == task }
        val scenarioIndex = lineIndexOf(":e2eA")
        val batchIndex = lineIndexOf(":e2eBatchSuite")
        assertTrue(scenarioIndex >= 0, "dry-run 应包含 :e2eA\n$output")
        assertTrue(batchIndex >= 0, "dry-run 应包含 :e2eBatchSuite\n$output")
        assertTrue(
            scenarioIndex < batchIndex,
            "批量应排在同后端场景之后（场景先、批量后；同一运行目录 / 端口不互踩）\n" +
                "e2eA@行$scenarioIndex e2eBatchSuite@行$batchIndex\n$output",
        )
    }
}
