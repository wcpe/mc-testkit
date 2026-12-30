package top.wcpe.mc.testkit.task

import org.gradle.api.Action
import org.gradle.api.Task
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.DisplayName
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer
import top.wcpe.mc.testkit.bot.mcbot.ipc.awaitSuccess
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import java.io.File
import java.nio.file.Files
import kotlin.test.Asserter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class McbotScenarioFunctionalTest {
    @Test
    @DisplayName("消费工程复用角色片段和配置缓存，每轮只执行一遍，未知动作与执行失败均中止")
    fun reusesDeclarationsWithoutReplayingActions() {
        val root = File(".tmp").apply { mkdirs() }
        val dir = Files.createTempDirectory(root.toPath(), "mcbot-scenario-").toFile().absoluteFile
        try {
            dir.resolve("settings.gradle.kts").writeText("""rootProject.name = "scenario-test"""")
            dir.resolve("build.gradle.kts").writeText(consumer)
            val runner = GradleRunner.create().withProjectDir(dir).withPluginClasspath()
            // 只给测试消费工程注入管道夹具及其断言库，发布物不引入测试依赖。
            val fixtures = listOf(McbotScenarioProbe::class.java, Asserter::class.java)
                .map { File(it.protectionDomain.codeSource.location.toURI()) }
            runner.withPluginClasspath(runner.pluginClasspath + fixtures)
            fun run(mode: String) = runner.withArguments(
                "probe",
                "-Pmode=$mode",
                "--offline",
                "--configuration-cache",
                "--stacktrace",
                "--max-workers=1",
                "--no-build-cache",
            )

            val trace = dir.resolve("trace.txt")
            val unknown = run("unknown").buildAndFail().output
            assertTrue("场景 probe 角色 b 第 2 步" in unknown && "未知动作" in unknown, unknown)
            assertFalse("sentinel" in unknown)
            assertFalse(trace.exists())

            val expected = listOf("slot=2", "probe-b", "slot=5")
            run("normal").build()
            assertEquals(expected, trace.readLines())
            val reused = run("normal").build().output
            assertTrue("Configuration cache entry reused" in reused, reused)
            assertEquals(expected + expected, trace.readLines())

            val rejected = run("reject").buildAndFail().output
            assertTrue("场景 probe 角色 b 第 2 步 command" in rejected, rejected)
            assertFalse("sentinel" in rejected)
            assertEquals(expected + expected + expected.take(2), trace.readLines())
        } finally {
            dir.deleteRecursively()
        }
    }

    private val consumer = """
        import top.wcpe.mc.testkit.dsl.McbotScenario
        import top.wcpe.mc.testkit.dsl.McbotSpec
        import top.wcpe.mc.testkit.task.McbotScenarioProbe

        plugins { id("top.wcpe.mc-testkit") }

        fun McbotSpec.start() = waitSpawn()
        val selectSlot = McbotScenario { ctx -> switchItem(ctx.intParameter("slot")) }
        val mode = providers.gradleProperty("mode").get()
        val plan = McbotScenario { ctx ->
            start()
            include(selectSlot, mapOf("slot" to ctx.parameter("first")))
            if (mode == "unknown") step("sentinel-action", "sentinel-argument")
            step("command", ctx.scenario + "-" + ctx.role, timeoutMs = 3000L)
            include(selectSlot, mapOf("slot" to "5"))
        }

        mcTestkit {
            backend("server") { version = "1.20.1" }
            scenario("probe") {
                backend = "server"
                bot("b") {
                    username = "TestBot"
                    mcbot { include(plan, mapOf("first" to "2")) }
                }
            }
            scenario("simple") {
                backend = "server"
                bot {
                    mcbot {
                        start()
                        switchItem(1)
                        command("example")
                    }
                }
            }
            scenario("legacy") {
                backend = "server"
                bot { action = "example-bot" }
            }
            dependencies { pluginUnderTest = "PROBE_JAR" }
        }

        tasks.register("probe") {
            val declaration = project.mcTestkit.declaredScenarios.first()
            val trace = project.file("trace.txt")
            val reject = mode == "reject"
            doLast(McbotScenarioProbe(declaration, trace, reject))
        }
    """.trimIndent()
}

/**
 * 用插件测试类路径上的具名动作持有声明，避免配置缓存恢复脚本闭包时找不到插件类型。
 * 执行时才创建本轮客户端，拒绝命令后若仍切槽，等待执行结束的断言会失败。
 */
class McbotScenarioProbe(
    private val scenario: ScenarioSpec,
    private val trace: File,
    private val reject: Boolean,
) : Action<Task> {
    override fun execute(task: Task) {
        val bot = checkNotNull(scenario.botSpec)
        val spec = checkNotNull(bot.nativeBot)
        McbotPeer().use { peer ->
            peer.negotiate()
            peer.spawn()
            val steps = McbotSteps(peer.client, scenario.name, spec.actions) { McbotPeer.WAIT }
            val call = peer.start { steps.execute(session(checkNotNull(bot.role))) {} }
            fun receive(action: String) {
                val frame = peer.request(action)
                if (action == "command") check((frame["timeout_ms"] as Long) in 1L..3000L)
                val key = frame["request_id"]
                val text = frame["text"] ?: "slot=${frame["slot"]}"
                trace.appendText("$text\n")
                peer.action(key, action, "accepted")
                if (reject && action == "command") {
                    peer.send("""{"event":"action_error","request_id":"$key","error":"sentinel-response"}""")
                } else {
                    peer.action(key, action, "completed")
                }
            }
            receive("switch_item")
            receive("command")
            if (!reject) receive("switch_item")
            call.awaitSuccess()
        }
    }
}
