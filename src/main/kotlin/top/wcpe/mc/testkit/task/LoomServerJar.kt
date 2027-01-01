package top.wcpe.mc.testkit.task

import top.wcpe.mc.testkit.dsl.BackendPlatform
import top.wcpe.mc.testkit.provision.PAPERCLIP_MAIN_CLASS_PREFIX
import top.wcpe.mc.testkit.provision.sha256
import top.wcpe.mc.testkit.topology.ResolvedBackend
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.jar.Attributes
import java.util.jar.JarFile

/** 只读复用 Loom 的原版服务端。文件名由版本推导，摘要由本次实际启动的 Paperclip 提供。 */
internal class LoomServerJar private constructor(
    private val source: File,
    val target: File,
    private val digest: String,
) {
    /** Loom 可在任意时刻刷新。校验私有副本，避免先校验源再复制的竞态。 */
    fun seed(): Boolean {
        val path = target.toPath()
        if (Files.exists(path, NOFOLLOW_LINKS)) return false
        return try {
            val tmp = Files.createTempFile(Files.createDirectories(path.parent), ".loom-", ".part")
            try {
                Files.copy(source.toPath(), tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING, NOFOLLOW_LINKS)
                if (!Files.isRegularFile(tmp, NOFOLLOW_LINKS) || tmp.toFile().sha256() != digest) return false
                Files.move(tmp, path)
                true
            } finally {
                Files.deleteIfExists(tmp)
            }
        } catch (_: IOException) {
            false
        }
    }

    /** 只在 Loom 仍持有完整且相同的原版包时省略这一个对象。源消失或运行副本被修改则正常回写。 */
    fun matches(): Boolean = try {
        Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS) && target.sha256() == digest &&
            Files.mismatch(source.toPath(), target.toPath()) == -1L
    } catch (_: IOException) {
        false
    }

    companion object {
        fun find(layout: RunLayout, backend: ResolvedBackend, launcher: File): LoomServerJar? {
            if (layout.isPersistentBackendRunDir(backend.name) || backend.platform == BackendPlatform.SPIGOT) return null
            val version = backend.version
            if (!version.matches(Regex("[0-9][a-zA-Z0-9._-]*"))) return null
            val source = layout.loomCacheRoot.resolve("$version/minecraft-server.jar")
            val target = layout.backendRunDir(backend.name).resolve("cache/mojang_$version.jar")
            if (!Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS) || Files.isSymbolicLink(target.parentFile.toPath())) return null
            return try {
                JarFile(launcher).use { jar ->
                    val main = jar.manifest?.mainAttributes?.getValue(Attributes.Name.MAIN_CLASS)
                    if (main?.startsWith(PAPERCLIP_MAIN_CLASS_PREFIX) != true) return null
                    val entry = jar.getJarEntry("META-INF/download-context") ?: return null
                    val bytes = jar.getInputStream(entry).use { it.readNBytes(4097) }
                    if (bytes.size > 4096) return null
                    val fields = bytes.decodeToString().trimEnd('\r', '\n').split('\t')
                    if (fields.size != 3 || fields[2] != target.name || !RuntimeObjectStore.DIGEST.matches(fields[0])) return null
                    LoomServerJar(source, target, fields[0])
                }
            } catch (_: IOException) {
                null
            }
        }
    }
}
