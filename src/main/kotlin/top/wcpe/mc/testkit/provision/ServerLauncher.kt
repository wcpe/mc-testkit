package top.wcpe.mc.testkit.provision

import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

/** 当前是否为 Windows 平台（决定 java 可执行名）。 */
private val isWindows: Boolean
    get() = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

/**
 * Paper 的 paperclip 引导入口。
 *
 * paperclip 会自行下载并装载运行库（且会重定位类），编排器替它拼 classpath 反而会打断引导流程，
 * 故识别到该入口时一律保留 `java -jar` 原路径。
 *
 * 实测两个入口名：1.8.8–1.17.1 为 `io.papermc.paperclip.Paperclip`，1.18.2+ 为
 * `io.papermc.paperclip.Main`——按包前缀识别，paperclip 变体也留在安全侧。
 */
internal const val PAPERCLIP_MAIN_CLASS_PREFIX = "io.papermc.paperclip."

/**
 * 消费方注入运行库的目录名（thin jar 服务端把依赖拆到这里，由启动器接进 classpath）。
 *
 * 与 paperclip 自有的 `libraries/` **刻意分离**：`libraries/` 是 paperclip 运行期的下载目标，
 * 且跨轮保留在运行目录里；若扫描它，上一轮下载的服务端库会被下一轮强行接进 classpath，
 * 顶掉该版本自带库（实测 1.16.5 因 snakeyaml 2.6 报 `NoSuchMethodError` 启动即崩）。
 */
internal const val INJECTED_LIBRARY_DIR_NAME = "server-libraries"

/**
 * 按 Minecraft 版本选择后端程序参数。
 *
 * Paper/CraftBukkit 的 `nogui` 形式随版本而变（实测 1.13.2 / 1.14.4：带横线写法会报
 * `nogui is not a recognized option` 并打印 help 退出）：
 * - **1.12.x 及更早**：不识别任何形式——不传；
 * - **1.13 - 1.14**：只识别无横线写法 `nogui`；
 * - **1.15+** 与 **26.x 新版号方案**（无 `1.` 前缀，如 `26.2`）：使用 `--nogui` 关闭图形界面。
 *
 * @param minecraftVersion 如 `1.12.2` / `1.13.2` / `1.20.1` / `26.2`
 */
fun backendServerArgs(minecraftVersion: String): List<String> {
    val parts = minecraftVersion.trim().split('.')
    val major = parts.getOrNull(0)?.toIntOrNull()
    // 新版号方案（26.x 起）：第一段是年份，不是 1.x 的 minor——一律现代参数
    if (major != null && major >= 26) {
        return listOf("--nogui")
    }
    val minor = parts.getOrNull(1)?.toIntOrNull()
    return when {
        // 1.12 及更早：不识别任何 nogui 形式
        minor != null && minor <= 12 -> emptyList()
        // 1.13 - 1.14：仅识别无横线写法
        minor != null && minor <= 14 -> listOf("nogui")
        // 1.15+；解析失败时保守使用现代形式
        else -> listOf("--nogui")
    }
}

/**
 * 当前 JVM 自带的 `java` 可执行路径（跨平台：Windows 为 `java.exe`）。
 *
 * 用运行编排插件的同一 JDK 起服务端 / 代理，避免依赖 PATH 上的 `java`（可移植 / 可控）。
 */
internal fun javaExecutable(): String {
    val javaHome = System.getProperty("java.home")
    val name = if (isWindows) "java.exe" else "java"
    val candidate = File(javaHome, "bin").resolve(name)
    return if (candidate.isFile) candidate.absolutePath else name
}

/** 某进程 key 的 pid 文件：`<key>.pid`（供收尾按 pid 杀；与 机器人驱动与结果判定 同款思路，本包自带不改 `bot/`）。 */
fun provisionPidFile(runDirectory: File, key: String): File = File(runDirectory, "$key.pid")

/** 某进程 key 的 classpath 启动器：`.mc-testkit-<key>-classpath.jar`（仅运行库场景生成，见 [ServerLauncher]）。 */
internal fun provisionClasspathFile(runDirectory: File, key: String): File =
    File(runDirectory, ".mc-testkit-$key-classpath.jar")

/** 某进程 key 的 paperclip 引导 jar 副本：`.mc-testkit-<key>-server.jar`（仅 paperclip 场景生成，见 [ServerLauncher]）。 */
internal fun provisionStagedServerJar(runDirectory: File, key: String): File =
    File(runDirectory, ".mc-testkit-$key-server.jar")

