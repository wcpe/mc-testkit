package top.wcpe.mc.testkit.provision

import org.junit.jupiter.api.DisplayName
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ServerProcessTracker] 单元测试（进程生命周期 高风险区：包装层穿透 / 判活 / 收尾）。
 *
 * 核心回归锚：**包装进程退出但子孙真 JVM 仍存活时，不得判早夭**——这正是 paperclip 包装 /
 * PTY 分配器形态的病灶（直接子进程退出被误判为服务端死亡，且真 JVM 漏杀占端口）。
 *
 * 子进程用 JVM 自身派生（`java Sleeper.java` 长睡程序，**不依赖 node**），包装层用平台 shell
 * 模拟「fork 出真 JVM 后自行退出」的 re-exec 语义，保证无纸面纸 / 无 node 的 CI 也能跑。
 */
class ServerProcessTrackerTest {

    private fun tempDir(): File = Files.createTempDirectory("mc-testkit-tracker").toFile()

    /** 当前运行 JVM 的 java 可执行（跨平台：Windows 为 java.exe）。 */
    private fun currentJavaExecutable(): String {
        val javaHome = System.getProperty("java.home")
        val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val exe = if (isWindows) "java.exe" else "java"
        return File(File(javaHome, "bin"), exe).absolutePath
    }

    private fun runningOnWindows(): Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    /** 把一个长睡 Java 程序写进 [workDir]，返回其源文件。 */
    private fun writeSleeper(workDir: File): File {
        val source = File(workDir, "Sleeper.java")
        source.writeText(
            """
            public class Sleeper {
                public static void main(String[] args) throws Exception {
                    Thread.sleep(300000L);
                }
            }
            """.trimIndent(),
        )
        return source
    }

