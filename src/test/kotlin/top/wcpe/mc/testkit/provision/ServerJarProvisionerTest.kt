package top.wcpe.mc.testkit.provision

import org.junit.jupiter.api.DisplayName
import top.wcpe.mc.testkit.contract.McTestkitDefaults
import top.wcpe.mc.testkit.contract.McTestkitEnv
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [ServerJarProvisioner] 解析优先级单元测试（内置下载与运行 核心行为）。
 *
 * 重点验证："设了 `*_JAR` 环境变量 → 返回该覆盖路径且**全程不发网络**"，以及 `*_VERSION` 覆盖被采纳。
 * 用「会爆炸的下载核心」做替身：两 API 与下载函数一旦被调用即抛错——任何走到网络的路径都会
 * 让测试响亮失败，从而证明 `*_JAR` 分支零网络。环境变量经注入取值器（map）模拟，不读真实环境。
 */
class ServerJarProvisionerTest {

    /** 任何方法被调用都抛错的下载核心：用于证明"不该发网络的路径确实没发"。 */
    private fun explodingService(): JarProvisionService = JarProvisionService(
        cache = JarCache(File("build/should-not-be-used")),
        paperApi = PaperDownloadsApi(fetchText = { error("不应发网络：PaperMC fetchText 被调用") }),
        bungeeApi = BungeeCordJenkinsApi(fetchText = { error("不应发网络：Jenkins fetchText 被调用") }),
        download = { _, _, _, _ -> error("不应发网络：download 被调用") },
    )

    /** 一个真实存在的临时 jar 文件，供 `*_JAR` 覆盖指向。 */
    private fun tempJar(): File = File.createTempFile("override-", ".jar").apply { deleteOnExit() }

    @Test
    @DisplayName("设置 WATERFALL_JAR 时应返回覆盖路径且不访问网络")
    fun returnWaterfallOverrideWithoutNetwork() {
        val jar = tempJar()
        val provisioner = ServerJarProvisioner(
            service = explodingService(),
            readEnv = { name -> if (name == McTestkitEnv.WATERFALL_JAR) jar.absolutePath else null },
        )

        // 若误走下载，explodingService 会抛错；能正常返回即证明零网络
        val resolved = provisioner.resolve("waterfall")
        assertEquals(jar.absoluteFile, resolved.absoluteFile)
    }

    @Test
    @DisplayName("设置 VELOCITY_JAR 时应返回覆盖路径且不访问网络")
    fun returnVelocityOverrideWithoutNetwork() {
        val jar = tempJar()
        val provisioner = ServerJarProvisioner(
            service = explodingService(),
            readEnv = { name -> if (name == McTestkitEnv.VELOCITY_JAR) jar.absolutePath else null },
        )
        assertEquals(jar.absoluteFile, provisioner.resolve("velocity").absoluteFile)
    }

    @Test
    @DisplayName("设置 BUNGEECORD_JAR 时应返回覆盖路径且不访问网络")
    fun returnBungeeCordOverrideWithoutNetwork() {
        val jar = tempJar()
        val provisioner = ServerJarProvisioner(
            service = explodingService(),
            readEnv = { name -> if (name == McTestkitEnv.BUNGEECORD_JAR) jar.absolutePath else null },
        )
        assertEquals(jar.absoluteFile, provisioner.resolve("bungeecord").absoluteFile)
    }

    @Test
    @DisplayName("设置 PAPER_JAR 时应返回覆盖路径且不访问网络")
    fun returnPaperOverrideWithoutNetwork() {
        val jar = tempJar()
        val paperJarEnv = McTestkitEnv.PREFIX + "PAPER_JAR"
        val provisioner = ServerJarProvisioner(
            service = explodingService(),
            readEnv = { name -> if (name == paperJarEnv) jar.absolutePath else null },
        )
        assertEquals(jar.absoluteFile, provisioner.resolve("paper").absoluteFile)
    }

    @Test
    @DisplayName("JAR 覆盖指向不存在文件时应抛出中文错误")
    fun rejectMissingOverrideJarWithChineseError() {
        val provisioner = ServerJarProvisioner(
            service = explodingService(),
            readEnv = { name -> if (name == McTestkitEnv.WATERFALL_JAR) "/no/such/path/x.jar" else null },
        )
        val ex = assertFailsWith<IllegalStateException> { provisioner.resolve("waterfall") }
        assertTrue(ex.message!!.contains(McTestkitEnv.WATERFALL_JAR), "应点名是哪个环境变量：${ex.message}")
        assertTrue(ex.message!!.contains("不存在"), "应提示文件不存在：${ex.message}")
    }

