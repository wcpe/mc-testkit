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

    // ── 红1 回归：PTY 进程 toHandle() 不受支持 ──

    /**
     * 派生一个**不带 `-D` 启动令牌**、但命令行带 `.mc-testkit-` 片段的长睡 JVM——
     * 模拟「同账号另一项目的同名后端」：它也有 `.mc-testkit-<key>-` 命令行特征，但没有本轮令牌。
     *
     * 命令行里塞一个 `-Dfake.mc-testkit-s1-server.jar` 参数即可让它携带该片段（JVM 不校验未知 -D）。
     */
    private fun spawnCrossProjectSleeper(workDir: File): Process {
        val source = writeSleeper(workDir)
        val pb = ProcessBuilder(
            currentJavaExecutable(),
            "-Dfake=.mc-testkit-s1-server.jar",
            source.absolutePath,
        )
        pb.directory(workDir)
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(File(workDir, "cross.log")))
        return pb.start()
    }

    @Test
    @DisplayName("PTY 真实进程登记追踪不得抛 UnsupportedOperationException")
    @org.junit.jupiter.api.Timeout(40)
    fun ptyProcessTrackingDoesNotCrashOnToHandle() {
        org.junit.jupiter.api.Assumptions.assumeTrue(PseudoTerminal.isAvailable(), "当前环境没有可用的 pty4j 原生后端")
        val workDir = tempDir()
        // 用 ServerLauncher 以 pty=true 起真实进程：服务端是 PTY 分配器的子进程。
        // 这会触发 LaunchProbeMain（立即退出）——但我们关注的是「登记 + 判活不炸」，不关注服务端是否长活。
        val jar = createImmediateExitJarForTracker(File(workDir, "probe.jar"))
        val process = ServerLauncher.launch(jar = jar, runDirectory = workDir, key = "ptynode", pty = true)
        try {
            // 病灶断言：pty4j 的进程不覆盖 toHandle()——若追踪器误用 process.toHandle()，这里构造即抛
            // UnsupportedOperationException。不抛即通过；再验证判活 / 收尾路径同样不依赖 toHandle()。
            val tracker = ServerProcessTracker(process, jvmCommandMarkers = emptyList())
            // 判活与收尾都必须能跑完（进程可能已退出或仍活着，两种都合法，只要不被 toHandle() 绊倒）
            tracker.isServerAlive()
            tracker.destroyTreeForcibly()
            assertTrue(tracker.awaitTreeGone(15), "PTY 进程树收尾后应全部退出")
        } finally {
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
    }

    // ── 红2 回归：跨项目同名后端不得被误认 / 误杀 ──

    @Test
    @DisplayName("兜底认领只信本轮令牌：无令牌的同名后端进程不得被并入")
    fun crossProjectSameNameBackendIsNotClaimed() {
        if (runningOnWindows()) {
            return
        }
        val dir = tempDir()
        // 本轮「服务端」：包装 fork 出带令牌的 sleeper 后退出
        val wrapper = spawnWrapperWithToken(dir, "token-of-this-round")
        val tracker = ServerProcessTracker(wrapper, jvmCommandMarkers = listOf("-D${ServerLauncher.LAUNCH_TOKEN_PROPERTY}=token-of-this-round"))
        // 「另一项目的同名后端」：命令行带 `.mc-testkit-s1-` 片段但没有本轮令牌
        val crossProject = spawnCrossProjectSleeper(dir)
        try {
            wrapper.waitFor(20, TimeUnit.SECONDS)
            Thread.sleep(1500)
            assertFalse(wrapper.isAlive, "前置条件：包装已退出")

            // 触发兜底扫描：只有「带本轮令牌」的进程能被并入；无令牌的跨项目进程即便命令行相似也不得并入
            assertTrue(tracker.isServerAlive(), "带本轮令牌的真 JVM 应被认回判活")
            // 收尾只该杀本轮进程，绝不该碰跨项目同名后端
            tracker.destroyTreeForcibly()
            tracker.awaitTreeGone(15)

            assertTrue(crossProject.isAlive, "跨项目同名后端（无本轮令牌）不得被误杀——它不归本轮收尾")
        } finally {
            tracker.destroyTreeForcibly()
            crossProject.destroyForcibly()
            crossProject.waitFor(10, TimeUnit.SECONDS)
        }
    }

    /**
     * 包装 fork 出**带指定启动令牌**的 sleeper 后退出：真 JVM 命令行带 `-Dmc-testkit.launch-token=<token>`，
     * 与 [ServerLauncher] 注入令牌后的真实形态一致。
     */
    private fun spawnWrapperWithToken(workDir: File, token: String): Process {
        val source = writeSleeper(workDir)
        val log = File(workDir, "sleeper.log").absolutePath
        val java = currentJavaExecutable()
        val script = "\"$java\" \"-D${ServerLauncher.LAUNCH_TOKEN_PROPERTY}=$token\" \"${source.absolutePath}\" >\"$log\" 2>&1 & exit 0"
        val pb = ProcessBuilder("bash", "-c", script)
        pb.directory(workDir)
        return pb.start()
    }

    /** 造一个会立即退出的可运行 jar（入口经 Class-Path 接上本测试模块与 kotlin-stdlib），供 PTY 启动用。 */
    private fun createImmediateExitJarForTracker(target: File): File {
        val entryClassRoot = File(LaunchProbeMain::class.java.protectionDomain.codeSource.location.toURI())
        val kotlinStdlibJar = File(Unit::class.java.protectionDomain.codeSource.location.toURI())
        val classPath = listOf(entryClassRoot, kotlinStdlibJar).joinToString(" ") { it.toURI().toString() }
        val manifest = java.util.jar.Manifest().apply {
            mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[java.util.jar.Attributes.Name.MAIN_CLASS] = LaunchProbeMain::class.java.name
            mainAttributes[java.util.jar.Attributes.Name.CLASS_PATH] = classPath
        }
        target.parentFile?.mkdirs()
        java.util.jar.JarOutputStream(target.outputStream(), manifest).use { }
        return target
    }
}
