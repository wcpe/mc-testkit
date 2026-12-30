package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer
import top.wcpe.mc.testkit.bot.mcbot.ipc.awaitSuccess
import top.wcpe.mc.testkit.dsl.McbotScenario
import top.wcpe.mc.testkit.dsl.McbotSpec
import top.wcpe.mc.testkit.dsl.McbotStep
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Timeout(20)
class McbotScenarioTest {
    @Test
    @DisplayName("复用场景按各自角色和参数展开，匿名角色沿用场景标识，步骤快照互不污染")
    fun bindsRoleAndParametersPerDeclaration() {
        val shared = McbotScenario { ctx ->
            step("waitSpawn", timeoutMs = 1)
            step("waitReady")
            step("switchItem", ctx.parameter("slot"))
            command("/${ctx.scenario} ${ctx.role}")
            step("waitMessage", "完成", 86_400_000)
        }
        val args = mutableMapOf("slot" to "0")
        val first = ScenarioSpec("first").apply { bot { mcbot { include(shared, args) } } }
        args["slot"] = "8"
        val second = ScenarioSpec("second").apply { bot("editor") { mcbot { include(shared, args) } } }
        for ((scenario, slot, command) in listOf(Triple(first, 0, "first first"), Triple(second, 8, "second editor"))) {
            val spec = checkNotNull(scenario.botSpec?.nativeBot)
            assertEquals(1L, spec.spawnTimeoutMs)
            val actions = spec.actions
            assertEquals(4, actions.size)
            assertIs<McbotStep.WaitReady>(actions[0])
            assertEquals(slot, assertIs<McbotStep.SwitchItem>(actions[1]).slot)
            assertEquals(command, assertIs<McbotStep.Command>(actions[2]).text)
            assertEquals(86_400_000L, assertIs<McbotStep.WaitMessage>(actions[3]).timeoutMs)
        }
    }

    @Test
    @DisplayName("声明错误指向展开后的场景、角色和步骤，参数、未知动作与片段异常均不回显")
    fun reportsSafeDeclarationLocation() {
        val badSteps = listOf<McbotSpec.() -> Unit>(
            { waitSpawn() },
            { waitReady(0) },
            { switchItem(9) },
            { switchItem(0, 0) },
            { command("sentinel", 86_400_001) },
            { command("sentinel\n") },
            { waitMessage("sentinel", -1) },
            { step("sentinel") },
            { step("waitReady", "sentinel") },
            { step("switchItem", "sentinel") },
            { step("command") },
            { include(McbotScenario { ctx -> command(ctx.parameter("sentinel")) }) },
            { include(McbotScenario { ctx -> switchItem(ctx.intParameter("slot")) }, mapOf("slot" to "sentinel")) },
            { include(McbotScenario { error("sentinel") }) },
        )
        for (badStep in badSteps) {
            val scenario = ScenarioSpec("probe")
            val failure = assertFailsWith<IllegalArgumentException> {
                scenario.bot("editor") {
                    mcbot {
                        waitReady()
                        include(McbotScenario { badStep() })
                    }
                }
            }
            assertTrue("场景 probe 角色 editor 第 2 步" in failure.message.orEmpty())
            assertFalse("sentinel" in failure.stackTraceToString())
            assertTrue(scenario.botSpecs.isEmpty())
        }
        val unnamed = assertFailsWith<IllegalArgumentException> {
            ScenarioSpec("sample").bot { mcbot { command("//sentinel") } }
        }
        assertTrue("场景 sample 角色 sample 第 1 步 command" in unnamed.message.orEmpty())
        assertFalse("sentinel" in unnamed.stackTraceToString())
        val unsafe = assertFailsWith<IllegalArgumentException> {
            ScenarioSpec("sentinel=value").bot("sentinel\nrole") { mcbot { switchItem(-1) } }
        }
        assertFalse("sentinel" in unsafe.stackTraceToString())
    }

    @Test
    @DisplayName("场景预算已耗尽时停止在首个动作，不写入命令帧")
    fun stopsBeforeDispatchWhenBudgetExpires() = McbotPeer().use { peer ->
        val spec = McbotSpec().apply { command("sentinel") }
        val steps = McbotSteps(peer.client, "probe", spec.actions) { 0L }
        peer.negotiate()
        peer.spawn()
        val failure = assertFailsWith<GradleException> { steps.execute(peer.client.session("b")) {} }
        assertIs<TimeoutException>(failure.cause)
        assertTrue("第 1 步 command" in failure.message.orEmpty())
        val ping = peer.start { ping(McbotPeer.WAIT) }
        val frame = peer.request("ping")
        peer.send("""{"event":"pong","request_id":"${frame["request_id"]}"}""")
        ping.awaitSuccess()
    }

    @Test
    @DisplayName("步骤时限截到剩余预算，超时取消原请求并退订，不执行后续命令")
    fun abortsAndUnsubscribesOnTimeout() = McbotPeer().use { peer ->
        val spec = McbotSpec().apply {
            waitMessage("sentinel", timeoutMs = 5000)
            command("unreachable")
        }
        val steps = McbotSteps(peer.client, "probe", spec.actions) { 750L }
        peer.negotiate()
        peer.spawn(messages = steps.needsMessages)
        val call = peer.start { steps.execute(peer.client.session("b")) {} }
        val sub = peer.request("subscribe")
        val stream = """"id":"b","generation":1,"category":"message","subscription_id":"${sub["subscription_id"]}""""
        peer.send("""{"event":"subscribed",$stream,"request_id":"${sub["request_id"]}"}""")
        val wait = peer.request("wait_message")
        assertTrue((wait["timeout_ms"] as Long) in 1L..750L)
        peer.action(wait["request_id"], "wait_message", "accepted")
        assertEquals(wait["request_id"], peer.request("cancel")["target_request_id"])
        val off = peer.request("unsubscribe")
        peer.send("""{"event":"unsubscribed",$stream,"request_id":"${off["request_id"]}","dropped":0}""")
        val failure = assertIs<GradleException>(assertFailsWith<ExecutionException> { call.awaitSuccess() }.cause)
        assertIs<TimeoutException>(failure.cause)
        assertTrue("场景 probe 角色 b 第 1 步 waitMessage" in failure.message.orEmpty())
        assertFalse("sentinel" in failure.stackTraceToString())
    }
}