    @Test
    @DisplayName("Spigot 应走受控公共构件供应路径")
    fun resolveSpigotThroughControlledPublicSource() {
        val requestedUrls = mutableListOf<String>()
        val provisioner = ServerJarProvisioner(
            service = JarProvisionService(
                cache = JarCache(File("build/spigot-provision-${System.nanoTime()}")),
                download = { url, destination, _, _ ->
                    requestedUrls += url
                    writeMinimalJar(destination)
                },
            ),
            readEnv = { null },
        )

        provisioner.resolve("spigot", requestedVersion = "1.20.1")

        assertEquals(listOf("https://download.getbukkit.org/spigot/spigot-1.20.1.jar"), requestedUrls)
    }

    @Test
    @DisplayName("解析真正未知的平台时应抛出中文错误")
    fun rejectUnknownPlatformWithChineseError() {
        val provisioner = ServerJarProvisioner(explodingService(), readEnv = { null })
        val ex = assertFailsWith<IllegalArgumentException> { provisioner.resolve("unknown-platform") }
        assertTrue(ex.message!!.contains("不支持的平台"), "应提示平台不支持：${ex.message}")
    }

    @Test
    @DisplayName("存在 VERSION 覆盖时应优先传给下载核心")
    fun preferEnvironmentVersionOverride() {
        // 用「记录入参的下载核心」断言版本透传：env *_VERSION > 请求版本
        val captured = CapturingService()
        val provisioner = ServerJarProvisioner(
            service = captured.asService(),
            readEnv = { name -> if (name == McTestkitEnv.VELOCITY_VERSION) "3.3.0" else null },
        )
        provisioner.resolve("velocity", requestedVersion = "1.0.0")
        assertEquals("3.3.0", captured.lastVersion)
    }

    @Test
    @DisplayName("缺少 VERSION 覆盖时应采用请求版本")
    fun useRequestedVersionWithoutEnvironmentOverride() {
        val captured = CapturingService()
        val provisioner = ServerJarProvisioner(captured.asService(), readEnv = { null })
        provisioner.resolve("paper", requestedVersion = "1.21.4")
        assertEquals("1.21.4", captured.lastVersion)
    }

    @Test
    @DisplayName("缺少版本覆盖与请求版本时应使用默认版本")
    fun useDefaultVersionWithoutOverrides() {
        val captured = CapturingService()
        val provisioner = ServerJarProvisioner(captured.asService(), readEnv = { null })
        provisioner.resolve("paper")
        assertEquals(McTestkitDefaults.MINECRAFT_VERSION, captured.lastVersion)
    }

    @Test
    @DisplayName("Velocity 未声明版本时应使用受控的最新 3.x 默认版本")
    fun useVelocityDefaultVersionWithoutOverrides() {
        val captured = CapturingService()
        val provisioner = ServerJarProvisioner(captured.asService(), readEnv = { null })

        provisioner.resolve("velocity")

        assertEquals(McTestkitDefaults.VELOCITY_VERSION, captured.lastVersion)
    }

    @Test
    @DisplayName("下发 Waterfall 请求版本时应截取主版本与次版本")
    fun truncateWaterfallRequestedVersion() {
        // 复现：Waterfall 在 PaperMC 仅按 major.minor 发布（如 1.20），传入后端完整版本 1.20.1
        // 会请求 .../projects/waterfall/versions/1.20.1 而 404。解析应把版本截到 1.20 再下发。
        val captured = CapturingService()
        val provisioner = ServerJarProvisioner(captured.asService(), readEnv = { null })
        provisioner.resolve("waterfall", requestedVersion = "1.20.1")
        assertEquals("1.20", captured.lastVersion)
    }

    @Test
    @DisplayName("Waterfall 请求版本变化时应按新版本截取主次版本")
    fun truncateUpdatedWaterfallRequestedVersion() {
        // 证明请求版本（= 编排传入的后端版本）确实透传并按平台粒度截断，而非固定到缺省。
        val captured = CapturingService()
        val provisioner = ServerJarProvisioner(captured.asService(), readEnv = { null })
        provisioner.resolve("waterfall", requestedVersion = "1.21.4")
        assertEquals("1.21", captured.lastVersion)
    }

    @Test
    @DisplayName("下发 Paper 请求版本时应保留补丁版本号")
    fun preservePaperRequestedPatchVersion() {
        // 反向守卫：major.minor 截断只对 Waterfall 生效，后端 Paper/Folia 仍按完整 MC 版本下发。
        val captured = CapturingService()
        val provisioner = ServerJarProvisioner(captured.asService(), readEnv = { null })
        provisioner.resolve("paper", requestedVersion = "1.20.1")
        assertEquals("1.20.1", captured.lastVersion)
    }

