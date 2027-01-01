package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.testkit.dsl.ExpectedBackendExit
import top.wcpe.mc.testkit.dsl.ProxyPlatform
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import top.wcpe.mc.testkit.topology.ResolvedProxy
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClusterExitTest {
    @TempDir
    lateinit var root: File

    private class LocalBackend : Process() {
        var code: Int? = null
        override fun getInputStream() = error("不能读取后端管道")
        override fun getOutputStream() = error("不能控制后端管道")
        override fun getErrorStream() = error("不能读取错误管道")
        override fun destroy() = error("判定不可停止进程")
        override fun pid() = 123L
        override fun isAlive() = code == null
        override fun exitValue() = checkNotNull(code)
        override fun waitFor() = error("禁止无限等待")
        override fun waitFor(timeout: Long, unit: TimeUnit) = code != null
    }

    private fun scenario() = ScenarioSpec("takeover").apply {
        backends("hub", "game")
        via = "gate"
        bot {
            username = "KitRecovery"
            mcbot { switchServer("game", "READY", command = "kitfailover") }
        }
    }

    @Test
    @DisplayName("故障仅允许双服代理的默认后端，拒绝非法退出码、重复声明或冲突判定")
    fun enforcesScope() {
        val proxy = ResolvedProxy("gate", ProxyPlatform.BUNGEECORD, port = 25577, routes = listOf("hub", "game"))
        val valid = scenario().apply { expectBackendExit("hub", 70) }
        BotRuntime.validateTopology(valid, proxy)
        assertFailsWith<IllegalArgumentException> { valid.expectBackendExit("hub", 70) }
        for (code in listOf(-1, 0, 256)) assertFailsWith<IllegalArgumentException> { scenario().expectBackendExit("hub", code) }
        assertFailsWith<IllegalArgumentException> { BotRuntime.validateTopology(valid, null) }
        assertFailsWith<IllegalArgumentException> { BotRuntime.validateTopology(valid, proxy.copy(platform = ProxyPlatform.VELOCITY)) }
        assertFailsWith<IllegalArgumentException> { BotRuntime.validateTopology(scenario().apply { expectBackendExit("game", 70) }, proxy) }
        valid.requireAllBackends = true
        assertFailsWith<IllegalArgumentException> { BotRuntime.validateTopology(valid, proxy) }
    }

    @Test
    @DisplayName("存活服通过且默认服确实按本轮许可退出才完成，旧文件不能作为新证据")
    fun requiresIndependentEvidence() {
        val spec = ExpectedBackendExit("hub", 70)
        val reports = ClusterResults(root, "takeover", listOf("hub", "game"))
        val dir = reports.file("hub").parentFile
        val source = LocalBackend()
        val exit = ClusterExit(reports, spec, source)
        reports.prepare(spec)
        exit.arm()
        val armed = File(dir, "hub.armed")
        assertEquals("123:70", armed.readText())
        assertFailsWith<TimeoutException> { reports.await(0, exit) {} }
        assertFailsWith<TimeoutException> { exit.awaitExit(1) }
        assertTrue(armed.renameTo(File(dir, "hub.fault")))
        source.code = 70
        reports.file("game").writeText("status=PASS")
        reports.await(0, exit) {}
        assertTrue(File(dir, "hub.exit").readText().contains("exitCode=70"))
        assertFalse(reports.file("hub").exists())
        reports.prepare(spec)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        assertFailsWith<IllegalStateException> { exit.confirmed() }
    }

    @Test
    @DisplayName("存活服在授权前或故障触发前提前判定时不能接管")
    fun rejectsEarlySurvivorVerdict() {
        val spec = ExpectedBackendExit("hub", 70)
        val reports = ClusterResults(root, "takeover", listOf("hub", "game"))
        val exit = ClusterExit(reports, spec, LocalBackend())
        reports.prepare(spec)
        reports.file("game").writeText("status=PASS")
        assertFailsWith<IllegalStateException> { exit.arm() }
        reports.prepare(spec)
        withClusterExit(exit) {
            reports.file("game").writeText("status=PASS")
            assertFailsWith<IllegalStateException> { reports.await(0, exit) {} }
        }
    }

    @Test
    @DisplayName("中断保留原始异常并撤销许可，收尾任务不继承已处理的中断标志")
    fun interruptAllowsGradleFinalizers() {
        val spec = ExpectedBackendExit("hub", 70)
        val reports = ClusterResults(root, "takeover", listOf("hub", "game"))
        reports.prepare(spec)
        val exit = ClusterExit(reports, spec, LocalBackend())
        val interrupted = InterruptedException("接管等待取消")
        val original = assertFailsWith<GradleException> {
            withClusterExit(exit) {
                Thread.currentThread().interrupt()
                throw interrupted
            }
        }
        assertFalse(Thread.interrupted(), "后续收尾线程不能带入中断标志")
        assertEquals(interrupted, original.cause, "必须保留原始中断原因")
        assertFalse(File(reports.file("hub").parentFile, "hub.armed").exists(), "取消后不得保留许可")
    }

    @Test
    @DisplayName("错误退出码、伪造许可、源服自行判定、目标拒绝与取消都不能成功")
    fun rejectsUnexpectedExit() {
        val spec = ExpectedBackendExit("hub", 70)
        val reports = ClusterResults(root, "takeover", listOf("hub", "game"))
        reports.prepare(spec)
        val source = LocalBackend()
        val exit = ClusterExit(reports, spec, source)
        exit.arm()
        assertFailsWith<InterruptedException> { reports.await(0, exit) { throw InterruptedException() } }
        exit.disarm()
        val fault = File(reports.file("hub").parentFile, "hub.fault")
        fault.writeText("999:70")
        source.code = 70
        assertFailsWith<IllegalStateException> { exit.confirmed() }
        fault.writeText("123:70")
        source.code = 0
        assertFailsWith<IllegalStateException> { exit.confirmed() }
        source.code = 70
        reports.file("hub").writeText("status=PASS")
        assertFailsWith<IllegalStateException> { exit.confirmed() }
        reports.file("hub").delete()
        assertFailsWith<TimeoutException> { reports.await(0, exit) {} }
        reports.file("game").writeText("status=FAIL")
        assertFailsWith<IllegalStateException> { reports.await(0, exit) {} }
    }
}
