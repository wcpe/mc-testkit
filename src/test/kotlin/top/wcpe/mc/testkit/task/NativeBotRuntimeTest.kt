package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.testkit.bot.BotEvent
import top.wcpe.mc.testkit.dsl.BackendPlatform
import top.wcpe.mc.testkit.dsl.BotSpec
import top.wcpe.mc.testkit.dsl.McbotSpec
import top.wcpe.mc.testkit.dsl.ProxyPlatform
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import top.wcpe.mc.testkit.topology.ResolvedBackend
import top.wcpe.mc.testkit.topology.ResolvedProxy
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class NativeBotRuntimeTest {
    @TempDir
    lateinit var dir: File

    @Test
    @DisplayName("未选原生运行时保留旧脚本，原生运行时支持已验证协议和多角色直连")
    fun selectsRuntimeWithoutSilentFallback() {
        val old = ScenarioSpec("old").apply { bot { action = "example-bot" } }
        assertTrue(BotRuntime.select(old, "1.12.2", false).requiresNpm)
        val native = ScenarioSpec("probe").apply {
            bot("first") {
                username = "Player"
                mcbot {
                    switchItem(5)
                    command("/example")
                }
            }
        }
        val expected = mapOf(
            "1.20" to 763, "1.20.1" to 763,
            "1.20.2" to 764, "1.20.4" to 765, "1.20.6" to 766,
            "1.21" to 767, "1.21.1" to 767,
            "1.21.5" to 770, "1.21.8" to 772,
        )
        for ((version, protocol) in expected) {
            val runtime = assertIs<NativeRuntime>(BotRuntime.select(native, version, true), "直连 $version 须使用原生运行时")
            assertEquals(protocol, runtime.protocol, "直连 $version 选择了错误协议")
            assertFalse(runtime.requiresNpm, "原生场景不应依赖 npm")
        }
        for (version in listOf("1.12.2", "1.20.3", "1.21.6", "1.21.11", "26.1", "unknown")) {
            val failure = assertFailsWith<GradleException> { BotRuntime.select(native, version, false) }
            assertTrue(version in failure.message.orEmpty(), "错误应指出未验证的目标版本")
        }
        native.via = "proxy"
        assertFailsWith<IllegalArgumentException> { BotRuntime.select(native, "1.20.1", false) }
        native.via = null
        native.bot("second") {
            username = "Second"
            mcbot { command("second") }
        }
        assertFalse(BotRuntime.select(native, "1.20.1", false).requiresNpm)
    }

    @Test
    @DisplayName("新增直连版本仍须拒绝未经验证的代理组合")
    fun keepsProxyVersionChecksSeparate() {
        val scenario = ScenarioSpec("proxy-probe").apply {
            backend = "paper"
            via = "gate"
            bot {
                username = "NativeBot"
                mcbot { waitReady() }
            }
        }
        val proxy = ResolvedProxy("gate", ProxyPlatform.BUNGEECORD, port = 25577, routes = listOf("paper"))
        for (version in listOf("1.20.2", "1.20.4", "1.20.6", "1.21.5", "1.21.8")) {
            val backend = ResolvedBackend("paper", BackendPlatform.PAPER, version, port = 25565)
            val error = assertFailsWith<IllegalArgumentException> {
                BotRuntime.select(scenario, version, true, proxy, listOf(backend))
            }
            assertTrue("BungeeCord" in error.message.orEmpty(), "应按代理支持范围拒绝 $version")
        }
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
        assertEquals("v0.37.0", bot.version)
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
    @DisplayName("显式 Mineflayer 与默认路径保持原有角色、动作、序号、权限和业务环境")
    fun preservesScriptIdentityAndRejectsAmbiguousSelections() {
        fun scenario(explicit: Boolean) = ScenarioSpec("pair").apply {
            bot("worker") {
                if (explicit) mineflayer()
                username = "Player"
                action = "work"
                count = 2
                op = true
                env("TEST_ACTION", "example")
            }
            bot("observer") { username = "Observer" }
        }
        val defaults = scenario(false)
        val explicit = scenario(true)
        assertEquals(MineflayerRuntime, BotRuntime.select(explicit, "1.20.1", false))
        val plans = BotProcessPlanner.expand(explicit.name, explicit.botSpecs)
        assertEquals(BotProcessPlanner.expand(defaults.name, defaults.botSpecs), plans)
        assertEquals(listOf("worker-1", "worker-2", "observer"), plans.map { it.key })
        assertEquals(listOf("Player1", "Player2"), BotProcessPlanner.opUsernames(explicit.name, explicit.botSpecs))
        assertEquals("example", plans.first().env["TEST_ACTION"])
        val script = BotSpec().apply { mineflayer() }
        assertFailsWith<IllegalArgumentException> { script.mineflayer() }
        assertFailsWith<IllegalArgumentException> { script.mcbot {} }
        assertFailsWith<IllegalArgumentException> { BotSpec().apply { mcbot {} }.mineflayer() }
    }

    @Test
    @DisplayName("显式脚本运行时与默认脚本任务选择一致，混合运行时被拒绝")
    fun selectsMineflayerRuntimeWithoutChangingLegacyPlan() {
        val implicit = ScenarioSpec("legacy").apply {
            bot("worker") {
                username = "Player"
                action = "legacy-action"
                env("LEGACY_CASE", "yes")
            }
        }
        val explicit = ScenarioSpec("legacy").apply {
            bot("worker") {
                mineflayer()
                username = "Player"
                action = "legacy-action"
                env("LEGACY_CASE", "yes")
            }
        }
        assertEquals(MineflayerRuntime, BotRuntime.select(implicit, "1.21.1", false))
        assertEquals(MineflayerRuntime, BotRuntime.select(explicit, "1.21.1", false))
        assertEquals(
            BotProcessPlanner.expand(implicit.name, implicit.botSpecs),
            BotProcessPlanner.expand(explicit.name, explicit.botSpecs),
        )
        assertFailsWith<IllegalArgumentException> {
            ScenarioSpec("mixed").bot {
                mineflayer()
                mcbot { command("probe") }
            }
        }
    }

    @Test
    @DisplayName("脚本角色关闭幂等且只影响本角色，不把脚本运行误当作玩家出生")
    fun releasesOneScriptWithoutStoppingSiblings() {
        val live = mutableSetOf("left", "right")
        val stopped = mutableListOf<String>()
        val sessions = live.associateWith { id ->
            MineflayerSession(id, { id in live }) {
                stopped += id
                live.remove(id)
            }
        }
        val left = sessions.getValue("left")
        left.close()
        left.close()
        assertEquals(listOf("left"), stopped)
        assertEquals(BotEvent.Script("left", false), left.lifecycle)
        assertEquals(BotEvent.Script("right", true), sessions.getValue("right").lifecycle)
    }

    @Test
    @DisplayName("从实际计划生成预检动作，按声明顺序去重且不要求未声明的动作")
    fun checksOnlyDeclaredActionsInOrder() {
        val spec = McbotSpec()
        spec.waitSpawn()
        assertTrue(requiredMcbotActions(spec.actions).isEmpty())
        spec.command("probe")
        assertEquals(listOf("command"), requiredMcbotActions(spec.actions).toList())
        spec.waitReady()
        spec.switchItem(1)
        spec.waitMessage("收到")
        spec.command("probe")
        assertEquals(listOf("command", "wait_message", "switch_item"), requiredMcbotActions(spec.actions).toList())
    }

    @Test
    @DisplayName("动作声明映射聊天、视角和移动，并拒绝非法边界")
    fun validatesBasicPlayerActions() {
        val spec = McbotSpec()
        spec.chat("你好")
        spec.look(90.0, -15.0)
        spec.moveTo(1.5, 64.0, -2.5, 0.8)
        assertEquals(listOf("chat", "look", "move_to"), requiredMcbotActions(spec.actions).toList())
        spec.awaitBarrier("ready")
        assertEquals(listOf("chat", "look", "move_to"), requiredMcbotActions(spec.actions).toList())
        assertFailsWith<IllegalArgumentException> { McbotSpec().apply { chat("a\nb") } }
        assertFailsWith<IllegalArgumentException> { McbotSpec().apply { look(0.0, 91.0) } }
        assertFailsWith<IllegalArgumentException> { McbotSpec().apply { moveTo(0.0, 64.0, 0.0, -1.0) } }
    }

    @Test
    @DisplayName("插件消息声明校验频道和载荷边界，并按首次出现顺序申请能力")
    fun validatesPluginPayloadActions() {
        val spec = McbotSpec().apply {
            registerChannel("demo:req")
            sendPayload("demo:req", byteArrayOf(0, 1, 2))
            waitPayload("demo:req", byteArrayOf(3, 4))
            unregisterChannel("demo:req")
        }
        assertEquals(
            listOf("register_channel", "send_payload", "unregister_channel"),
            requiredMcbotActions(spec.actions).toList(),
        )
        val implicit = McbotSpec().apply { registerChannel("demo:req") }
        assertEquals(listOf("register_channel", "unregister_channel"), requiredMcbotActions(implicit.actions).toList())
        assertFailsWith<IllegalArgumentException> { McbotSpec().apply { registerChannel("invalid") } }
        assertFailsWith<IllegalArgumentException> {
            McbotSpec().apply { sendPayload("demo:req", ByteArray(32768)) }
        }
    }

    @Test
    @DisplayName("多角色 mcbot 应共享一个 IPC 进程并保留各自的屏障动作")
    fun selectsNativeRuntimeForMultipleRolesWithBarrierSteps() {
        val scenario = ScenarioSpec("party").apply {
            backend = "server"
            bot("admin") {
                username = "Admin"
                mcbot {
                    waitReady()
                    awaitBarrier("ready")
                    chat("admin")
                }
            }
            bot("target") {
                username = "Target"
                mcbot {
                    waitReady()
                    awaitBarrier("ready")
                    chat("target")
                }
            }
            barrier("ready") { participants("admin", "target") }
        }
        assertFalse(BotRuntime.select(scenario, "1.21.1", true).requiresNpm)
        assertEquals(2, scenario.botSpecs.size)
        val steps = checkNotNull(scenario.botSpec?.nativeBot).actions
        assertEquals(listOf("wait_message", "chat"), requiredMcbotActions(steps).toList())
    }

    @Test
    @DisplayName("多角色声明拒绝混合运行时、程序不一致、身份冲突和超出 IPC 并发容量")
    fun rejectsIncompatibleRoles() {
        fun reject(configure: BotSpec.() -> Unit) {
            val scenario = ScenarioSpec("pair").apply {
                bot("first") {
                    username = "Player"
                    mcbot {}
                }
                bot("second", configure)
            }
            assertFailsWith<IllegalArgumentException> { BotRuntime.select(scenario, "1.20.1", true) }
        }
        reject { mineflayer() }
        reject { mcbot { version = "v0.34.0" } }
        reject { mcbot { executable = File("other") } }
        reject {
            username = "player"
            mcbot {}
        }
        reject {
            count = Int.MAX_VALUE
            mcbot {}
        }
    }

    @Test
    @DisplayName("配置阶段拒绝脚本屏障、未声明的屏障、参与者不匹配和副本轮数不同")
    fun validatesBarrierParticipationAndRounds() {
        fun reject(configure: ScenarioSpec.() -> Unit) {
            val scenario = ScenarioSpec("pair").apply(configure)
            val error = assertFailsWith<IllegalArgumentException> { BotRuntime.select(scenario, "1.20.1", true) }
            assertTrue("屏障" in error.message.orEmpty())
        }
        reject {
            bot("a") {}
            bot("b") {}
            barrier("meet") { participants("a", "b") }
        }
        reject { bot("a") { mcbot { awaitBarrier("unknown") } } }
        reject {
            bot("a") { mcbot { awaitBarrier("meet") } }
            bot("b") {
                count = 2
                mcbot { awaitBarrier("meet") }
            }
            barrier("meet") { participants("a", "b-1") }
        }
        reject {
            bot("a") { mcbot { repeat(2) { awaitBarrier("meet") } } }
            bot("b") {
                count = 2
                mcbot { step("awaitBarrier", "meet") }
            }
            barrier("meet") { participants("a", "b-1", "b-2") }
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
                scenario("team") {
                    backend = "first"
                    barrier("meet") { participants("admin", "worker-1", "worker-2", "worker-3") }
                    bot("admin") { mcbot { awaitBarrier("meet") } }
                    bot("worker") {
                        count = 3
                        mcbot { awaitBarrier("meet") }
                    }
                }
                scenario("legacy") {
                    backend = "first"
                    bot {
                        mineflayer()
                        action = "example-bot"
                    }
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
        val team = graph("e2eTeamWithBot")
        assertTrue(":launchTeamBot" in team && ":e2eTeam " in team, team)
        assertFalse("npmInstallE2eBot" in team)
        assertTrue("Configuration cache entry reused" in graph("e2eTeamWithBot"))
        assertTrue(graph("e2eLegacyWithBot").contains("npmInstallE2eBot"))
        assertFalse(File(dir, "node_modules").exists())
    }
}
