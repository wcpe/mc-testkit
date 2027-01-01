package top.wcpe.mc.testkit.task

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.testkit.contract.McTestkitEnv
import top.wcpe.mc.testkit.dsl.BackendPlatform
import top.wcpe.mc.testkit.provision.sha256
import top.wcpe.mc.testkit.topology.ResolvedBackend
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class BackendRuntimeCacheTest {
    @TempDir
    lateinit var tmp: File

    private val paper = ResolvedBackend("main", BackendPlatform.PAPER, "1.20.1", port = 25565)

    private fun layout(name: String) = RunLayout(tmp.resolve("$name/build"), tmp.resolve("home"), tmp.resolve(name))

    private fun RunLayout.write(path: String, data: String) = backendRunDir(paper.name).resolve(path).apply {
        parentFile.mkdirs()
        writeText(data)
    }

    private fun objects() = tmp.resolve("home/caches/mc-testkit-runtime/v1/objects").walk().filter { it.isFile }.toList()

    @Test
    @DisplayName("多个工程并发写入相同内容只生成一个对象，恢复后原地改写不影响其它工程")
    fun parallelProjectsHavePrivateCopies() {
        val barrier = CyclicBarrier(6)
        val executor = Executors.newFixedThreadPool(6)
        try {
            val tasks = (0..5).map { i ->
                executor.submit {
                    val layout = layout("project-$i")
                    val cache = BackendRuntimeCache(layout, paper.copy(version = "1.20.$i"))
                    cache.prepare()
                    val jar = layout.write("libraries/a $i.jar", "same")
                    layout.write("versions/server.jar", "node-$i")
                    barrier.await(30, TimeUnit.SECONDS)
                    cache.sync(release = true)
                    assertFalse(jar.exists())
                    assertEquals(2, cache.prepare())
                    assertEquals("node-$i", layout.backendRunDir("main").resolve("versions/server.jar").readText())
                    assertEquals("same", jar.readText())
                    assertFalse(Files.isSameFile(layout.runtimeStore.blob(jar.sha256()).toPath(), jar.toPath()))
                    barrier.await(30, TimeUnit.SECONDS)
                    if (i == 0) jar.writeText("edit")
                    barrier.await(30, TimeUnit.SECONDS)
                    if (i != 0) assertEquals("same", jar.readText())
                }
            }
            tasks.forEach { it.get(90, TimeUnit.SECONDS) }
            assertEquals(7, objects().size)
            assertEquals(1, objects().count { it.readText() == "same" })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    @DisplayName("同名后端切换版本、平台及坐标时隔离旧文件，切回可恢复完整清单")
    fun isolateAndReturnToVersion() {
        val layout = layout("consumer")
        val variants = listOf(
            paper,
            paper.copy(version = "1.21.1"),
            paper.copy(platform = BackendPlatform.FOLIA),
            paper.copy(mavenServer = "local:paper:1.0"),
        ).map { BackendRuntimeCache(layout, it) }
        variants.forEachIndexed { i, cache ->
            assertEquals(0, cache.prepare())
            assertFalse(layout.backendRunDir("main").resolve("libraries/test.jar").exists())
            layout.write("libraries/test.jar", "content-$i")
            layout.write("assets/index", "asset-$i")
            cache.sync(release = false)
        }
        assertTrue(variants.first().sync(release = true).isEmpty())
        variants.forEachIndexed { i, cache ->
            assertEquals(2, cache.prepare())
            assertEquals("content-$i", layout.backendRunDir("main").resolve("libraries/test.jar").readText())
            assertEquals("asset-$i", layout.backendRunDir("main").resolve("assets/index").readText())
        }
    }

    @Test
    @DisplayName("相同大小和时间戳的不同内容必须区分，未变化的对象和清单不重写")
    fun changedBytesAndStableManifest() {
        val layout = layout("consumer")
        val cache = BackendRuntimeCache(layout, paper)
        cache.prepare()
        val jar = layout.write("libraries/测试 file.jar", "1234")
        val time = jar.lastModified()
        cache.sync(false)
        val first = cache.manifest.readText()
        assertTrue(cache.manifest.setLastModified(1000000000L))
        val mtime = cache.manifest.lastModified()
        cache.sync(false)
        assertEquals(mtime, cache.manifest.lastModified())
        jar.writeText("5678")
        jar.setLastModified(time)
        cache.sync(true)
        assertNotEquals(first, cache.manifest.readText())
        assertEquals(2, objects().size)
        assertTrue(cache.sync(true).isEmpty())
        cache.prepare()
        assertEquals("5678", jar.readText())
    }

    @Test
    @DisplayName("淘汰共享对象后冷启动不遗留缺少依赖的校验文件")
    fun evictedSnapshotDoesNotLeaveOrphanedMetadata() {
        val layout = layout("consumer")
        val cache = BackendRuntimeCache(layout, paper)
        cache.prepare()
        val jar = layout.write("libraries/example/lib.jar", "dependency")
        val sidecar = layout.write("libraries/example/lib.jar.sha1", "checksum")
        val other = layout.write("plugins/example/data.txt", "private")
        cache.sync(release = false)
        assertTrue(sidecar.isFile)
        cache.sync(release = true)
        assertEquals("private", other.readText())
        assertEquals(2, cache.prepare())
        assertEquals("checksum", sidecar.readText())
        cache.sync(release = true)
        layout.runtimeStore.maintain(maxBytes = 0)
        assertEquals(0, cache.prepare())
        assertFalse(jar.exists())
        assertFalse(sidecar.exists())
    }

    @Test
    @DisplayName("损坏对象导致整份清单冷启动，重新同步修复，清理项目不删除全局对象")
    fun corruptBlobRepairAndPrune() {
        val layout = layout("consumer")
        val cache = BackendRuntimeCache(layout, paper)
        cache.prepare()
        val a = layout.write("libraries/ok.jar", "one")
        val b = layout.write("cache/other.cache", "two")
        val hash = b.sha256()
        cache.sync(true)
        layout.runtimeStore.blob(hash).writeText("bad")
        assertEquals(0, cache.prepare())
        assertFalse(a.exists())
        assertFalse(b.exists())
        layout.write("libraries/ok.jar", "one")
        layout.write("cache/other.cache", "two")
        cache.sync(true)
        assertEquals("two", layout.runtimeStore.blob(hash).readText())
        assertEquals(2, cache.prepare())
        assertEquals("two", b.readText())
        layout.runtimeStore.maintain(maxBytes = 3)
        assertEquals(1, objects().size)
        assertEquals("one", a.readText())
        assertEquals("two", b.readText())
        cache.sync(true)
        assertEquals(1, layout.purgeRuntimeIndexes())
        assertEquals(2, objects().size)
        layout.runtimeStore.maintain(maxAgeDays = 0)
        assertTrue(objects().isEmpty())
    }

    @Test
    @DisplayName("同一根工程的子项目使用相同后端名称时仍分开，旧版无版本清单不自动引入")
    fun siblingProjectsAndLegacyCache() {
        val first = layout("one")
        val second = RunLayout(tmp.resolve("two/build"), tmp.resolve("home"), tmp.resolve("one"))
        val old = first.persistentBackendCacheDir("main").resolve("libraries/old.jar")
        old.parentFile.mkdirs()
        old.writeText("legacy")
        val caches = listOf(first, second).map { BackendRuntimeCache(it, paper) }
        listOf(first, second).forEachIndexed { i, layout ->
            assertEquals(0, caches[i].prepare())
            assertFalse(layout.backendRunDir("main").resolve("libraries/old.jar").exists())
            layout.write("cache/test.jar", "v$i")
            caches[i].sync(true)
        }
        caches.forEachIndexed { i, cache ->
            assertEquals(1, cache.prepare())
            assertEquals("v$i", listOf(first, second)[i].backendRunDir("main").resolve("cache/test.jar").readText())
        }
        assertEquals(1, first.purgeRuntimeIndexes())
        assertFalse(caches.first().manifest.exists())
        assertTrue(caches.last().manifest.exists())
        assertEquals("legacy", old.readText())
    }

    @Test
    @DisplayName("覆盖服务端换包及环境版本切换时不会沿用原清单")
    fun distinguishOverrides() {
        val layout = layout("consumer")
        val server = tmp.resolve("server.jar").apply { writeText("aaa") }
        fun overridden() = BackendRuntimeCache(layout, paper) { if (it == McTestkitEnv.PAPER_JAR) server.path else null }
        val first = overridden()
        first.prepare()
        val jar = layout.write("libraries/lib.jar", "first-only")
        first.sync(true)
        server.writeText("bbb")
        assertEquals(0, overridden().prepare())
        assertFalse(jar.exists())
        val version = BackendRuntimeCache(layout, paper) { if (it == McTestkitEnv.MINECRAFT_VERSION) "1.20.6" else null }
        assertNotEquals(BackendRuntimeCache(layout, paper).manifest, version.manifest)
        server.writeText("aaa")
        assertEquals(1, overridden().prepare())
        assertEquals("first-only", jar.readText())
    }

    @Test
    @DisplayName("清单损坏或对象缺失时不恢复半套文件，手动同步保留运行副本")
    fun rejectIncompleteSnapshots() {
        val layout = layout("consumer")
        val cache = BackendRuntimeCache(layout, paper)
        cache.prepare()
        val jar = layout.write("libraries/a.jar", "a")
        layout.write("cache/b.jar", "b")
        cache.sync(false)
        assertTrue(jar.exists())
        val index = cache.manifest.readText()
        layout.workRoot.deleteRecursively()
        cache.manifest.appendText("garbage")
        assertEquals(0, cache.prepare())
        assertFalse(jar.exists())
        cache.manifest.writeText(index)
        assertTrue(objects().single { it.readText() == "b" }.delete())
        assertEquals(0, cache.prepare())
        assertFalse(jar.exists())
        assertTrue("缺失 1 个对象" in layout.runtimeCacheInfo())
    }

    @Test
    @DisplayName("集群预热只补原版包，不传递插件库也不覆盖目标缓存")
    fun peerWarmupIsNarrow() {
        val first = layout("first")
        val second = layout("second")
        first.write("libraries/injected.jar", "private")
        first.write("cache/mojang_1.20.1.jar", "old")
        val cached = second.write("cache/mojang_1.20.1.jar", "new")
        copyRuntimeCaches(first.backendRunDir("main"), second.backendRunDir("main"))
        assertEquals("new", cached.readText())
        assertFalse(second.backendRunDir("main").resolve("libraries/injected.jar").exists())
    }
}
