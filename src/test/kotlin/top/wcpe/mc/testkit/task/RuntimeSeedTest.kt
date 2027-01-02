package top.wcpe.mc.testkit.task

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.testkit.contract.McTestkitEnv
import top.wcpe.mc.testkit.dsl.BackendPlatform
import top.wcpe.mc.testkit.provision.copyWithDigest
import top.wcpe.mc.testkit.provision.provisionStagedServerJar
import top.wcpe.mc.testkit.provision.sha256
import top.wcpe.mc.testkit.topology.ResolvedBackend
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class RuntimeSeedTest {
    @TempDir
    lateinit var tmp: File

    private val backend = ResolvedBackend("paper", BackendPlatform.PAPER, "1.20.1", port = 25565)
    private fun layout(id: String) = RunLayout(tmp.resolve("$id/build"), tmp.resolve("home"), tmp.resolve(id))
    private fun RunLayout.run() = backendRunDir(backend.name)
    private fun File.put(relative: String, value: String) = resolve(relative).apply {
        parentFile.mkdirs()
        writeText(value)
    }

    @Test
    fun repairInterruptedRunAndRejectShorterManifest() {
        val layout = layout("one")
        val cache = BackendRuntimeCache(layout, backend)
        cache.prepare()
        val a = layout.run().put("libraries/a.jar", "a")
        val b = layout.run().put("libraries/b.jar", "b")
        cache.sync(true)
        val index = cache.manifest.readText()
        a.writeText("leftover")
        b.mkdirs()
        cache.prepare()
        assertEquals("a", a.readText())
        assertEquals("b", b.readText())
        assertTrue(b.delete())
        assertTrue(cache.sync(true).isEmpty())
        assertEquals(index, cache.manifest.readText())
        assertTrue(a.isFile)
        cache.prepare()
        assertEquals("b", b.readText())
    }

    @Test
    fun pruneWithResidualSidecarIsCold() {
        val layout = layout("one")
        val cache = BackendRuntimeCache(layout, backend)
        cache.prepare()
        layout.run().put("libraries/a.jar", "a")
        val sidecar = layout.run().put("libraries/a.jar.sha1", "sha")
        cache.sync(true)
        sidecar.writeText("orphan")
        layout.runtimeStore.maintain(maxBytes = 0)
        assertEquals(0, cache.prepare())
        assertFalse(sidecar.exists())
    }

    private val java = File(System.getProperty("java.home"), "bin/java").absolutePath

    private fun launcher(
        id: String,
        lib: String = "base",
        path: String = "org/demo/base.jar",
        vanilla: Boolean = false,
    ): File {
        val meta = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.MAIN_CLASS] = "io.papermc.paperclip.Main"
        }
        val file = tmp.resolve("$id.jar")
        JarOutputStream(file.outputStream(), meta).use { stream ->
            stream.setComment("a")
            if (vanilla) {
                stream.putNextEntry(JarEntry("META-INF/download-context"))
                stream.write("${"original".runtimeDigest()}\thttps://example.invalid/server.jar\tmojang_1.20.1.jar".toByteArray())
                stream.closeEntry()
            }
            for ((group, name, data) in listOf(Triple("libraries", path, lib), Triple("versions", "1/server.jar", "server"))) {
                stream.putNextEntry(JarEntry("META-INF/$group.list"))
                stream.write("${data.runtimeDigest()}\t$id\t$name\n".toByteArray())
                stream.closeEntry()
            }
        }
        return file
    }

    private fun load(layout: RunLayout, jar: File, template: String? = null): Int {
        val cache = BackendRuntimeCache(layout, backend)
        cache.beginStaging()
        if (template != null) layout.run().put("cache/template", template)
        return cache.prepareLaunch(jar, java)
    }

    private fun publish(layout: RunLayout, jar: File, base: String = "base"): Set<String> {
        val run = layout.run()
        run.put("libraries/org/demo/base.jar", base)
        run.put("versions/1/server.jar", "server")
        run.put("libraries/private.jar", "not declared")
        run.put("cache/taboolib/group/binary/test.cache", "private")
        run.put("assets/plugin.dat", "private")
        jar.copyTo(provisionStagedServerJar(run, backend.name))
        return BackendRuntimeCache(layout, backend).sync(true)
    }

    @Test
    fun globalSeedOnlyTransfersLauncherVerifiedContent() {
        val first = layout("one")
        val second = layout("two")
        val jar = launcher("a")
        assertEquals(0, load(first, jar))
        assertTrue(publish(first, jar).isNotEmpty())
        assertEquals(2, load(second, jar))
        val lib = second.run().resolve("libraries/org/demo/base.jar")
        assertEquals("base", lib.readText())
        assertFalse(second.run().resolve("libraries/private.jar").exists())
        assertFalse(second.run().resolve("cache/taboolib").exists())
        assertFalse(second.run().resolve("assets/plugin.dat").exists())
        lib.writeText("changed by second")
        assertEquals(5, load(first, jar))
        assertEquals("base", first.run().resolve("libraries/org/demo/base.jar").readText())
        assertTrue(first.run().resolve("libraries/private.jar").exists())
    }

    @Test
    fun seedAndProjectAreSeparatedByActualJarAndTemplate() {
        val layout = layout("one")
        val jar = launcher("first")
        load(layout, jar, "one")
        publish(layout, jar)
        assertEquals(2, load(layout, jar, "two"))
        assertEquals("two", layout.run().resolve("cache/template").readText())
        assertFalse(layout.run().resolve("libraries/private.jar").exists())
        assertEquals(0, load(layout, launcher("replacement"), "one"))
        assertFalse(layout.run().resolve("libraries/org/demo/base.jar").exists())
    }

    @Test
    fun missingOrDamagedSeedIsColdAndPruneRetainsNoPartialSnapshot() {
        val first = layout("one")
        val jar = launcher("first")
        load(first, jar)
        publish(first, jar)
        val index = first.runtimeStore.seedDirectory.listFiles()!!.single()
        val original = index.readText()
        index.appendText("broken")
        assertEquals(0, load(layout("two"), jar))
        index.writeText(original)
        first.runtimeStore.blob("base".runtimeDigest()).writeText("corrupt")
        assertEquals(0, load(layout("three"), jar))
        assertFalse(layout("three").run().resolve("versions/1/server.jar").exists())
        first.runtimeStore.maintain(maxBytes = 0)
        assertEquals(0, load(layout("four"), jar))
    }

    @Test
    fun incompleteLaunchNeverPublishesOrReleases() {
        val one = layout("one")
        val jar = launcher("first")
        load(one, jar)
        assertTrue(publish(one, jar, "truncated").isEmpty())
        assertTrue(one.run().resolve("versions/1/server.jar").exists())
        assertEquals(0, load(layout("two"), jar))
        assertEquals(0, load(one, jar))
        val staged = BackendRuntimeCache(one, backend)
        staged.beginStaging()
        one.run().put("cache/lost", "partial")
        assertTrue(staged.sync(true).isEmpty())
    }

    @Test
    fun unsafeEntryAndIncompatiblePlatformsCannotShare() {
        val first = layout("one")
        val jar = launcher("first")
        load(first, jar)
        publish(first, jar)
        assertNotEquals(backend.seedKey(jar.sha256(), java), backend.copy(javaVersion = 8).seedKey(jar.sha256(), java))
        val folia = BackendRuntimeCache(layout("two"), backend.copy(platform = BackendPlatform.FOLIA))
        folia.beginStaging()
        assertEquals(0, folia.prepareLaunch(jar, java))
        assertEquals(null, RuntimeSeed.from(first, backend, jar.sha256(), launcher("bad", path = "../other.jar")))
    }

    @Test
    fun verifiedVanillaIsSeededWhenLoomIsAbsent() {
        val first = layout("source")
        val jar = launcher("verified", vanilla = true)
        load(first, jar)
        first.run().put("cache/mojang_1.20.1.jar", "original")
        first.run().put("cache/mojang_1.18.jar", "unrelated")
        publish(first, jar)
        val other = layout("fresh")
        assertEquals(3, load(other, jar))
        assertEquals("original", other.run().resolve("cache/mojang_1.20.1.jar").readText())
        assertFalse(other.run().resolve("cache/mojang_1.18.jar").exists())
    }

    @Test
    fun defaultBackendDoesNotInheritTemplateScans() {
        val layout = layout("default")
        val template = tmp.resolve("template")
        val binary = "cache/taboolib/group/binary/previous.cache"
        template.put(binary, "unrelated")
        template.put("libraries/offline.jar", "required")
        val cache = BackendRuntimeCache(layout, backend)
        stageBackendRuntime(
            layout.run(),
            backend,
            BackendRuntimeResources(template, emptyList()),
            cache,
        )
        assertFalse(layout.run().resolve(binary).exists())
        assertTrue(template.resolve(binary).isFile)
        assertTrue(layout.run().resolve("libraries/offline.jar").isFile)
        assertTrue(cache.sync(true).isEmpty())
    }

    @Test
    fun cleanUserHomeDoesNotReuseAnotherStoresIndex() {
        val jar = launcher("paper")
        val first = layout("one")
        load(first, jar)
        publish(first, jar)
        val second = RunLayout(tmp.resolve("two/build"), tmp.resolve("isolated"), tmp.resolve("two"))
        assertEquals(0, load(second, jar))
        assertFalse(second.run().resolve("versions/1/server.jar").exists())
    }

    @Test
    fun stagedBytesDetermineScopeEvenForSameSizeAndTime() {
        val layout = layout("stage")
        val original = launcher("a")
        val firstBytes = original.readBytes()
        val time = original.lastModified()
        fun staged(): File {
            val cache = BackendRuntimeCache(layout, backend) { if (it == McTestkitEnv.PAPER_JAR) original.path else null }
            cache.beginStaging()
            return cache.stageLauncher(original, java) {}
        }
        val first = staged()
        assertEquals(provisionStagedServerJar(layout.run(), backend.name), first)
        assertFalse(Files.isSameFile(first.toPath(), original.toPath()))
        assertEquals(original.sha256(), first.sha256())
        layout.run().put("libraries/org/demo/base.jar", "base")
        layout.run().put("versions/1/server.jar", "server")
        val cache = BackendRuntimeCache(layout, backend) { if (it == McTestkitEnv.PAPER_JAR) original.path else null }
        assertTrue(cache.sync(true).isNotEmpty())
        // 仅改变启动包内容，不改变长度与时间戳。
        val replacement = firstBytes.copyOf()
        // ZIP 末尾的注释不参与条目 CRC，改动后仍为有效启动包。
        replacement[replacement.lastIndex] = 'b'.code.toByte()
        original.writeBytes(replacement)
        assertTrue(original.setLastModified(time))
        assertEquals(firstBytes.size.toLong(), original.length())
        val second = staged()
        assertEquals(original.sha256(), second.sha256())
        assertFalse(layout.run().resolve("libraries/org/demo/base.jar").exists())
        original.writeBytes(firstBytes)
        staged()
        assertEquals("base", layout.run().resolve("libraries/org/demo/base.jar").readText())
    }

    @Test
    fun launcherCopyFailureLeavesNoPartialFileOrReadyMarker() {
        val layout = layout("failure")
        val cache = BackendRuntimeCache(layout, backend)
        cache.beginStaging()
        val target = provisionStagedServerJar(layout.run(), backend.name)
        val missing = tmp.resolve("missing.jar")
        assertFailsWith<IOException> { atomicWrite(target) { missing.copyWithDigest(it) } }
        assertFalse(target.exists())
        assertFalse(layout.run().listFiles().orEmpty().any { it.extension == "part" })
        assertTrue(cache.sync(true).isEmpty())
    }

    @Test
    fun nonPaperclipLaunchDoesNotStageExtraJar() {
        val layout = layout("thin")
        val cache = BackendRuntimeCache(layout, backend)
        cache.beginStaging()
        val jar = tmp.put("plain.jar", "ordinary")
        assertEquals(jar, cache.stageLauncher(jar, java) {})
        assertFalse(provisionStagedServerJar(layout.run(), backend.name).exists())
    }
}