/**
 * 精简的服务端 / 代理启动助手（内置下载与运行）。
 *
 * 只做一件事：给定 jar + 运行目录 + JVM 参数，以**子进程**启动 server/proxy，返回 [Process]，
 * 并把 pid 落盘供收尾（按 pid 杀，保证不残留占端口）。不做就绪等待、不做前台 / 后台编排、
 * 不做集群批量与收尾接线——那是 任务自动编排 整合器的事（本包只提供启动原语）。
 *
 * 自包含构件（Paper / 代理 jar）走 `java <jvmArgs> -jar <jar> <serverArgs>`；
 * 运行目录下存在 [INJECTED_LIBRARY_DIR_NAME] 的 thin jar 构件（如部分 Folia / Forge 系）走
 * `java <jvmArgs> -cp <启动器 jar> <Main-Class> <serverArgs>`，启动器 jar 只带一份
 * `Class-Path` 清单，把服务端 jar 与全部注入运行库接进来（同时规避 Windows 命令行长度限制）。
 * 两条路径的 jar 都相对运行目录给出（见 [launchArgument]），以免 Windows 下命令行里的非 ASCII 字符被吞。
 *
 * 在 `runDirectory` 运行（cwd）。日志重定向到运行目录下 `<key>.log`，合并 stderr。
 * 不在此连真服 / 判定（结果以桩写出的结果文件为权威，见 verify/）。
 */
object ServerLauncher {

    /**
     * 启动令牌系统属性名：每次启动注入 `-Dmc-testkit.launch-token=<uuid>` 到服务端 JVM 命令行。
     *
     * 该令牌是**本轮启动的唯一标识**：穿透包装层兜底认领真 JVM 时按它从全量进程表认回——
     * 同账号另一项目的同名后端（命令行里同样有 `.mc-testkit-<key>-server.jar`）**没有**这个令牌，
     * 从而不会被误并进来误杀（见 [ServerProcessTracker]）。
     */
    internal const val LAUNCH_TOKEN_PROPERTY = "mc-testkit.launch-token"

    /**
     * 本 JVM 内「进程 → 其启动令牌」的登记表（穿透包装层兜底认领的唯一凭据来源）。
     *
     * 进程对象作弱生命周期的 key 即可：编排侧进程收尾后会把它从追踪表一并移除（见编排层），
     * 不会随 Gradle daemon 长期累积。
     */
    private val launchTokens = java.util.concurrent.ConcurrentHashMap<Process, String>()

    /** 登记某进程的启动令牌（[launch] 内部调用）。 */
    private fun registerLaunchToken(process: Process, token: String) {
        launchTokens[process] = token
    }

    /**
     * 取某进程启动时注入的令牌；未登记（非 [launch] 起的进程 / 旧路径）时返回 null。
     *
     * 兜底认领真 JVM 只信这个令牌：它唯一、不可伪造、随命令行进 JVM，比节点名前缀可靠。
     */
    internal fun launchTokenOf(process: Process): String? = launchTokens[process]

    /**
     * 移除某进程的启动令牌登记（进程收尾后调用，防 Gradle daemon 长期持有已退出进程的条目）。
     *
     * 防误杀的关键 invariant：令牌只在「本轮追踪还活着」期间有效；条目移除后，即便全量进程表
     * 扫到带该令牌的残留进程（理论上只剩本轮自己的孤儿），也不再被任何后续操作认领。
     */
    internal fun unregisterLaunchToken(process: Process) {
        launchTokens.remove(process)
    }

