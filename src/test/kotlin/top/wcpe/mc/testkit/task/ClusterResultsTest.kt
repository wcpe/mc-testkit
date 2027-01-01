package top.wcpe.mc.testkit.task

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClusterResultsTest {
    @TempDir
    lateinit var root: File

    @Test
    @DisplayName("各服完成启动后才允许接入，过期就绪标记和过早的结果均不能通过")
    fun requiresFreshReadiness() {
        val reports = ClusterResults(root, "travel", listOf("hub", "game"))
        reports.prepare()
        reports.readyFile("hub").createNewFile()
        reports.prepare()
        reports.readyFile("game").createNewFile()
        assertFailsWith<TimeoutException> { reports.awaitReady(0) {} }
        reports.readyFile("hub").createNewFile()
        reports.awaitReady(0) {}
        reports.file("game").writeText("status=PASS")
        assertFailsWith<IllegalStateException> { reports.awaitReady(0) {} }
    }

    @Test
    @DisplayName("各后端独立判定，旧文件、缺目标或目标拒绝均不能通过")
    fun requiresBothFreshVerdicts() {
        val reports = ClusterResults(root, "cross-server", listOf("hub", "game"))
        reports.prepare()
        val origin = reports.file("hub")
        val target = reports.file("game")
        origin.writeText("status=PASS")
        target.writeText("status=PASS")
        reports.prepare()
        assertFalse(origin.exists() || target.exists())
        origin.writeText("status=PASS")
        assertFailsWith<TimeoutException> { reports.await(0) {} }
        target.writeText("status=FAIL")
        assertFailsWith<IllegalStateException> { reports.await(1) {} }
        target.writeText("status=PASS")
        reports.await(1) {}
        assertTrue(origin.isFile && target.isFile)
        assertFailsWith<InterruptedException> { reports.await(1) { throw InterruptedException() } }
    }
}
