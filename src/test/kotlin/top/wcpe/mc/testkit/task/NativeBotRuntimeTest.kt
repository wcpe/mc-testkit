package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.testkit.dsl.McbotSpec
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeBotRuntimeTest {
    @TempDir
    lateinit var dir: File

    @Test
    @DisplayName("未选原生运行时保留旧脚本，选择后只接受已验证协议和单人直连")
    fun selectsRuntimeWithoutSilentFallback() {
        val old = ScenarioSpec("old").apply { bot { action = "example-bot" } }
        assertTrue(BotRuntime.select(old, "1.12.2", false).requiresNpm)
        val native = ScenarioSpec("probe").apply {
            bot {
                username = "Player"
                mcbot {
                    switchItem(5)
                    command("/example")
                }
            }
        }
        for (version in listOf("1.20.1", "1.21.1")) {
            assertFalse(BotRuntime.select(native, version, true).requiresNpm)
        }
        assertFailsWith<GradleException> { BotRuntime.select(native, "1.12.2", false) }
        native.via = "proxy"
        assertFailsWith<IllegalArgumentException> { BotRuntime.select(native, "1.20.1", false) }
        native.via = null
        native.bot { username = "Second" }
        assertFailsWith<IllegalArgumentException> { BotRuntime.select(native, "1.20.1", false) }
    }

    @Test
    @DisplayName("拒绝非法槽位、换行命令以及脚本和原生动作混用")
    fun rejectsBadStepsAndIncompatibleScript() {
        val scenario = ScenarioSpec("probe")
        assertFailsWith<IllegalArgumentException> { scenario.bot { mcbot { switchItem(9) } } }
        assertFailsWith<IllegalArgumentException> { scenario.bot { mcbot { command("a\nb") } } }
        scenario.bot {
            action = "example-bot"
            mcbot { switchItem(2) }
        }
        assertFailsWith<IllegalArgumentException> { BotRuntime.select(scenario, "1.20.1", false) }
    }

    @Test
    @DisplayName("默认使用正式版，出生时限只能声明一次，拒绝超长匹配串或无界等待")
    fun validatesMessageSteps() {
        val bot = McbotSpec()
        assertEquals("v0.35.0", bot.version)
        assertFailsWith<IllegalArgumentException> { bot.waitSpawn(0L) }
        bot.waitSpawn()
        assertFailsWith<IllegalArgumentException> { bot.waitSpawn() }
        assertFailsWith<IllegalArgumentException> { bot.waitReady(-1L) }
        assertFailsWith<IllegalArgumentException> { bot.waitMessage("消息", 86_400_001L) }
        assertFailsWith<IllegalArgumentException> { bot.waitMessage(" ") }
        assertFailsWith<IllegalArgumentException> { bot.waitMessage("界".repeat(342)) }
        bot.waitMessage("界".repeat(341))
        bot.waitReady()
        assertEquals(2, bot.actions.size)
        assertFailsWith<IllegalArgumentException> {
            McbotSpec().apply {
                command("demo")
                waitSpawn()
            }
        }
    }

    @Test
    @DisplayName("纯原生任务不依赖 npm 和脚本目录，旧入口仍保留安装依赖")
    fun separatesInstallTasks() {
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"runtime-test\"")
        File(dir, "build.gradle.kts").writeText(
            """
            import top.wcpe.mc.testkit.dsl.McbotSpec
            import top.wcpe.mc.testkit.dsl.McbotMessageKind

            plugins { id("top.wcpe.mc-testkit") }
            fun McbotSpec.probe(slot: Int) {
                waitSpawn()
                waitReady()
                switchItem(slot)
                command("example")
                waitMessage("示例", kind = McbotMessageKind.SYSTEM, contains = true)
            }
            mcTestkit {
                backend("first") { version = "1.20.1" }
                scenario("probe") {
                    backend = "first"
                    bot {
                        username = "TestBot"
                        mcbot { probe(5) }
                    }
                }
                scenario("legacy") {
                    backend = "first"
                    bot { action = "example-bot" }
                }
                dependencies { pluginUnderTest = "PROBE_JAR" }
            }
            """.trimIndent(),
        )

        fun graph(task: String) = GradleRunner.create().withProjectDir(dir).withPluginClasspath()
            .withArguments(task, "--dry-run", "--offline", "--configuration-cache", "--max-workers=1")
            .build().output

        val native = graph("e2eProbeWithBot")
        assertTrue(native.contains(":launchProbeBot"), native)
        assertTrue(native.contains(":e2eProbe "), native)
        assertFalse(native.contains("npmInstallE2eBot"), native)
        val reused = graph("e2eProbeWithBot")
        assertTrue(reused.contains("Configuration cache entry reused"), reused)
        assertTrue(graph("e2eLegacyWithBot").contains("npmInstallE2eBot"))
        assertFalse(File(dir, "node_modules").exists())
    }
}