    /**
     * 后台启动一个服务端 / 代理进程。
     *
     * @param jar 要运行的 jar（由 [ServerJarProvisioner] 解析得到）。
     * @param runDirectory 运行目录（进程 cwd；不存在则创建）。
     * @param key 进程标识（作日志 `<key>.log` / pid `<key>.pid` 的 key，如后端 / 代理节点名）。
     * @param jvmArgs 追加的 JVM 参数（如 `-Xmx1G`；放在 `-jar` / `-cp` 之前）。
     * @param serverArgs 追加的程序参数（如 Paper 的 `--nogui`；放在 jar / 主类之后）。
     * @param environment 追加 / 覆盖的环境变量。
     * @param javaPath 指定 `java` 可执行路径（多版本服务端拉起 多版本 Java 选择）；null 时用当前 JVM（[javaExecutable]）。
     * @param logger 中文分级日志输出（默认 no-op；任务侧可传 `project.logger.lifecycle`）。
     * @param pty 是否把服务端放进**伪终端**启动（serve 的附加控制台用）：服务端因此拿到真终端，它自己的
     *   控制台（补全 / 历史 / 行编辑 / 颜色）会启用。**此时 stdout 不再重定向到文件**——返回的 [Process]
     *   的 `inputStream` 是服务端的**终端流**，由调用方消费（落盘 + 供 attach 桥接），否则管道会被写满；
     *   平台没有 PTY 分配器时抛 [IllegalStateException]（调用方应先经 [PseudoTerminal.isAvailable] 探测）。
     *   pid 文件记录的是**分配器进程**的 pid：杀掉它，服务端随 pty 关闭一并退出。
     * @return 已启动的 [Process]。
     */
    fun launch(
        jar: File,
        runDirectory: File,
        key: String,
        jvmArgs: List<String> = emptyList(),
        serverArgs: List<String> = emptyList(),
        environment: Map<String, String> = emptyMap(),
        javaPath: String? = null,
        logger: (String) -> Unit = {},
        pty: Boolean = false,
    ): Process {
        require(jar.isFile) { "要运行的 jar 不存在：${jar.absolutePath}。" }
        runDirectory.mkdirs()

        val logFile = File(runDirectory, "$key.log")
        val pidFile = provisionPidFile(runDirectory, key)
        // 清理上轮残留日志 / pid / classpath 启动器，避免读到旧运行的输出或误用旧依赖清单
        if (logFile.exists()) logFile.delete()
        if (pidFile.exists()) pidFile.delete()
        provisionClasspathFile(runDirectory, key).takeIf(File::exists)?.delete()

        // 注入本轮唯一的启动令牌到 JVM 命令行（-D 系统属性，放在 jar / 主类之前属 JVM 参数）：
        // 穿透包装层兜底认领真 JVM 时按它认回，同账号另一项目的同名后端没有这个令牌，不会被误杀。
        // 令牌写在命令行里（而非环境变量）：re-exec / PTY 形态的真 JVM 命令行继承它，且可在全量
        // 进程表的命令行视图中读到（环境变量读不到）。
        val launchToken = java.util.UUID.randomUUID().toString()
        val jvmArgsWithToken = jvmArgs + "-D$LAUNCH_TOKEN_PROPERTY=$launchToken"
        val bare = buildCommand(jar, runDirectory, key, jvmArgsWithToken, serverArgs, javaPath, logger)
        val process: Process
        if (pty) {
            logger("按 pty4j 启动（附加控制台）：优先使用 Windows ConPTY，服务端将拿到真终端")
            val processEnvironment = System.getenv().toMutableMap().apply { putAll(environment) }
            process = PseudoTerminal.start(
                command = bare,
                directory = runDirectory,
                environment = processEnvironment,
            )
        } else {
            val processBuilder = ProcessBuilder(bare)
            processBuilder.directory(runDirectory)
            // 先把 stderr 并入 stdout，再把 stdout 追加到日志文件——故进程 stdout + stderr 都落 <key>.log，
            // 子进程崩溃栈也不会丢（两者顺序不可颠倒：redirectErrorStream 使 redirectError 失效，须靠 stdout 落盘）。
            processBuilder.redirectErrorStream(true)
            processBuilder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
            processBuilder.environment().putAll(environment)
            process = processBuilder.start()
        }
        // pid 落盘失败则进程无法被按 pid 收尾——宁可立即强杀刚起的进程，也不留下无法收尾的孤儿（收尾红线）
        try {
            // 带身份写入（pid + 启动时刻）：收尾时据此核对，防陈旧 pid 文件命中被回收复用的 pid 而误杀
            top.wcpe.mc.testkit.contract.McTestkitPidFile.write(pidFile, process.pid())
        } catch (ex: Exception) {
            process.destroyForcibly()
            throw IllegalStateException("无法写入 pid 文件 ${pidFile.absolutePath}，已强制结束刚启动的进程以免残留。", ex)
        }
        // 登记启动令牌：穿透包装层的兜底认领只信它（见 launchTokenOf / ServerProcessTracker）
        registerLaunchToken(process, launchToken)
        logger("已启动进程：key=$key pid=${process.pid()} jar=${jar.name} log=${logFile.absolutePath}")
        return process
    }

