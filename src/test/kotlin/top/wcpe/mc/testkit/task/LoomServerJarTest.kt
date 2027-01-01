package top.wcpe.mc.testkit.task

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.testkit.dsl.BackendPlatform
import top.wcpe.mc.testkit.provision.provisionStagedServerJar
import top.wcpe.mc.testkit.provision.sha256
import top.wcpe.mc.testkit.topology.ResolvedBackend
import java.io.File
import java.nio.file.Files
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoomServerJarTest {
    @TempDir
    lateinit var tmp: File

    private val backend = ResolvedBackend("main", BackendPlatform.PAPER, "1.20.1", port = 25565)
    private val layout by lazy { RunLayout(tmp.resolve("build"), tmp.resolve("gradle"), tmp) }
    private val original by lazy {
        tmp.resolve("gradle/caches/fabric-loom/1.20.1/minecraft-server.jar").apply {
            parentFile.mkdirs()
            writeText("vanilla")
        }
    }

    private fun launcher(
        file: File = tmp.resolve("paper.jar"),
        name: String = "mojang_1.20.1.jar",
        main: String = "io.papermc.paperclip.Main",
    ): File {
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.MAIN_CLASS] = main
        }
        JarOutputStream(file.outputStream(), manifest).use {
            it.putNextEntry(JarEntry("META-INF/download-context"))
            it.write("${original.sha256()}\thttps://example.invalid/server.jar\t$name".toByteArray())
        }
        return file
    }

    @Test
    @DisplayName("Paper 与 Folia 只读复用原版服务端，停服后不再创建第二份对象")
    fun shareVanillaWithoutPersistingAnotherCopy() {
        for (platform in listOf(BackendPlatform.PAPER, BackendPlatform.FOLIA)) {
            val b = backend.copy(platform = platform)
            val cache = BackendRuntimeCache(layout, b)
            cache.prepare()
            val paper = launcher(provisionStagedServerJar(layout.backendRunDir(b.name), b.name))
            val candidate = assertNotNull(LoomServerJar.find(layout, b, paper))
            assertTrue(candidate.seed())
            assertEquals("vanilla", candidate.target.readText())
            assertFalse(Files.isSameFile(original.toPath(), candidate.target.toPath()))
            cache.sync(true)
            assertFalse(candidate.target.exists())
            assertFalse(cache.manifest.readText().contains(original.sha256()))
            assertFalse(layout.runtimeStore.blob(original.sha256()).exists())
            assertEquals("vanilla", original.readText())
        }
    }

    @Test
    @DisplayName("Loom 在复制前替换原版文件时拒绝错误内容，保留已有运行文件")
    fun handleRefreshAndKeepExistingFile() {
        val candidate = assertNotNull(LoomServerJar.find(layout, backend, launcher()))
        original.writeText("changed")
        assertFalse(candidate.seed())
        assertFalse(candidate.target.exists())
        assertTrue(candidate.target.parentFile.listFiles().orEmpty().isEmpty())
        original.writeText("vanilla")
        candidate.target.writeText("provided")
        assertFalse(candidate.seed())
        assertEquals("provided", candidate.target.readText())
        assertFalse(candidate.matches())
    }

    @Test
    @DisplayName("不同版本、非 Paperclip、持久运行目录和越界文件名均不参与复用")
    fun rejectUnrelatedInputs() {
        assertNull(LoomServerJar.find(layout, backend.copy(version = "1.21.1"), launcher()))
        assertNull(LoomServerJar.find(layout, backend, launcher(name = "../mojang_1.20.1.jar")))
        assertNull(LoomServerJar.find(layout, backend, launcher(main = "example.Main")))
        val custom = layout.withBackendRunDirOverrides(mapOf("main" to tmp.resolve("custom")))
        assertNull(LoomServerJar.find(custom, backend, launcher()))
    }

    @Test
    @DisplayName("停服前 Loom 源被移除时改为常规回写，仍可恢复")
    fun persistIfLoomDisappears() {
        val cache = BackendRuntimeCache(layout, backend)
        cache.prepare()
        val paper = launcher(provisionStagedServerJar(layout.backendRunDir(backend.name), backend.name))
        val candidate = assertNotNull(LoomServerJar.find(layout, backend, paper))
        assertTrue(candidate.seed())
        assertTrue(original.delete())
        cache.sync(true)
        assertEquals(1, cache.prepare())
        assertEquals("vanilla", candidate.target.readText())
    }
}