    /**
     * 记录下载核心收到的版本，且**全程不发网络**。
     *
     * 机制：PaperMC fetchText 返回一个合法的 latest 构建响应（含构建号 1），并从被请求的 URL
     * 反解出版本（URL 形如 `.../versions/<version>/builds/latest`）；同时预置该构建的缓存 jar，使
     * [JarProvisionService] 在"命中缓存"分支即返回、不触发 download。这样既验证版本透传，
     * 又走真实解析路径而非哨兵异常。每个实例用独立缓存根，避免用例间串扰。
     */
    private class CapturingService {
        var lastVersion: String? = null
        private val cacheRoot = File("build/capture-cache-${System.nanoTime()}")
        private val cache = JarCache(cacheRoot)

        fun asService(): JarProvisionService = JarProvisionService(
            cache = cache,
            paperApi = PaperDownloadsApi(fetchText = { url ->
                // URL 形如 .../projects/<project>/versions/<version>/builds/latest；project.id 即平台 id
                val version = url.substringAfter("/versions/").substringBefore("/builds")
                val project = url.substringAfter("/projects/").substringBefore("/versions/")
                lastVersion = version
                // 预置构建 1 的缓存 jar（按被请求平台 + 版本），使解析命中缓存、不下载
                cache.jarFile(ProvisionPlatform.fromId(project), version, 1).apply {
                    parentFile?.mkdirs()
                    writeText("dummy")
                }
                // 合法 latest 构建响应：最新构建 id 为 1
                """{"id":1,"channel":"STABLE"}"""
            }),
            bungeeApi = BungeeCordJenkinsApi(fetchText = { error("本用例不测 BungeeCord") }),
            download = { _, _, _, _ -> error("不应发网络：命中缓存路径不应下载") },
        )
    }

    /** 创建结构合法的最小 jar，确保供应路径测试不会触发真实网络下载。 */
    private fun writeMinimalJar(destination: File) {
        ZipOutputStream(destination.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            zip.write("Manifest-Version: 1.0\n".toByteArray())
            zip.closeEntry()
        }
    }

    // ── Maven 坐标来源（mavenServer）──

    /** 每个用例独立的缓存根，避免镜像跨用例串扰。 */
    private fun isolatedCache(): JarCache = JarCache(File("build/maven-provision-${System.nanoTime()}"))

    private fun provisionerWith(cache: JarCache, readEnv: (String) -> String? = { null }): ServerJarProvisioner {
        val service = JarProvisionService(
            cache = cache,
            paperApi = PaperDownloadsApi(fetchText = { error("不应发网络：maven 来源命中时不该触下载") }),
            bungeeApi = BungeeCordJenkinsApi(fetchText = { error("不应发网络：maven 来源命中时不该触下载") }),
            download = { _, _, _, _ -> error("不应发网络：maven 来源命中时不该下载") },
        )
        return ServerJarProvisioner(service, readEnv, cache)
    }

    /** 坐标 jar 解析出的「源文件」（模拟 Gradle 依赖缓存里的产物）。 */
    private fun coordinateSource(content: String): File =
        File.createTempFile("maven-source-", ".jar").apply {
            deleteOnExit()
            writeText(content)
        }

    /**
     * 记录被求值次数、且一旦求值即失败的 [MavenServerJarSource]。
     *
     * 用于证明「镜像命中 / `*_JAR` 覆盖」时**不会**去触碰坐标解析（真实实现里那会触发 Gradle 依赖解析）。
     */
    private class RecordingFailingSource(override val coordinate: String) : MavenServerJarSource {
        var resolveCalls = 0
            private set

        override fun file(): File {
            resolveCalls++
            error("不应求值坐标来源：命中镜像 / JAR 覆盖时应短路")
        }
    }

    @Test
    @DisplayName("未命中镜像时应把坐标来源镜像进缓存并返回镜像路径")
    fun mirrorCoordinateSourceIntoCacheOnMiss() {
        val cache = isolatedCache()
        val provisioner = provisionerWith(cache)
        val source = coordinateSource("server-jar-bytes")

        val resolved = provisioner.resolve(
            "paper",
            "1.12.2",
            FixedMavenServerJarSource("io.papermc.paper:paper:1.12.2", source),
        )

        val mirror = cache.mavenJarFile("io.papermc.paper:paper:1.12.2")
        assertEquals(mirror.absoluteFile, resolved.absoluteFile, "应返回镜像路径")
        assertTrue(mirror.isFile, "镜像应已落盘")
        assertEquals("server-jar-bytes", mirror.readText(), "镜像内容应与来源逐字节一致")
    }

    @Test
    @DisplayName("镜像已存在时应直接复用且不调用坐标解析")
    fun reuseExistingMirrorWithoutResolvingCoordinate() {
        val cache = isolatedCache()
        val provisioner = provisionerWith(cache)
        val mirror = cache.mavenJarFile("io.papermc.paper:paper:1.12.2").apply {
            parentFile?.mkdirs()
            writeText("already-mirrored")
        }
        // 来源被设计为「一旦求值即失败」：镜像命中若去碰它就会响亮暴露
        val explodingSource = RecordingFailingSource("io.papermc.paper:paper:1.12.2")

        val resolved = provisioner.resolve("paper", "1.12.2", explodingSource)

        assertEquals(mirror.absoluteFile, resolved.absoluteFile)
        assertEquals(0, explodingSource.resolveCalls, "镜像命中必须跳过坐标解析")
        assertEquals("already-mirrored", resolved.readText())
    }