    /**
     * 直接派生一个长睡 JVM（无包装）：模拟「直接子进程即真 JVM」的普通形态。
     */
    private fun spawnDirectSleeper(workDir: File): Process {
        val source = writeSleeper(workDir)
        val pb = ProcessBuilder(currentJavaExecutable(), source.absolutePath)
        pb.directory(workDir)
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(File(workDir, "sleeper.log")))
        return pb.start()
    }

    /**
     * 经 shell 包装派生长睡 JVM：包装 fork 出 JVM 后**立即自行退出**——模拟 re-exec / 引导层形态。
     *
     * 关键在「包装先退、真 JVM 后活」：返回的 [Process] 是包装，它退出后真 JVM re-parent 到
     * init / 系统托管，此时直接子进程的 `isAlive` 已 false，但服务端其实还活着。
     *
     * 用 `& exit 0` 让 fork 与退出之间几乎**没有窗口**——这是最严苛的竞态：追踪器即便在包装
     * 存活期没能快照到子孙，也必须靠**命令行特征**把 re-parent 的真 JVM 认回来（真实引导层的
     * fork→退出窗口更宽，更能覆盖）。
     *
     * Windows 无 POSIX fork+reparent 语义，本用例只在非 Windows 平台构造（测试内按平台跳过）。
     *
     * @return 包装进程与其命令行特征（真 JVM 命令行里的可标识片段，供追踪器认回）。
     */
    private fun spawnWrapperThenExitSleeper(workDir: File): Process {
        val source = writeSleeper(workDir)
        val log = File(workDir, "sleeper.log").absolutePath
        val java = currentJavaExecutable()
        // bash 后台起 JVM（继承 cwd），自己立即退出：JVM 成为孤儿 re-parent 到 init
        val script = "\"$java\" \"${source.absolutePath}\" >\"$log\" 2>&1 & exit 0"
        val pb = ProcessBuilder("bash", "-c", script)
        pb.directory(workDir)
        return pb.start()
    }

    /** 长睡真 JVM 命令行里的可标识片段（`java .../Sleeper.java`），供追踪器按命令行特征认回。 */
    private fun sleeperMarker(): String = "Sleeper.java"

    @Test
    @DisplayName("直接子进程存活时应判服务端存活")
    fun directProcessAliveIsServerAlive() {
        val dir = tempDir()
        val process = spawnDirectSleeper(dir)
        val tracker = ServerProcessTracker(process)
        try {
            assertTrue(process.isAlive, "前置条件：直接子进程应存活")
            assertTrue(tracker.isServerAlive(), "直接子进程活着时必须判服务端存活")
        } finally {
            tracker.destroyTreeForcibly()
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
    }

    @Test
    @DisplayName("直接子进程退出且无子孙时应判服务端死亡")
    fun directProcessExitedIsServerDead() {
        val dir = tempDir()
        // 派生一个立即退出的进程：无包装、无子孙，退出后整棵树为空
        val pb = ProcessBuilder(currentJavaExecutable(), "-version")
        pb.directory(dir)
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(File(dir, "v.log")))
        val process = pb.start()
        val tracker = ServerProcessTracker(process)
        try {
            process.waitFor(20, TimeUnit.SECONDS)
            assertFalse(process.isAlive, "前置条件：进程应已退出")
            assertFalse(tracker.isServerAlive(), "进程退出且无任何子孙时必须判服务端死亡")
        } finally {
            tracker.destroyTreeForcibly()
        }
    }

    @Test
    @DisplayName("包装进程退出但子孙 JVM 仍存活时不得判早夭（负控）")
    fun wrapperExitedButChildJvmAliveIsNotEarlyDeath() {
        if (runningOnWindows()) {
            // POSIX fork + re-parent 语义在 Windows 不存在，本负控只在类 Unix 平台构造
            return
        }
        val dir = tempDir()
        val wrapper = spawnWrapperThenExitSleeper(dir)
        // 关键：追踪器在启动即建立，并带真 JVM 命令行特征——即便 fork→退出零窗口没快照到子孙，
        // 也能在包装退出后按命令行特征把 re-parent 的真 JVM 认回来（与编排侧启动即 track 一致）
        val tracker = ServerProcessTracker(wrapper, jvmCommandMarkers = listOf(sleeperMarker()))
        try {
            // 等包装退出（它 fork 完 JVM 就退）；给 JVM 启动留一点时间
            wrapper.waitFor(20, TimeUnit.SECONDS)
            Thread.sleep(1500)
            assertFalse(wrapper.isAlive, "前置条件：包装进程应已退出")
            // 病灶断言：包装退出 ≠ 服务端死亡。真 JVM（re-parent 的子孙）仍在 boot / 运行，必须判活
            assertTrue(
                tracker.isServerAlive(),
                "包装进程已退出但子孙真 JVM 仍存活，不得判早夭（穿透包装层判活）",
            )
        } finally {
            // 收尾必须能把 re-parent 的真 JVM 一并收掉，不留孤儿占端口
            tracker.destroyTreeForcibly()
        }
        // 收尾后整棵树（含 re-parent 的子孙）应全部退出
        assertTrue(tracker.awaitTreeGone(15), "穿透收尾后真 JVM 必须被一并结束，不得残留孤儿")
        assertFalse(tracker.isServerAlive(), "穿透收尾后不得再有存活子孙")
    }

    @Test
    @DisplayName("穿透收尾应结束 re-parent 的子孙真 JVM")
    fun destroyTreeKillsReparentedDescendant() {
        if (runningOnWindows()) {
            return
        }
        val dir = tempDir()
        val wrapper = spawnWrapperThenExitSleeper(dir)
        val tracker = ServerProcessTracker(wrapper, jvmCommandMarkers = listOf(sleeperMarker()))
        try {
            wrapper.waitFor(20, TimeUnit.SECONDS)
            Thread.sleep(1500)
            assertTrue(tracker.isServerAlive(), "前置条件：真 JVM 应仍存活")

            tracker.destroyTreeForcibly()

            assertTrue(tracker.awaitTreeGone(15), "re-parent 的真 JVM 必须被穿透收尾结束")
            assertFalse(tracker.isServerAlive(), "收尾后不得判活")
        } finally {
            tracker.destroyTreeForcibly()
        }
    }

    @Test
    @DisplayName("温和收尾应先尝试温和结束再按需强杀整棵树")
    fun destroyTreeGracefulThenForced() {
        val dir = tempDir()
        val process = spawnDirectSleeper(dir)
        val tracker = ServerProcessTracker(process)
        try {
            assertTrue(tracker.isServerAlive(), "前置条件：服务端应存活")

            tracker.destroyTree()

            // 长睡 JVM 收到 SIGTERM / 关闭信号后会退出（无额外关闭钩子时 JVM 默认终止）
            assertTrue(tracker.awaitTreeGone(15), "温和收尾后服务端应在期限内退出")
            assertFalse(tracker.isServerAlive(), "温和收尾后不得判活")
        } finally {
            tracker.destroyTreeForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
    }
}
