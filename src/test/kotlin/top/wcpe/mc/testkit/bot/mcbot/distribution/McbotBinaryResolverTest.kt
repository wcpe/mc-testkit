package top.wcpe.mc.testkit.bot.mcbot.distribution

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.testkit.provision.sha256
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class McbotBinaryResolverTest {
    @TempDir
    lateinit var dir: File

    private val cache get() = dir.resolve("共享 缓存")
    private val version = "v0.35.0"
    private val revision = "a".repeat(40)
    private val files = listOf(
        "mcbot-linux-amd64",
        "mcbot-linux-arm64",
        "mcbot-windows-amd64.exe",
        "mcbot-darwin-amd64",
        "mcbot-darwin-arm64",
    )
    private val platform = McbotPlatform.current()
    private val report = """
        {
          "version":"$version","build":"release","moduleVersion":"$version",
          "revision":"$revision","modified":false,"mcprotoVersion":"v0.14.0","mcprotoReplaced":false,
          "goos":"${platform.goos}","goarch":"${platform.goarch}",
          "ipc":{"version":"v1","transport":"stdio-json"}
        }
    """.trimIndent()

    @Test
    @DisplayName("各 JVM 平台别名映射到五个发行文件，未知组合明确拒绝")
    fun mapsSupportedPlatforms() {
        val inputs = listOf(
            "Linux" to "amd64",
            "Linux" to "aarch64",
            "Windows 11" to "x86_64",
            "Mac OS X" to "x64",
            "Darwin" to "arm64",
        )
        assertEquals(files, inputs.map { (os, arch) -> McbotPlatform.detect(os, arch).file })
        for ((os, arch) in listOf("Windows 11" to "arm64", "Linux" to "x86", "FreeBSD" to "amd64")) {
            assertFailsWith<IllegalArgumentException> { McbotPlatform.detect(os, arch) }
        }
    }

    @Test
    @DisplayName("拒绝浮动版本、缺失前缀与含路径的版本，离线未命中不创建缓存")
    fun rejectsUnpinnedVersionsAndOfflineMisses() {
        for (invalid in listOf("latest", "0.35.0", "../v0.35.0", "v01.2.3", "v0.35.0-dev")) {
            assertFailsWith<IllegalArgumentException> { McbotBinaryResolver.resolve(invalid, null, cache, false) }
        }
        val failure = assertFailsWith<IllegalStateException> { McbotBinaryResolver.resolve(version, null, cache, true) }
        assertTrue(failure.message.orEmpty().contains("离线"))
        assertFalse(cache.exists())
    }

    @Test
    @DisplayName("本地覆盖支持空格路径，不访问缓存，错误路径或实际版本不符绝不回退")
    fun prefersLocalBinaryWithoutFallback() {
        val binary = localBinary()
        val resolver = McbotDistribution(download = { _, _, _ -> throw AssertionError("不能下载") }, probe = {
            assertEquals(binary, it)
            report
        })
        assertEquals(binary, resolver.resolve(version, binary, cache, true))
        assertFailsWith<IllegalArgumentException> { resolver.resolve(version, dir, cache, false) }
        assertFailsWith<IllegalStateException> { resolver.resolve("v0.33.0", binary, cache, false) }
        assertFalse(cache.exists())
    }

    @Test
    @DisplayName("精确版本的模块构建只可显式指定，不能用来冒充 GitHub 发行版")
    fun allowsModuleOnlyAsExplicitOverride() {
        val module = report.replace("release", "module").replace(revision, "unknown").replace("\"modified\":false", "\"modified\":null")
        val resolver = from(fixture(version)) { module }
        val binary = localBinary()
        assertEquals(binary, resolver.resolve(version, binary, cache, true))
        assertFailsWith<IllegalStateException> { resolver.resolve(version, null, cache, false) }
        assertFalse(cache.walk().any { it.name == platform.file })
    }

    @Test
    @DisplayName("拒绝开发版、错误目标平台、错误模块版本与不兼容的普通 IPC")
    fun rejectsIncompatibleReports() {
        val binary = localBinary()
        for (invalid in listOf(
            report.replace("release", "development"),
            report.replace(platform.goarch, "invalid"),
            report.replace("\"moduleVersion\":\"$version\"", "\"moduleVersion\":\"v0.1.0\""),
            report.replace("stdio-json", "grpc"),
            report.replace("v1", "v2"),
            report.replace("\"modified\":false", "\"modified\":true"),
            "{}",
        )) {
            assertFailsWith<IllegalStateException> {
                McbotDistribution(probe = { invalid }).resolve(version, binary, cache, true)
            }
        }
    }

    @Test
    @DisplayName("版本错误和下载异常不回显路径、子进程输出或重定向参数")
    fun keepsUntrustedDiagnosticOutOfFailures() {
        val binary = localBinary()
        val marker = "private-example"
        val resolver = McbotDistribution(
            probe = { report.replace(version, marker) },
            download = { _, _, _ -> error(marker) },
        )
        for (local in listOf(binary, null)) {
            val failure = assertFailsWith<IllegalStateException> { resolver.resolve(version, local, cache, false) }
            assertFalse(marker in failure.stackTraceToString())
            assertFalse(binary.absolutePath in failure.stackTraceToString())
        }
    }

    @Test
    @DisplayName("冷缓存只下载本平台和两份元数据，离线与在线命中均复核内容，版本各自独立")
    fun resolvesOnlyVerifiedVersionedAssets() {
        val requests = mutableListOf<String>()
        for (tag in listOf(version, "v0.33.0")) {
            val source = fixture(tag)
            val resolver = McbotDistribution(download = { url, target, _ ->
                requests.add(url)
                source.resolve(target.name).copyTo(target)
            }, probe = { report.replace(version, tag) })
            val binary = resolver.resolve(tag, null, cache, false)
            assertEquals(source.resolve(platform.file).readText(), binary.readText())
            assertTrue(binary.canExecute())
            assertEquals(binary, resolver.resolve(tag, null, cache, true))
            assertEquals(binary, resolver.resolve(tag, null, cache, false))
            assertTrue(binary.relativeTo(cache).path.contains(tag))
            assertEquals(
                setOf("manifest.json", "checksums.txt", platform.file).map { "https://github.com/wcpe/mcbot/releases/download/$tag/$it" }.toSet(),
                requests.toSet(),
            )
            assertEquals(3, requests.size)
            requests.clear()
        }
        assertEquals(version, from(fixture(version)).resolve(version, null, cache, true).readText())
    }

    @Test
    @DisplayName("只读缓存热命中不创建锁或临时文件，本地覆盖失败也不回退到缓存")
    fun supportsReadOnlyCacheAndRejectsFallback() {
        val cached = from(fixture(version)).resolve(version, null, cache, false)
        val files = cached.parentFile.listFiles()!!.toList()
        val explicit = localBinary()
        val resolver = McbotDistribution(download = { _, _, _ -> throw AssertionError("不应联网") }, probe = {
            if (it == explicit) report.replace(version, "v0.1.0") else report
        })
        try {
            files.forEach { check(it.setReadOnly()) }
            assertEquals(cached, resolver.resolve(version, null, cache, true))
            assertEquals(cached, resolver.resolve(version, null, cache, false))
            assertFailsWith<IllegalStateException> { resolver.resolve(version, explicit, cache, false) }
            assertEquals(files.toSet(), cached.parentFile.listFiles()!!.toSet())
        } finally {
            files.forEach { check(it.setWritable(true)) }
        }
    }

    @Test
    @DisplayName("热缓存摘要正确但程序自报版本错误时，在线和离线均拒绝且不重新下载")
    fun rejectsMismatchedCachedVersionWithoutFallback() {
        val cached = from(fixture(version)).resolve(version, null, cache, false)
        val resolver = McbotDistribution(
            download = { _, _, _ -> throw AssertionError("版本探测失败后不能静默下载") },
            probe = {
                assertEquals(cached, it, "应只探测当前版本的缓存程序")
                report.replace(version, "v0.34.0")
            },
        )
        for (offline in listOf(true, false)) {
            val failure = assertFailsWith<IllegalStateException>("错误版本必须拒绝") {
                resolver.resolve(version, null, cache, offline)
            }
            assertTrue("缓存 $version" in failure.message.orEmpty(), "应指出出错的缓存版本")
        }
        assertEquals(version, cached.readText(), "探测失败不得替换缓存")
    }

    @Test
    @DisplayName("离线拒绝损坏缓存且不探测不联网，在线恢复后重新校验")
    fun repairsOnlyOnline() {
        var probes = 0
        val resolver = from(fixture(version)) {
            probes++
            report
        }
        val binary = resolver.resolve(version, null, cache, false)
        binary.writeText("x".repeat(binary.length().toInt()))
        assertFailsWith<IllegalStateException> { resolver.resolve(version, null, cache, true) }
        assertEquals(1, probes)
        assertEquals(version, resolver.resolve(version, null, cache, false).readText())
        binary.parentFile.resolve("checksums.txt").delete()
        assertFailsWith<IllegalStateException> { resolver.resolve(version, null, cache, true) }
        assertEquals(2, probes)
    }

    @Test
    @DisplayName("下载中断、长度或摘要错误、清单与校验文件不一致时不执行也不交付")
    fun rejectsIncompleteOrCorruptDownloads() {
        val source = fixture(version)
        val mutations = listOf<(File) -> Unit>(
            { it.resolve(platform.file).appendText("x") },
            { it.resolve(platform.file).writeText("0".repeat(version.length)) },
            { it.resolve("manifest.json").appendText(" ") },
            { it.resolve("checksums.txt").writeText("") },
            { it.resolve(platform.file).delete() },
        )
        var probes = 0
        for (mutate in mutations) {
            mutate(source)
            assertFailsWith<IllegalStateException> {
                from(source) {
                    probes++
                    report
                }.resolve(version, null, cache, false)
            }
            assertFalse(cache.walk().any { it.name == platform.file })
            fixture(version)
        }
        assertEquals(0, probes)
    }

    @Test
    @DisplayName("即使重新计算清单摘要也拒绝缺项、错平台、错版本及伪造文件名")
    fun rejectsInvalidManifest() {
        for (invalid in listOf(
            { raw: String -> raw.replace("\"schemaVersion\":1", "\"schemaVersion\":2") },
            { raw: String -> raw.replace(version, "v0.1.0") },
            { raw: String -> raw.replace("\"goVersion\":\"go1.26.2\"", "\"goVersion\":null") },
            { raw: String -> raw.replace("\"linux\"", "\"invalid\"") },
            { raw: String -> raw.replace(files.last(), "../invalid") },
            { raw: String -> raw.substringBeforeLast(",{") + "]}" },
        )) {
            val source = fixture(version, invalid)
            val resolver = McbotDistribution(
                download = { _, target, _ ->
                    assertTrue(target.name in setOf(MANIFEST, CHECKSUMS), "清单异常时不应下载程序")
                    source.resolve(target.name).copyTo(target)
                },
                probe = { throw AssertionError("清单异常时不应探测程序") },
            )
            assertFailsWith<IllegalStateException>("错误清单必须拒绝") { resolver.resolve(version, null, cache, false) }
            assertFalse(cache.walk().any { it.name == platform.file }, "清单异常时不应交付程序")
        }
    }

    @Test
    @DisplayName("实际修订号不匹配时不发布已通过摘要校验的程序")
    fun refusesUnexpectedRevisionBeforePublishing() {
        val resolver = from(fixture(version)) { report.replace(revision, "b".repeat(40)) }
        assertFailsWith<IllegalStateException> { resolver.resolve(version, null, cache, false) }
        assertFalse(cache.walk().any { it.name == platform.file })
    }

    @Test
    @DisplayName("版本探测期间任务被取消时保留中断状态并清理暂存文件")
    fun preservesCancellationBeforePublication() {
        val resolver = from(fixture(version)) {
            Thread.currentThread().interrupt()
            report
        }
        try {
            assertFailsWith<IllegalStateException> { resolver.resolve(version, null, cache, false) }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertFalse(cache.walk().any { it.isFile })
    }

    @Test
    @DisplayName("两个请求并发解析时半成品对离线读者不可见，最终均返回同一份完整缓存")
    fun publishesAtomically() {
        val source = fixture(version)
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val resolver = McbotDistribution(download = { _, target, _ ->
            if (target.name == platform.file) {
                target.writeText("半成品")
                started.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
            }
            source.resolve(target.name).copyTo(target, overwrite = true)
        }, probe = { report })
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<File> { resolver.resolve(version, null, cache, false) }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            assertFailsWith<IllegalStateException> { resolver.resolve(version, null, cache, true) }
            val second = pool.submit<File> { resolver.resolve(version, null, cache, false) }
            resume.countDown()
            val file = first.get(10, TimeUnit.SECONDS)
            assertEquals(file, second.get(10, TimeUnit.SECONDS))
            assertEquals(version, file.readText())
            assertEquals(1, cache.walk().count { it.name == platform.file })
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }

    private fun localBinary(): File = dir.resolve("local bot").apply {
        writeText("本地替身")
        check(setExecutable(true))
    }

    private fun from(source: File, probe: (File) -> String = { report }) = McbotDistribution(
        download = { _, target, _ ->
            val input = source.resolve(target.name)
            if (!input.exists()) {
                target.writeText("中断")
                throw IOException("模拟下载中断")
            }
            input.copyTo(target)
        },
        probe = probe,
    )

    private fun fixture(tag: String, transform: (String) -> String = { it }): File {
        val source = dir.resolve("source").apply { mkdirs() }
        val assets = files.joinToString(",") { file ->
            val binary = source.resolve(file).apply { writeText(tag) }
            val (_, os, arch) = file.removeSuffix(".exe").split('-')
            val npmOS = if (os == "windows") "win32" else os
            val cpu = if (arch == "amd64") "x64" else arch
            """{"goos":"$os","goarch":"$arch","npmOS":"$npmOS","npmCPU":"$cpu","file":"$file","size":${binary.length()},"sha256":"${binary.sha256()}","dependencies":[{"path":"github.com/wcpe/mcproto","version":"v0.14.0"}]}"""
        }
        source.resolve("manifest.json").writeText(
            transform("""{"schemaVersion":1,"version":"$tag","revision":"$revision","goVersion":"go1.26.2","mcprotoVersion":"v0.14.0","assets":[$assets]}"""),
        )
        source.resolve("checksums.txt").writeText(
            (files + "manifest.json").joinToString("") { "${source.resolve(it).sha256()}  $it\n" },
        )
        return source
    }
}
