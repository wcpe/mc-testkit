package top.wcpe.mc.testkit.task

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.DisplayName
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotSession
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class McbotProxyTest {
    private fun runner(vararg args: String): GradleRunner = GradleRunner.create()
        .withProjectDir(File("src/test/fixtures/mcbot-proxy").canonicalFile)
        .withPluginClasspath()
        .withArguments(
            *args,
            "--offline",
            "--dry-run",
            "--max-workers=1",
            "--project-cache-dir",
            File("build/test-project-cache/mcbot-proxy").canonicalPath,
        )

    @Test
    @DisplayName("原生单后端代理与集群依赖桩构建，清理任务可达且无需安装脚本依赖")
    fun verifiesNativeGraph() {
        for ((task, mode, cleanup) in listOf(
            Triple("e2eProxyProbeViaGate", "single", "stopProxyGate"),
            Triple("e2eProxyProbeCluster", "cluster", "stopProxyProbeCluster"),
        )) {
            val output = runner(task, "-PprobeMode=$mode").build().output
            assertTrue(":jar " in output && ":$task " in output && ":$cleanup " in output, output)
            assertFalse("npmInstallE2eBot" in output, output)
        }
    }

    @Test
    @DisplayName("未验收的代理类型在启动前直接拒绝")
    fun rejectsUnsupportedProxy() {
        val output = runner("e2eProxyProbeCluster", "-PprobeMode=invalid").buildAndFail().output
        assertTrue("BungeeCord" in output, output)
    }

    @Test
    @DisplayName("切服只接收一次新世界，重复事件、普通死亡重生、断开和取消均不能替代到达")
    fun guardsWorldTransition() {
        val session = McbotSession("role", 7, "join") {}
        val transfer = session.expectTransfer()
        session.respawn(1, "transfer")
        assertFalse(transfer.isDone)
        session.respawn(2, "transfer")
        assertEquals(2, transfer.get(1, TimeUnit.SECONDS))
        val again = session.expectTransfer()
        session.respawn(2, "transfer")
        assertFalse(again.isDone)
        session.respawn(3, "death")
        assertFailsWith<ExecutionException> { again.get(1, TimeUnit.SECONDS) }
        val cancelled = session.expectTransfer()
        session.cancelTransfer(cancelled)
        session.respawn(4, "reconfiguration")
        assertFalse(cancelled.isDone)
        val ended = session.expectTransfer()
        session.finish()
        assertFailsWith<ExecutionException> { ended.get(1, TimeUnit.SECONDS) }
    }
}