    /**
     * 组装服务端启动命令。
     *
     * 自包含 jar 走 `java -jar`；thin jar（有 `Main-Class` 且运行目录下有注入运行库目录）改为
     * 经启动器 jar 传完整 classpath。选路结果写入 [logger]，便于排查“服务端为何没起来”。
     * jar 路径按相对运行目录给出（子进程 cwd 即运行目录），理由见 [launchArgument]。
     */
    internal fun buildCommand(
        jar: File,
        runDirectory: File,
        key: String,
        jvmArgs: List<String>,
        serverArgs: List<String>,
        javaPath: String?,
        logger: (String) -> Unit = {},
    ): List<String> {
        val executable = javaPath ?: javaExecutable()
        val mainClass = readMainClass(jar)
        val libraries = injectedLibraries(runDirectory)
        // 无入口类 / 无注入运行库时按自包含 jar 处理；paperclip 必须自己引导（见 PAPERCLIP_MAIN_CLASS_PREFIX）
        if (mainClass == null || mainClass.startsWith(PAPERCLIP_MAIN_CLASS_PREFIX) || libraries.isEmpty()) {
            logger("按自包含 jar 启动：key=$key 主类=${mainClass ?: "无"} 运行库=${libraries.size} 个")
            return buildList {
                add(executable)
                addAll(jvmArgs)
                add("-jar")
                // paperclip 必须用运行目录里的副本（见 paperclipLaunchArgument 里的真机记录）：
                // 它无法从 ~/.gradle/caches/... 这样的深层路径启动。
                add(
                    if (mainClass != null && mainClass.startsWith(PAPERCLIP_MAIN_CLASS_PREFIX)) {
                        paperclipLaunchArgument(runDirectory, jar, key)
                    } else {
                        launchArgument(runDirectory, jar)
                    },
                )
                addAll(serverArgs)
            }
        }

        val classpathJar = writeClasspathManifest(runDirectory, key, listOf(jar) + libraries)
        logger("按运行库 classpath 启动：key=$key 主类=$mainClass 运行库=${libraries.size} 个")
        return buildList {
            add(executable)
            addAll(jvmArgs)
            add("-cp")
            add(launchArgument(runDirectory, classpathJar))
            add(mainClass)
            addAll(serverArgs)
        }
    }

    /**
     * 收集注入运行库目录（[INJECTED_LIBRARY_DIR_NAME]）下的运行库 jar（thin jar 服务端把依赖拆到这里）。
     *
     * 只认该目录：`libraries/` 归 paperclip 自有（运行期下载 + 跨轮保留），扫它会把上一轮的库
     * 接进本轮 classpath 造成版本冲突。
     *
     * 按相对路径升序排序，保证多次运行与多机器之间的装载顺序稳定（出现同名类时不靠运气）。
     */
    private fun injectedLibraries(runDirectory: File): List<File> {
        val librariesDirectory = File(runDirectory, INJECTED_LIBRARY_DIR_NAME).takeIf(File::isDirectory) ?: return emptyList()
        return librariesDirectory.walkTopDown()
            .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
            .sortedBy { it.relativeTo(runDirectory).path.replace(File.separatorChar, '/') }
            .toList()
    }

    /**
     * 读取服务端 jar 的 `Main-Class`。
     *
     * 读不出清单（非 zip / 损坏 / 无清单项）时返回 null，交由 `java -jar` 原路径让子进程自己去报错——
     * 编排器不该因为读不出清单就拒绝启动一个原本能启动的 jar。
     */
    internal fun readMainClass(jar: File): String? = try {
        JarFile(jar).use { file ->
            file.manifest?.mainAttributes?.getValue(Attributes.Name.MAIN_CLASS)?.trim()?.takeIf { it.isNotEmpty() }
        }
    } catch (_: IOException) {
        null
    }

