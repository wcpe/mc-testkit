package top.wcpe.mc.testkit.provision

import org.junit.jupiter.api.DisplayName
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ServerLauncher] 启动助手单元测试（内置下载与运行）。
 *
 * 不连真实服务端 / 代理（那属 首个消费者验证 实机维度）。这里用一个**自带 main 的极小可运行 jar**
 * （现造一个会立即退出的 JVM 程序）验证：以子进程 `java -jar` 启动、写 pid 文件、日志落盘、
 * cwd 为运行目录、进程能正常起止。覆盖跨平台进程启动 / pid 落盘这一高风险区的正常路径。
 *
 * 命令组装的分支（自包含 jar / 运行库 classpath / paperclip / 清单损坏）经 `internal` 的
 * `buildCommand` 直接断言，不起子进程，便于穷举且不受进程时序影响。
 */
class ServerLauncherTest {

    @Test
    @DisplayName("深层工作目录拼接后超长时，Windows 优先使用较短的纯 ASCII 启动路径")
    fun shortensDeepWindowsLaunchArgument() {
        val root = File(".").absoluteFile.toPath().root.toFile()
        val work = root.resolve("temp").resolve("x".repeat(125)).resolve("run")
        val cache = root.resolve("cache").resolve("y".repeat(125))
        fun argument(jar: File): String =
            ServerLauncher.buildCommand(jar, work, "node", emptyList(), emptyList(), null).last()

        val jar = cache.resolve("server.jar")
        val relative = jar.relativeTo(work).path
        assertTrue(work.path.length + relative.length >= 260)
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        assertEquals(if (windows) jar.path else relative, argument(jar))
        assertEquals("server.jar", argument(work.resolve("server.jar")))
        val unicode = cache.resolve("中文.jar")
        assertEquals(unicode.relativeTo(work).path, argument(unicode))
    }

    @Test
    @DisplayName("解析 pid 文件时应使用服务键命名")
    fun resolvePidFileUsingServerKey() {
        val dir = File("build/test-run-dir")
        assertEquals(File(dir, "s1.pid"), provisionPidFile(dir, "s1"))
    }

    @Test
    @DisplayName("解析 classpath 启动器文件时应使用服务键命名并以点号开头")
    fun resolveClasspathFileUsingServerKey() {
        val dir = File("build/test-run-dir")
        assertEquals(File(dir, ".mc-testkit-s1-classpath.jar"), provisionClasspathFile(dir, "s1"))
    }

    @Test
    @DisplayName("1.12.x 后端程序参数不应含 nogui；1.13 - 1.14 用无横线 nogui；1.15+ 与 26.x 用 --nogui")
    fun backendServerArgsForLegacyPaperOmitNogui() {
        assertEquals(emptyList(), backendServerArgs("1.12.2"))
        assertEquals(emptyList(), backendServerArgs("1.8.8"))
        // 1.13 - 1.14：带横线写法会报「nogui is not a recognized option」并退出（实测 1.13.2 / 1.14.4）
        assertEquals(listOf("nogui"), backendServerArgs("1.13.2"))
        assertEquals(listOf("nogui"), backendServerArgs("1.14.4"))
        assertEquals(listOf("--nogui"), backendServerArgs("1.15.2"))
        assertEquals(listOf("--nogui"), backendServerArgs("1.20.1"))
        // 新版号方案：26.2 的第二段是补丁/次版本，不能按 1.x 的 minor≤12 误判成旧服
        assertEquals(listOf("--nogui"), backendServerArgs("26.2"))
        assertEquals(listOf("--nogui"), backendServerArgs("26.1.2"))
    }

    @Test
    @DisplayName("解析 Java 可执行文件时应返回有效名称")
    fun resolveExistingJavaExecutable() {
        val exe = javaExecutable()
        // 要么是 java.home/bin 下存在的绝对路径，要么回退为裸名 java/java.exe
        assertTrue(exe.endsWith("java") || exe.endsWith("java.exe"), "应为 java 可执行：$exe")
    }

    @Test
    @DisplayName("启动不存在的 jar 时应抛出中文错误")
    fun rejectMissingJarWithChineseError() {
        val ex = assertFailsWith<IllegalArgumentException> {
            ServerLauncher.launch(
                jar = File("build/no-such.jar"),
                runDirectory = File("build/test-run-x"),
                key = "s1",
            )
        }
        assertTrue(ex.message!!.contains("不存在"), "应提示 jar 不存在：${ex.message}")
    }

