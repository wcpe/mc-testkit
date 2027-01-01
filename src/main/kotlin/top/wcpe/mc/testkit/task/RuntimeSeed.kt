package top.wcpe.mc.testkit.task

import top.wcpe.mc.testkit.dsl.BackendPlatform
import top.wcpe.mc.testkit.provision.PAPERCLIP_MAIN_CLASS_PREFIX
import top.wcpe.mc.testkit.provision.toHexString
import top.wcpe.mc.testkit.topology.ResolvedBackend
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.jar.Attributes
import java.util.jar.JarFile

internal fun String.runtimeDigest(): String = toHexString(MessageDigest.getInstance("SHA-256").digest(toByteArray()))

/** 共享种子不含工程名、端口或插件；未知 Java 安装仍按实际可执行文件隔离。 */
internal fun ResolvedBackend.seedKey(launcherHash: String, java: String): String {
    val executable = File(java).canonicalFile
    val release = executable.parentFile?.parentFile?.resolve("release")
    val javaId = release?.takeIf { it.isFile }?.useLines { lines ->
        lines.firstOrNull { it.startsWith("JAVA_VERSION=") }
    } ?: executable.absolutePath
    return listOf(
        "paperclip-v1",
        platform.name,
        version,
        javaVersion,
        javaId,
        System.getProperty("os.name"),
        System.getProperty("os.arch"),
        launcherHash,
    ).joinToString("\u0000").runtimeDigest()
}

/** 清单头绑定作用域和正文摘要，原子发布。调用方持有对象库事务锁。 */
internal class RuntimeIndex(val file: File, private val key: String) {
    fun read(): Map<String, String>? {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return null
        val text = file.readText()
        val body = text.substringAfter('\n', "")
        if (!text.endsWith('\n') || text.substringBefore('\n') != "$key ${body.runtimeDigest()}") return null
        val entries = linkedMapOf<String, String>()
        for (line in body.lineSequence().filter { it.isNotEmpty() }) {
            val hash = line.substringBefore(' ')
            val relative = line.substringAfter(' ', "")
            if (!RuntimeObjectStore.DIGEST.matches(hash) || relative.isEmpty() || entries.put(relative, hash) != null) return null
        }
        return entries
    }

    fun write(entries: Map<String, String>) {
        val body = entries.toSortedMap().entries.joinToString("") { (relative, hash) -> "$hash $relative\n" }
        val text = "$key ${body.runtimeDigest()}\n$body"
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.readText() != text) {
            atomicWrite(file) { it.writeText(text) }
        }
    }
}

/**
 * 对象仅按字节共享。跨工程恢复还必须重新对照本次启动包的声明，不能从一个已运行的服推断可信路径。
 * 只允许完整的 Paperclip 运行库及版本包。未由 Loom 提供的原版包须满足下载上下文校验。
 */
internal class RuntimeSeed private constructor(
    private val index: RuntimeIndex,
    private val expected: Map<String, String>,
    private val vanilla: Pair<String, String>?,
) {
    fun restore(): Map<String, String>? = index.read()?.takeIf { entries ->
        entries == expected || (vanilla != null && entries == expected + vanilla)
    }

    fun hasRequiredPaths(paths: Set<String>): Boolean = paths.containsAll(expected.keys)

    fun publish(entries: Map<String, String>): Boolean {
        if (expected.any { (path, hash) -> entries[path] != hash }) return false
        val original = vanilla?.takeIf { entries[it.first] == it.second }
        index.write(if (original == null) expected else expected + original)
        return true
    }

    companion object {
        fun from(layout: RunLayout, backend: ResolvedBackend, key: String, launcher: File): RuntimeSeed? {
            if (backend.platform == BackendPlatform.SPIGOT || !launcher.isFile) return null
            val root = layout.runtimeStore.seedDirectory
            if (Files.isSymbolicLink(root.toPath())) return null
            val entries = sortedMapOf<String, String>()
            val vanilla = try {
                JarFile(launcher).use { jar ->
                    val main = jar.manifest?.mainAttributes?.getValue(Attributes.Name.MAIN_CLASS)
                    if (main?.startsWith(PAPERCLIP_MAIN_CLASS_PREFIX) != true) return null
                    for (group in listOf("libraries", "versions")) {
                        val resource = jar.getJarEntry("META-INF/$group.list") ?: return null
                        if (resource.size !in 1L..MAX_LIST_BYTES) return null
                        val lines = jar.getInputStream(resource).bufferedReader().use { it.readLines() }
                        val before = entries.size
                        for (line in lines.filter { it.isNotBlank() }) {
                            val parts = line.split('\t')
                            if (parts.size != 3 || !RuntimeObjectStore.DIGEST.matches(parts[0])) return null
                            val path = parts[2]
                            if (!path.endsWith(".jar") || path.split('/').any { !SEGMENT.matches(it) || it == ".." || it == "." }) return null
                            if (entries.put("$group/$path", parts[0]) != null) return null
                        }
                        if (entries.size == before) return null
                    }
                    jar.vanillaEntry(backend.version)
                }
            } catch (_: IOException) {
                return null
            }
            return RuntimeSeed(RuntimeIndex(root.resolve("$key.index"), key), entries, vanilla)
        }

        private fun JarFile.vanillaEntry(version: String): Pair<String, String>? {
            if (!SEGMENT.matches(version)) return null
            val resource = getJarEntry("META-INF/download-context") ?: return null
            if (resource.size !in 1L..4096L) return null
            val fields = getInputStream(resource).bufferedReader().use { it.readText() }.trimEnd().split('\t')
            if (fields.size != 3 || !RuntimeObjectStore.DIGEST.matches(fields[0])) return null
            if (fields[2] != "mojang_$version.jar") return null
            return "cache/${fields[2]}" to fields[0]
        }

        private const val MAX_LIST_BYTES = 4L * 1024 * 1024
        private val SEGMENT = Regex("[a-zA-Z0-9._+-]+")
    }
}