    /** 写入只含清单的 classpath 启动器，清单中的路径相对该文件所在运行目录解析。 */
    private fun writeClasspathManifest(runDirectory: File, key: String, entries: List<File>): File {
        val launcher = provisionClasspathFile(runDirectory, key)
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.CLASS_PATH] = entries.joinToString(" ") { entry ->
                classpathEntry(runDirectory, entry)
            }
        }
        JarOutputStream(launcher.outputStream(), manifest).use { /* 只需清单，classpath 由 JVM 解析 */ }
        return launcher
    }

    /**
     * 单个 `Class-Path` 条目：同盘文件用相对路径，缓存 jar 位于其它盘符时退回 file URL
     * （[java.net.URI.toASCIIString] 已把空格 / 中文按 UTF-8 百分号编码）。
     *
     * 清单的 `Class-Path` 以空格分隔且**没有转义机制**，路径含空格 / 中文时必须按 UTF-8 百分号编码，
     * 否则 JVM 会在空格处截断条目，表现为莫名的 `ClassNotFoundException`。
     */
    private fun classpathEntry(runDirectory: File, entry: File): String {
        val relative = relativeClasspath(runDirectory, entry)
        return if (relative == null) entry.toURI().toASCIIString() else percentEncode(relative)
    }

    /**
     * `-jar` / `-cp` 参数里的路径优先相对运行目录表达。
     *
     * Windows 下 Java 向子进程传参会把**非 ASCII 字符换成 `?`**（实测：子进程收到 `-Dprobe.prop=空格 中文`
     * 变成 `?? ??`，于是带中文的绝对 `-cp` / `-jar` 直接找不到 jar、报「找不到主类」）。而项目目录、用户
     * 目录带中文在国内是常态，故不能把绝对路径塞进命令行。
     *
     * 相对路径正好绕开这点：jar 与运行目录同源时（都在项目目录下）相对形式天然不含中文，而子进程的 cwd
     * 就是运行目录（见 [launch]），解析结果与绝对路径等价。跨盘符等无法相对化时退回绝对路径
     * （此时若路径含非 ASCII 字符，是平台限制，非本类可解）。
     */
    private fun launchArgument(runDirectory: File, target: File): String {
        val relative = relativeClasspath(runDirectory, target)?.replace('/', File.separatorChar)
            ?: return target.absolutePath
        // Windows 的 Java 17 启动器在消解 .. 前就可能拒绝超过 MAX_PATH 的路径。
        // 深层工作树的缓存和测试目录分属不同子树时，仅在短绝对路径无编码风险时改用它。
        if (isWindows && runDirectory.absolutePath.length + 1 + relative.length >= WINDOWS_PATH_LIMIT) {
            val absolute = target.absoluteFile.normalize().path
            if (absolute.length < WINDOWS_PATH_LIMIT && absolute.all { it.code < 128 }) return absolute
        }
        return relative
    }

    private const val WINDOWS_PATH_LIMIT = 260

    private fun paperclipLaunchArgument(runDirectory: File, jar: File, key: String): String {
        val staged = provisionStagedServerJar(runDirectory, key)
        // 默认后端已在计算运行库身份时形成私有启动包，直接启动同一份字节。
        if (jar == staged) return launchArgument(runDirectory, staged)
        // 持久目录及单独调用 provision 的场景仍沿用原有复制策略。
        val needsCopy = !staged.isFile ||
            staged.length() != jar.length() ||
            staged.lastModified() != jar.lastModified()
        if (needsCopy) {
            // 先写临时文件再原子改名：避免上一轮被强杀时留下半截 jar，下一轮接着用而启动失败。
            val tmp = File(runDirectory, "${staged.name}.tmp")
            jar.copyTo(tmp, overwrite = true)
            if (staged.exists() && !staged.delete()) {
                throw IllegalStateException("无法替换旧的 paperclip 启动 jar：${staged.absolutePath}")
            }
            if (!tmp.renameTo(staged)) {
                throw IllegalStateException("无法把 paperclip 启动 jar 就位：${tmp.absolutePath} → ${staged.absolutePath}")
            }
            // 保持原文件的修改时间，让下一次判断可靠命中“无需拷贝”。
            staged.setLastModified(jar.lastModified())
        }
        return launchArgument(runDirectory, staged)
    }

    /** 运行库相对运行目录的路径（`/` 分隔）；跨盘符等无法相对化时返回 null。 */
    private fun relativeClasspath(runDirectory: File, entry: File): String? = try {
        runDirectory.toPath().toAbsolutePath().normalize()
            .relativize(entry.toPath().toAbsolutePath().normalize())
            .toString()
            .replace(File.separatorChar, '/')
    } catch (_: IllegalArgumentException) {
        null
    }

    /** 按 UTF-8 百分号编码相对路径，保留 `/` 分隔符。 */
    private fun percentEncode(relativePath: String): String =
        URLEncoder.encode(relativePath, StandardCharsets.UTF_8.name())
            .replace("+", "%20")
            .replace("%2F", "/")
}