    @Test
    @DisplayName("启动可运行 jar 时应写入 pid 文件与日志")
    fun launchRunnableJarAndWritePidAndLog() {
        val workDir = File("build/test-launch-${System.nanoTime()}").apply { mkdirs() }
        val jar = createImmediateExitJar(File(workDir, "hello.jar"))

        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = workDir,
            key = "node1",
            serverArgs = listOf("ok"),
        )
        try {
            // pid 文件写入且首行为该进程 pid（第二行是启动时刻，用于收尾前的身份核对）
            val pidFile = provisionPidFile(workDir, "node1")
            assertTrue(pidFile.isFile, "pid 文件应写入：${pidFile.absolutePath}")
            val pidLines = pidFile.readLines(Charsets.UTF_8)
            assertEquals(process.pid().toString(), pidLines.first().trim(), "首行必须是 pid")
            assertTrue(
                pidLines.size >= 2 && pidLines[1].trim().toLongOrNull() != null,
                "第二行应是启动时刻（ms），供收尾时核对身份防 pid 复用误杀；实际内容：$pidLines",
            )

            // 进程应能在合理时间内自行退出（极小程序立即退出）
            val exited = process.waitFor(30, TimeUnit.SECONDS)
            assertTrue(exited, "极小程序应已退出")
            assertEquals(0, process.exitValue())

            // 日志文件落在运行目录、且捕获到程序输出
            val logFile = File(workDir, "node1.log")
            assertTrue(logFile.isFile, "日志文件应落在运行目录：${logFile.absolutePath}")
            assertTrue(logFile.readText().contains("MC_TESTKIT_LAUNCH_OK"), "应捕获到子进程输出")
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    @DisplayName("记录启动日志时不应泄露环境变量值")
    fun avoidLoggingEnvironmentVariableValues() {
        val workDir = File("build/test-launch-env-${System.nanoTime()}").apply { mkdirs() }
        val jar = createImmediateExitJar(File(workDir, "hello.jar"))
        val messages = mutableListOf<String>()
        val environmentValue = "environment-value-sentinel"

        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = workDir,
            key = "node-env",
            environment = mapOf("NODE_ENV_SENTINEL" to environmentValue),
            logger = messages::add,
        )
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertTrue(messages.isNotEmpty())
            assertTrue(messages.none { environmentValue in it }, "ServerLauncher 日志不得打印环境变量值")
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    @DisplayName("启动器应把用户 JVM 参数置于 jar 之前并传入子进程")
    fun launchPassesConfiguredJvmArgumentsToChildProcess() {
        val workDir = File("build/test-launch-jvm-${System.nanoTime()}").apply { mkdirs() }
        val jar = createImmediateExitJar(File(workDir, "hello.jar"))

        val process = ServerLauncher.launch(
            jar = jar,
            runDirectory = workDir,
            key = "node-jvm",
            jvmArgs = listOf("-Dmc.testkit.jvm.sentinel=enabled"),
        )
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
            assertTrue(
                File(workDir, "node-jvm.log").readText().contains("jvm=enabled"),
                "子进程应读取到启动器输入的 JVM 参数",
            )
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    @DisplayName("服务端运行库存在时应使用完整 classpath 启动非自包含服务端 jar")
    fun launchServerJarWithRuntimeLibraries() {
        val workDir = File("build/test-launch-libraries-${System.nanoTime()}").apply { mkdirs() }
        val serverJar = createThinServerLayout(workDir)

        val process = ServerLauncher.launch(serverJar, workDir, "server")
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "服务端探针应已退出")
            assertEquals(0, process.exitValue())
            assertTrue(File(workDir, "server.log").readText().contains("MC_TESTKIT_LAUNCH_OK"))
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    @DisplayName("运行目录与运行库名含空格时仍应经 classpath 启动成功")
    fun launchServerJarFromPathContainingSpaces() {
        val workDir = File("build/test-launch 空格 目录-${System.nanoTime()}").apply { mkdirs() }
        val serverJar = createThinServerLayout(workDir, probeLibraryName = "probe 副本.jar")

        val process = ServerLauncher.launch(serverJar, workDir, "server")
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "服务端探针应已退出")
            val log = File(workDir, "server.log").readText()
            assertEquals(0, process.exitValue(), "空格路径不得截断 Class-Path：$log")
            assertTrue(log.contains("MC_TESTKIT_LAUNCH_OK"), "应捕获到子进程输出：$log")
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    @DisplayName("运行目录含空格与中文时仍应能启动自包含 jar")
    fun launchSelfContainedJarFromPathContainingNonAscii() {
        val workDir = File("build/test-launch 空格 中文-${System.nanoTime()}").apply { mkdirs() }
        val jar = createImmediateExitJar(File(workDir, "hello.jar"))

        val process = ServerLauncher.launch(jar, workDir, "node")
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "探针应已退出")
            val log = File(workDir, "node.log").readText()
            assertEquals(0, process.exitValue(), "非 ASCII 目录不得让 jar 找不到：$log")
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    @DisplayName("命令行参数里不得出现非 ASCII 路径")
    fun commandArgumentsStayAscii() {
        // Windows 下 Java 向子进程传参会把非 ASCII 字符换成 `?`，带中文的绝对路径会让 jar 找不到；
        // 故 `-jar` / `-cp` 一律相对运行目录给出（见 ServerLauncher.launchArgument）
        val workDir = File("build/test-command 空格 中文-${System.nanoTime()}").apply { mkdirs() }
        val jar = createImmediateExitJar(File(workDir, "hello.jar"))

        val command = ServerLauncher.buildCommand(jar, workDir, "node", emptyList(), emptyList(), null)

        assertEquals("hello.jar", command[command.indexOf("-jar") + 1], "jar 应相对运行目录给出：$command")
        assertTrue(
            command.none { argument -> argument.any { it.code > 0x7f } },
            "命令行参数不得含非 ASCII 字符：$command",
        )
    }

    @Test
    @DisplayName("记录启动日志时应说明按运行库 classpath 启动")
    fun logRuntimeClasspathLaunchMode() {
        val workDir = File("build/test-command-log-${System.nanoTime()}").apply { mkdirs() }
        val serverJar = createThinServerLayout(workDir)
        val messages = mutableListOf<String>()

        ServerLauncher.buildCommand(serverJar, workDir, "server", emptyList(), emptyList(), null, messages::add)

        assertTrue(messages.isNotEmpty(), "应输出选路日志")
        assertTrue(messages.any { "运行库" in it }, "应说明按运行库 classpath 启动：$messages")
    }

    @Test
    @DisplayName("组装命令时无运行库目录应沿用 java -jar 原路径")
    fun buildCommandKeepsJarModeWithoutLibraries() {
        val workDir = File("build/test-command-plain-${System.nanoTime()}").apply { mkdirs() }
        val jar = createImmediateExitJar(File(workDir, "hello.jar"))

        val command = ServerLauncher.buildCommand(jar, workDir, "node", listOf("-Xmx1G"), listOf("--nogui"), null)

        assertEquals(listOf(javaExecutable(), "-Xmx1G", "-jar", jar.name, "--nogui"), command)
        assertFalse(provisionClasspathFile(workDir, "node").exists(), "未启用 classpath 启动器时不应生成它")
    }

    @Test
    @DisplayName("组装命令时无 Main-Class 的 jar 应沿用 java -jar 原路径")
    fun buildCommandKeepsJarModeWithoutMainClass() {
        val workDir = File("build/test-command-nomain-${System.nanoTime()}").apply { mkdirs() }
        val jar = File(workDir, "no-main.jar").apply { parentFile?.mkdirs() }
        JarOutputStream(jar.outputStream()).use { /* 无清单，仅一个空 jar */ }

        val command = ServerLauncher.buildCommand(jar, workDir, "node", emptyList(), emptyList(), null)

        assertTrue(command.contains("-jar"), "无入口类时应按自包含 jar 启动：$command")
    }

    @Test
    @DisplayName("组装命令时清单不可读的 jar 应退回 java -jar 而非抛异常")
    fun buildCommandFallsBackToJarModeWhenManifestUnreadable() {
        val workDir = File("build/test-command-broken-${System.nanoTime()}").apply { mkdirs() }
        val jar = File(workDir, "broken.jar").apply {
            parentFile?.mkdirs()
            writeText("这不是一个 zip 文件")
        }

        val command = ServerLauncher.buildCommand(jar, workDir, "node", emptyList(), emptyList(), null)

        assertTrue(command.contains("-jar"), "读不出清单时应退回 -jar 让子进程自行报错：$command")
    }

    @Test
    @DisplayName("组装命令时 paperclip 主入口应从运行目录内的副本启动")
    fun buildCommandKeepsJarModeForPaperclipMain() {
        val workDir = File("build/test-command-paperclip-${System.nanoTime()}").apply { mkdirs() }
        createThinServerLayout(workDir)
        val paperclipJar = createMainOnlyJar(File(workDir, "paperclip.jar"), "io.papermc.paperclip.Main")

        val command = ServerLauncher.buildCommand(paperclipJar, workDir, "paperclip", emptyList(), emptyList(), null)

        assertTrue(command.contains("-jar"), "paperclip 必须自己引导，不得替它拼 classpath：$command")
        // 老 paperclip 无法从深层缓存路径启动，故启动的是运行目录内的副本而非原 jar（见 paperclipLaunchArgument）
        val staged = provisionStagedServerJar(workDir, "paperclip")
        assertEquals(staged.name, command[command.indexOf("-jar") + 1], "应从运行目录内的副本启动：$command")
        assertTrue(staged.isFile, "副本必须已落在运行目录：${staged.absolutePath}")
        assertFalse(provisionClasspathFile(workDir, "paperclip").exists(), "paperclip 场景不应生成 classpath 启动器")
    }

    @Test
    @DisplayName("paperclip 副本与缓存 jar 内容一致且重复组装不重拷")
    fun paperclipStagedCopyIsIdempotent() {
        val workDir = File("build/test-paperclip-staged-${System.nanoTime()}").apply { mkdirs() }
        // 源 jar 放在运行目录之外，模拟 ~/.gradle/caches/mc-testkit-jars/... 这类深层缓存路径
        val cacheJar = createMainOnlyJar(
            File("build/test-paperclip-cache-${System.nanoTime()}/1620.jar"),
            "io.papermc.paperclip.Paperclip",
        )
        cacheJar.writeBytes(cacheJar.readBytes() + ByteArray(2048) { it.toByte() })

        ServerLauncher.buildCommand(cacheJar, workDir, "v12", emptyList(), emptyList(), null)
        val staged = provisionStagedServerJar(workDir, "v12")
        assertTrue(staged.isFile, "首次组装应把 jar 拷进运行目录：${staged.absolutePath}")
        assertContentEquals(cacheJar.readBytes(), staged.readBytes(), "副本内容必须与缓存 jar 一致")

        val firstModified = staged.lastModified()
        ServerLauncher.buildCommand(cacheJar, workDir, "v12", emptyList(), emptyList(), null)

        assertEquals(firstModified, staged.lastModified(), "长度与修改时间未变时不得重拷")
    }

    @Test
    @DisplayName("paperclip 副本按长度与修改时间判断，源 jar 变了就重新拷贝")
    fun paperclipStagedCopyRefreshesWhenSourceChanges() {
        val workDir = File("build/test-paperclip-refresh-${System.nanoTime()}").apply { mkdirs() }
        val cacheJar = createMainOnlyJar(File(workDir, "source.jar"), "io.papermc.paperclip.Paperclip")
        ServerLauncher.buildCommand(cacheJar, workDir, "v12", emptyList(), emptyList(), null)
        val staged = provisionStagedServerJar(workDir, "v12")
        val firstModified = staged.lastModified()

        // 换构建：源 jar 变大且修改时间推后
        cacheJar.writeBytes(cacheJar.readBytes() + ByteArray(1024) { 7 })
        assertTrue(cacheJar.setLastModified(firstModified + 5_000), "前置条件：源 jar 修改时间应能推后")

        ServerLauncher.buildCommand(cacheJar, workDir, "v12", emptyList(), emptyList(), null)

        assertEquals(cacheJar.length(), staged.length(), "源 jar 变了应重新拷贝")
        assertContentEquals(cacheJar.readBytes(), staged.readBytes(), "副本内容必须跟上源 jar")
    }

    @Test
    @DisplayName("paperclip 副本按服务键隔离，不同后端互不覆盖")
    fun paperclipStagedCopyIsolatesByKey() {
        val workDir = File("build/test-paperclip-keys-${System.nanoTime()}").apply { mkdirs() }
        val firstJar = createMainOnlyJar(File(workDir, "a.jar"), "io.papermc.paperclip.Paperclip")
        firstJar.writeBytes(firstJar.readBytes() + ByteArray(16) { 1 })
        val secondJar = createMainOnlyJar(File(workDir, "b.jar"), "io.papermc.paperclip.Paperclip")
        secondJar.writeBytes(secondJar.readBytes() + ByteArray(32) { 2 })

        ServerLauncher.buildCommand(firstJar, workDir, "node1", emptyList(), emptyList(), null)
        ServerLauncher.buildCommand(secondJar, workDir, "node2", emptyList(), emptyList(), null)

        val firstStaged = provisionStagedServerJar(workDir, "node1")
        val secondStaged = provisionStagedServerJar(workDir, "node2")
        assertContentEquals(firstJar.readBytes(), firstStaged.readBytes(), "node1 的副本不得被 node2 覆盖")
        assertContentEquals(secondJar.readBytes(), secondStaged.readBytes(), "node2 的副本应独立存在")
    }

    @Test
    @DisplayName("组装命令时运行库存在应以启动器 jar 传完整 classpath")
    fun buildCommandUsesRuntimeClasspathWhenLibrariesPresent() {
        val workDir = File("build/test-command-libraries-${System.nanoTime()}").apply { mkdirs() }
        val serverJar = createThinServerLayout(workDir)

        val command = ServerLauncher.buildCommand(serverJar, workDir, "server", emptyList(), emptyList(), null)

        assertEquals(
            listOf(
                javaExecutable(),
                "-cp",
                provisionClasspathFile(workDir, "server").name,
                LaunchProbeMain::class.java.name,
            ),
            command,
            "thin jar 应经启动器 jar 传 classpath 并显式给出主类",
        )
        val classpath = assembleClassPath(serverJar, workDir)
        assertEquals("server.jar", classpath.first(), "服务端 jar 必须排在 classpath 首位：$classpath")
        assertTrue(
            classpath.contains("$INJECTED_LIBRARY_DIR_NAME/probe.jar"),
            "注入运行库应接进 classpath：$classpath",
        )
        assertTrue(
            classpath.contains("$INJECTED_LIBRARY_DIR_NAME/kotlin-stdlib.jar"),
            "注入运行库应接进 classpath：$classpath",
        )
    }

    @Test
    @DisplayName("组装命令时 paperclip 自带的 libraries 不得进入 classpath")
    fun buildCommandIgnoresPaperclipOwnedLibraries() {
        val workDir = File("build/test-command-paperclip-libs-${System.nanoTime()}").apply { mkdirs() }
        // 模拟 paperclip 运行期自行下载到 libraries/ 的库（上一轮残留）：不得被扫进 classpath，
        // 否则会顶掉该版本自带库（实测 1.16.5 因此 NoSuchMethodError 启动即崩）
        val paperclipLibraries = File(workDir, "libraries/org/yaml/snakeyaml/2.6").apply { mkdirs() }
        createProbeLibraryJar(File(paperclipLibraries, "snakeyaml-2.6.jar"))
        val serverJar = createMainOnlyJar(File(workDir, "server.jar"))

        val command = ServerLauncher.buildCommand(serverJar, workDir, "node", emptyList(), emptyList(), null)

        assertTrue(command.contains("-jar"), "paperclip 自带库不得进 classpath，应走 -jar：$command")
        assertFalse(
            provisionClasspathFile(workDir, "node").exists(),
            "不得为 paperclip 自带库生成 classpath 启动器",
        )
    }

    @Test
    @DisplayName("组装命令时旧版 paperclip 入口即使存在注入运行库也应从运行目录副本启动")
    fun buildCommandKeepsJarModeForLegacyPaperclipMain() {
        val workDir = File("build/test-command-paperclip-legacy-${System.nanoTime()}").apply { mkdirs() }
        // 1.8.8–1.17.1 的 paperclip 入口是 io.papermc.paperclip.Paperclip（与新版 Main 不同名）
        val paperclipJar = createMainOnlyJar(File(workDir, "paperclip.jar"), "io.papermc.paperclip.Paperclip")
        createInjectedLibraries(workDir)

        val command = ServerLauncher.buildCommand(paperclipJar, workDir, "paperclip", emptyList(), emptyList(), null)

        assertTrue(command.contains("-jar"), "paperclip 必须自己引导，不得替它拼 classpath：$command")
        val staged = provisionStagedServerJar(workDir, "paperclip")
        assertEquals(staged.name, command[command.indexOf("-jar") + 1], "应从运行目录内的副本启动：$command")
        assertTrue(staged.isFile, "副本必须已落在运行目录：${staged.absolutePath}")
        assertFalse(provisionClasspathFile(workDir, "paperclip").exists(), "paperclip 场景不应生成 classpath 启动器")
    }

    @Test
    @DisplayName("组装命令时 Class-Path 条目的空格应按 UTF-8 百分号编码")
    fun buildCommandEncodesSpacesInClasspathEntries() {
        val workDir = File("build/test-command 空格 目录-${System.nanoTime()}").apply { mkdirs() }
        val serverJar = createThinServerLayout(workDir, probeLibraryName = "probe 副本.jar")

        val classpath = assembleClassPath(serverJar, workDir)

        assertTrue(classpath.any { "%20" in it }, "空格必须编码为 %20，否则 JVM 会截断条目：$classpath")
        assertTrue(classpath.none { " " in it }, "Class-Path 条目不得含未编码空格：$classpath")
        val decoded = classpath.map { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }
        assertTrue(
            decoded.contains("$INJECTED_LIBRARY_DIR_NAME/probe 副本.jar"),
            "编码后必须能还原原运行库路径：$classpath",
        )
    }

    @Test
    @DisplayName("组装命令时运行库应按相对路径升序排列且多次调用结果一致")
    fun buildCommandSortsLibrariesDeterministically() {
        val workDir = File("build/test-command-order-${System.nanoTime()}").apply { mkdirs() }
        val librariesDir = File(workDir, INJECTED_LIBRARY_DIR_NAME).apply { mkdirs() }
        val serverJar = createMainOnlyJar(File(workDir, "server.jar"))
        listOf("c.jar", "a.jar", "b.jar").forEach { createProbeLibraryJar(File(librariesDir, it)) }

        val first = assembleClassPath(serverJar, workDir)
        val second = assembleClassPath(serverJar, workDir)

        assertEquals(
            listOf(
                "server.jar",
                "$INJECTED_LIBRARY_DIR_NAME/a.jar",
                "$INJECTED_LIBRARY_DIR_NAME/b.jar",
                "$INJECTED_LIBRARY_DIR_NAME/c.jar",
            ),
            first,
        )
        assertEquals(first, second, "装载顺序必须稳定，不能依赖文件系统返回顺序")
    }

    @Test
    @DisplayName("按自包含 jar 启动时不应残留上轮的 classpath 启动器")
    fun launchRemovesStaleClasspathLauncherWhenSelfContained() {
        val workDir = File("build/test-launch-stale-${System.nanoTime()}").apply { mkdirs() }
        val jar = createImmediateExitJar(File(workDir, "hello.jar"))
        val staleLauncher = provisionClasspathFile(workDir, "node").apply { writeText("上一轮残留") }
        assertTrue(staleLauncher.isFile, "前置条件：存在上一轮残留的启动器")

        val process = ServerLauncher.launch(jar = jar, runDirectory = workDir, key = "node")
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "极小程序应已退出")
            assertFalse(staleLauncher.exists(), "本轮走 -jar 路径时不得残留旧启动器，避免误用旧依赖清单")
        } finally {
            process.destroyForcibly()
        }
    }

