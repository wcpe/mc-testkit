package top.wcpe.mc.testkit.task

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.testkit.dsl.BackendPlatform
import top.wcpe.mc.testkit.provision.sha256
import top.wcpe.mc.testkit.topology.ResolvedBackend
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RuntimeRetentionTest {
    @TempDir
    lateinit var tmp: File
    private val backend = ResolvedBackend("main", BackendPlatform.PAPER, "1.20.1", port = 25565)
    private val policies = mapOf(
        "cacheMaxMiB" to "0",
        "indexMaxAgeDays" to "0",
        "seedMaxAgeDays" to "0",
        "reportMaxAgeDays" to "0",
        "failureMaxAgeDays" to "0",
        "temporaryMaxAgeDays" to "0",
    )

    private fun layout(project: String = "one") = RunLayout(tmp.resolve("$project/build"), tmp.resolve("home"), tmp.resolve(project))

    private fun RunLayout.maintain(options: Map<String, String> = policies, apply: Boolean = true): String {
        val rows = mutableListOf<String>()
        maintainRetention(RetentionPolicy(options::get), apply, rows::add)
        return rows.joinToString("\n")
    }

    private fun RunLayout.publish(text: String = "abc"): File {
        val cache = BackendRuntimeCache(this, backend)
        cache.prepare()
        val jar = backendRunDir("main").resolve("libraries/some.jar")
        jar.parentFile.mkdirs()
        jar.writeText(text)
        val blob = runtimeStore.blob(jar.sha256())
        assertEquals(setOf("libraries"), cache.sync(true))
        return blob
    }

    @Test
    @DisplayName("预览不新增缓存文件，正式回收需要显式非负策略")
    fun previewOnly() {
        val layout = layout()
        assertContains(layout.maintain(apply = false), "预计回收 0 字节")
        assertTrue(tmp.listFiles()!!.isEmpty())
        assertFailsWith<IllegalArgumentException> { layout.maintain(emptyMap()) }
        assertFailsWith<IllegalArgumentException> { layout.maintain(mapOf("cacheMaxMiB" to "-1")) }
        assertFailsWith<IllegalArgumentException> { layout.maintain(mapOf("autoPrune" to "true")) }
        assertFalse(RetentionPolicy { null }.automatic)
        val file = layout.publish()
        val before = tmp.walk().filter { it.isFile }.associateWith { it.lastModified() to it.sha256() }
        val rows = layout.maintain(apply = false)
        assertContains(rows, "预计回收=3")
        assertContains(rows, "最后使用=")
        assertEquals(before, tmp.walk().filter { it.isFile }.associateWith { it.lastModified() to it.sha256() })
        assertEquals("abc", file.readText())
    }

    @Test
    @DisplayName("两个工程和共享种子引用相同对象，最后一份清单退出后才释放，重复执行不重复计量")
    fun worktreesAndSeeds() {
        val first = layout()
        val second = layout("two")
        val file = first.publish()
        assertEquals(file, second.publish())
        val key = "test".runtimeDigest()
        val seed = RuntimeIndex(first.runtimeStore.seedDirectory.resolve("$key.index"), key)
        seed.write(mapOf("libraries/lib.jar" to file.name))
        val localOnly = policies - "seedMaxAgeDays"
        assertContains(first.maintain(localOnly), "仍有引用")
        assertTrue(first.indexes().isEmpty())
        assertEquals(1, second.indexes().size)
        val restored = BackendRuntimeCache(second, backend)
        assertEquals(1, restored.prepare())
        assertEquals("abc", second.backendRunDir("main").resolve("libraries/some.jar").readText())
        assertContains(second.maintain(localOnly), "仍有引用")
        assertTrue(file.exists())
        assertContains(first.maintain(), "预计回收=3")
        assertFalse(file.exists())
        assertFalse(seed.file.exists())
        assertContains(first.maintain(), "本次完成回收 0 字节")
        assertEquals(0, restored.prepare())
    }

    @Test
    @DisplayName("实例活动、上次收尾未知及台账不明时保留现场")
    fun active() {
        val layout = layout()
        val file = layout.publish()
        val state = layout.resultsDir.resolve(RunOutputState.FILE_NAME)
        state.parentFile.mkdirs()
        for (content in listOf("invalid", RunOutputState.running("active", null), RunOutputState.closed("id", 2, null, null))) {
            state.writeText(content)
            assertContains(layout.maintain(), "保留全部")
            assertTrue(file.isFile)
            assertEquals(1, layout.indexes().size)
        }
        state.writeText(RunOutputState.closed("id", 0, null, emptyList()))
        layout.maintain()
        assertFalse(file.exists())
    }

    @Test
    @DisplayName("读者持有事务锁时同 JVM 的维护必须等待，完成后重新检查引用")
    fun lock() {
        val l = layout()
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = l.runtimeStore
        try {
            val writing = executor.submit {
                store.locked {
                    val blob = store.publish(tmp.resolve("in").apply { writeText("abc") })
                    start.countDown()
                    assertTrue(release.await(15, TimeUnit.SECONDS))
                    store.pin(tmp.resolve("v1-${"0".repeat(64)}-${"1".repeat(64)}.index"), listOf(blob))
                }
            }
            assertTrue(start.await(10, TimeUnit.SECONDS))
            val waiting = executor.submit<String> { l.maintain() }
            Thread.sleep(150)
            assertFalse(waiting.isDone)
            release.countDown()
            writing.get(20, TimeUnit.SECONDS)
            assertContains(waiting.get(20, TimeUnit.SECONDS), "仍有引用")
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    @DisplayName("回收时先移除清单，进程中断后本项目重试可释放残留引用")
    fun restart() {
        val l = layout()
        val file = l.publish()
        l.indexes().single().delete()
        assertContains(layout("other").maintain(), "仍有引用")
        assertTrue(file.isFile)
        l.maintain()
        assertFalse(file.exists())
        assertContains(l.maintain(), "本次完成回收 0 字节")
    }

    @Test
    @DisplayName("写清单耗尽空间时原子保留旧版与原件，不接管任意临时目录")
    fun diskFullAndTemps() {
        val l = layout()
        val blob = l.publish()
        val index = l.indexes().single()
        val old = index.sha256()
        assertFailsWith<IOException> {
            atomicWrite(index) {
                it.writeText("partial")
                if (File("/dev/full").exists()) File("/dev/full").outputStream().use { sink -> sink.write(1) }
                throw IOException("模拟磁盘空间不足")
            }
        }
        assertEquals(old, index.sha256())
        assertEquals(1, index.parentFile.listFiles()!!.size)
        val temp = blob.parentFile.resolve(".mct-987654321.part").apply { writeText("incomplete") }
        val other = blob.parentFile.resolve("unowned.part").apply { writeText("unrelated") }
        val user = tmp.resolve("one/.tmp/.mct-987654321.part").apply {
            parentFile.mkdirs()
            writeText("proof")
        }
        assertContains(l.maintain(mapOf("temporaryMaxAgeDays" to "0")), "本次完成回收 10 字节")
        assertFalse(temp.exists())
        assertTrue(other.exists() && user.exists() && blob.exists())
        assertEquals(1, BackendRuntimeCache(l, backend).prepare())
    }

    @Test
    @DisplayName("成功记录按最近次数保留，失败、手动标记、非托管文件及当前结果独立保留")
    fun evidence() {
        val l = layout()
        val history = l.workRoot.resolve("history")
        val current = l.resultsDir.resolve("test.properties")
        current.parentFile.mkdirs()
        fun save(status: String, time: Long): File {
            val old = history.listFiles().orEmpty().toSet()
            current.writeText("status=$status\nmessage=$time")
            l.archiveResult("test")
            return (history.listFiles()!!.toSet() - old).single().also { assertTrue(it.setLastModified(time)) }
        }
        val stale = save("PASS", 1_000L)
        val fresh = save("PASS", 2_000L)
        val pin = save("PASS", 1_500L)
        pin.resolveSibling("${pin.name}.keep").createNewFile()
        val failed = save("FAIL", 3_000L)
        l.resultsDir.resolve("other.properties").writeText("status=PASS")
        l.archiveResult("other")
        val extra = history.resolve("unknown.properties").apply { writeText("user") }
        l.maintain(policies - "failureMaxAgeDays")
        assertFalse(stale.exists())
        assertTrue(listOf(fresh, pin, failed, extra, current).all { it.exists() })
        l.maintain()
        assertFalse(failed.exists())
        assertEquals(3, history.listFiles()!!.count { it.name.startsWith("pass-") && it.extension == "properties" })
        assertTrue(listOf(fresh, pin, extra, current).all { it.exists() })
    }

    @Test
    @DisplayName("中断隔离目录只回收有本工程标记的目录，缺标记、额外资料和持久路径均保留")
    fun interrupted() {
        val l = layout()
        val run = l.backendRunDir("main")
        run.resolve("cache/wip").apply {
            parentFile.mkdirs()
            writeText("temporary")
        }
        BackendRuntimeCache(l, backend).beginStaging()
        val managed = l.workRoot.listFiles()!!.single { it.name.startsWith("interrupted-") }
        val old = l.workRoot.resolve("interrupted-old").apply { mkdir() }
        val user = managed.resolve("notes").apply { writeText("keep") }
        assertContains(l.maintain(), "额外资料")
        assertTrue(user.exists())
        user.delete()
        val persistent = l.withBackendRunDirOverrides(mapOf("mine" to managed))
        assertFailsWith<IllegalArgumentException> { persistent.maintain() }
        assertTrue(managed.exists())
        l.maintain()
        assertFalse(managed.exists())
        assertTrue(old.exists())
    }

    @Test
    @DisplayName("旧版对象、手工钉住的对象、损坏的引用与摘要不符的文件不得删除")
    fun protectedObjects() {
        val l = layout()
        val file = l.publish()
        val store = l.runtimeStore
        val legacy = store.blob("ab".runtimeDigest()).apply {
            parentFile.mkdirs()
            writeText("ab")
        }
        val damaged = store.blob("wrong".runtimeDigest()).apply {
            parentFile.mkdirs()
            writeText("abc")
        }
        val corrupt = store.reference(l.indexes().single())
        corrupt.writeText("bad")
        val status = l.maintain()
        assertContains(status, "唯一内容 2 种、5 字节")
        assertContains(status, "引用不明")
        assertTrue(file.isFile)
        corrupt.delete()
        val keep = file.resolveSibling("${file.name}.keep")
        keep.createNewFile()
        assertContains(l.maintain(), "手工保留")
        keep.delete()
        assertContains(l.maintain(), "旧版对象")
        assertTrue(legacy.isFile && damaged.isFile)
        assertFalse(file.exists())
    }

    @Test
    @DisplayName("维护拒绝穿透符号链接以及用户主目录的链接父目录")
    fun symlink() {
        if (File.separatorChar != '/') return
        val l = layout()
        val file = l.publish()
        val other = layout("two")
        val index = l.indexes().single()
        other.persistentServerBaseDir.parentFile.mkdirs()
        Files.createSymbolicLink(other.persistentServerBaseDir.toPath(), l.persistentServerBaseDir.toPath())
        assertFailsWith<IllegalArgumentException> { other.maintain() }
        val objectRoot = l.runtimeStore.root.resolve("objects")
        val original = objectRoot.resolveSibling("objects-test")
        Files.move(objectRoot.toPath(), original.toPath())
        Files.createSymbolicLink(objectRoot.toPath(), original.toPath())
        assertFailsWith<IllegalArgumentException> { l.maintain() }
        assertTrue(file.exists() && index.exists())
    }
}