    @Test
    @DisplayName("镜像命中后再次解析应与首次结果逐字节一致")
    fun mirrorReuseIsByteIdenticalToFirstResolution() {
        val cache = isolatedCache()
        val provisioner = provisionerWith(cache)
        val source = coordinateSource("stable-bytes")
        val coordinate = "io.papermc.paper:paper:1.12.2"

        val first = provisioner.resolve("paper", "1.12.2", FixedMavenServerJarSource(coordinate, source))
        val firstBytes = first.readBytes()
        val secondSource = RecordingFailingSource(coordinate)
        val second = provisioner.resolve("paper", "1.12.2", secondSource)

        assertEquals(first.absoluteFile, second.absoluteFile)
        assertEquals(0, secondSource.resolveCalls, "第二次应走镜像、不求值坐标")
        assertTrue(firstBytes.contentEquals(second.readBytes()), "重用镜像应与首次解析结果逐字节一致")
    }

    @Test
    @DisplayName("快照坐标已有镜像时仍应重新解析并刷新镜像")
    fun snapshotCoordinateRefreshesExistingMirror() {
        val cache = isolatedCache()
        val provisioner = provisionerWith(cache)
        val coordinate = "cn.allinmc:folia-paperclip:1.20.1-0.0.2-SNAPSHOT:mojmap"
        val mirror = cache.mavenJarFile(coordinate).apply {
            parentFile?.mkdirs()
            writeText("stale-snapshot")
        }
        val fresh = coordinateSource("fresh-snapshot")
        var resolveCalls = 0
        val source = object : MavenServerJarSource {
            override val coordinate: String = coordinate

            override fun file(): File {
                resolveCalls++
                return fresh
            }
        }

        val resolved = provisioner.resolve("folia", "1.20.1", source)

        assertEquals(mirror.absoluteFile, resolved.absoluteFile)
        assertEquals(1, resolveCalls, "快照坐标不得被既有镜像短路")
        assertEquals("fresh-snapshot", mirror.readText(), "镜像应被刷新为本次解析结果")
    }

    @Test
    @DisplayName("设置 JAR 覆盖时应优先于 Maven 坐标来源且不解析坐标")
    fun preferJarOverrideOverMavenServer() {
        val cache = isolatedCache()
        val overrideJar = tempJar()
        val envName = McTestkitEnv.PREFIX + "PAPER_JAR"
        val provisioner = provisionerWith(cache) { name -> if (name == envName) overrideJar.absolutePath else null }
        val explodingSource = RecordingFailingSource("io.papermc.paper:paper:1.12.2")

        val resolved = provisioner.resolve("paper", "1.12.2", explodingSource)

        assertEquals(overrideJar.absoluteFile, resolved.absoluteFile)
        assertEquals(0, explodingSource.resolveCalls, "JAR 覆盖应短路 Maven 来源")
    }

    @Test
    @DisplayName("坐标解析结果不存在时应抛出中文错误且不产生镜像")
    fun rejectMissingCoordinateSourceWithChineseError() {
        val cache = isolatedCache()
        val provisioner = provisionerWith(cache)
        val missing = File("build/does-not-exist-${System.nanoTime()}.jar")
        val coordinate = "io.papermc.paper:paper:1.12.2"

        val ex = assertFailsWith<IllegalStateException> {
            provisioner.resolve("paper", "1.12.2", FixedMavenServerJarSource(coordinate, missing))
        }

        assertTrue(coordinate in ex.message!!, "报错应点名坐标：${ex.message}")
        assertTrue("不存在" in ex.message!!, "应提示解析结果不存在：${ex.message}")
        assertTrue(!cache.mavenJarFile(coordinate).exists(), "失败不应留下镜像")
    }

    @Test
    @DisplayName("未声明坐标来源时应照常走内置下载路径")
    fun fallBackToBuiltInDownloadWithoutMavenServer() {
        val cache = isolatedCache()
        val requestedUrls = mutableListOf<String>()
        val provisioner = ServerJarProvisioner(
            service = JarProvisionService(
                cache = cache,
                download = { url, destination, _, _ ->
                    requestedUrls += url
                    writeMinimalJar(destination)
                },
            ),
            readEnv = { null },
            cache = cache,
        )

        provisioner.resolve("spigot", requestedVersion = "1.20.1")

        assertEquals(listOf("https://download.getbukkit.org/spigot/spigot-1.20.1.jar"), requestedUrls)
    }
}