    /**
     * 铺出 thin jar 服务端布局：运行目录下只有清单的 `server.jar`，依赖拆到注入运行库目录。
     *
     * @param probeLibraryName 探针库文件名（可含空格，用于覆盖路径编码场景）。
     */
    private fun createThinServerLayout(workDir: File, probeLibraryName: String = "probe.jar"): File {
        workDir.mkdirs()
        createInjectedLibraries(workDir, probeLibraryName)
        return createMainOnlyJar(File(workDir, "server.jar"))
    }

    /** 铺出消费方注入的运行库目录（[INJECTED_LIBRARY_DIR_NAME]），返回该目录。 */
    private fun createInjectedLibraries(workDir: File, probeLibraryName: String = "probe.jar"): File {
        val librariesDir = File(workDir, INJECTED_LIBRARY_DIR_NAME).apply { mkdirs() }
        createProbeLibraryJar(File(librariesDir, probeLibraryName))
        Files.copy(codeSourceFile(Unit::class.java).toPath(), File(librariesDir, "kotlin-stdlib.jar").toPath())
        return librariesDir
    }

    /** 创建只有 Main-Class 清单的服务端 jar，入口类由运行库提供。 */
    private fun createMainOnlyJar(target: File, mainClass: String = LaunchProbeMain::class.java.name): File {
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.MAIN_CLASS] = mainClass
        }
        target.parentFile?.mkdirs()
        JarOutputStream(target.outputStream(), manifest).use { }
        return target
    }

    /** 创建运行库 jar，把探针入口类放入注入运行库目录模拟 thin jar 服务端的依赖布局。 */
    private fun createProbeLibraryJar(target: File): File {
        val resourceName = LaunchProbeMain::class.java.name.replace('.', '/') + ".class"
        val bytes = LaunchProbeMain::class.java.classLoader.getResourceAsStream(resourceName)!!.use { it.readBytes() }
        target.parentFile?.mkdirs()
        JarOutputStream(target.outputStream()).use { output ->
            output.putNextEntry(java.util.jar.JarEntry(resourceName))
            output.write(bytes)
            output.closeEntry()
        }
        return target
    }

    /** 走一遍命令组装，并读出生成的启动器清单里的 `Class-Path` 条目。 */
    private fun assembleClassPath(serverJar: File, workDir: File, key: String = "server"): List<String> {
        ServerLauncher.buildCommand(serverJar, workDir, key, emptyList(), emptyList(), null)
        return readClassPath(provisionClasspathFile(workDir, key))
    }

    /** 读取启动器 jar 清单里的 `Class-Path` 条目（空格分隔）。 */
    private fun readClassPath(launcher: File): List<String> = JarFile(launcher).use { jar ->
        val raw = jar.manifest?.mainAttributes?.getValue(Attributes.Name.CLASS_PATH)
            ?: error("启动器缺少 Class-Path 清单项：${launcher.absolutePath}")
        raw.split(" ").filter { it.isNotEmpty() }
    }

    /**
     * 现造一个会立即退出的可运行 jar：Manifest 的 `Main-Class` 指向本测试模块已编译的辅助入口
     * [LaunchProbeMain]，并把其 .class 打入 jar。
     *
     * [LaunchProbeMain] 是 Kotlin 代码，运行时需 kotlin-stdlib；故同时把 stdlib 与本测试模块的
     * classes 目录经 `Class-Path` 清单项接进来（从入口类与某 Kotlin 类的代码源定位），使
     * `java -jar` 能加载到入口与其依赖，独立子进程内正常退出（退出码 0）。
     */
    private fun createImmediateExitJar(target: File): File {
        val entryClassRoot = codeSourceFile(LaunchProbeMain::class.java)
        val kotlinStdlibJar = codeSourceFile(Unit::class.java)
        val classPath = listOf(entryClassRoot, kotlinStdlibJar)
            .map { it.toURI().toString() }
            .joinToString(" ")

        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.MAIN_CLASS] = LaunchProbeMain::class.java.name
            mainAttributes[Attributes.Name.CLASS_PATH] = classPath
        }
        target.parentFile?.mkdirs()
        JarOutputStream(target.outputStream(), manifest).use { /* 仅清单即可，入口经 Class-Path 加载 */ }
        return target
    }

    /** 定位某类的代码源（.class 所在的目录或 jar 文件）。 */
    private fun codeSourceFile(clazz: Class<*>): File =
        File(clazz.protectionDomain.codeSource.location.toURI())
}

/**
 * 测试辅助入口：作为临时可运行 jar 的 `Main-Class`。
 *
 * 打印约定字符串后立即退出（退出码 0），供 [ServerLauncherTest] 验证子进程启动 / 日志捕获 / 收尾。
 */
object LaunchProbeMain {
    @JvmStatic
    fun main(args: Array<String>) {
        println("MC_TESTKIT_LAUNCH_OK args=${args.joinToString(",")} jvm=${System.getProperty("mc.testkit.jvm.sentinel")}")
    }
}
