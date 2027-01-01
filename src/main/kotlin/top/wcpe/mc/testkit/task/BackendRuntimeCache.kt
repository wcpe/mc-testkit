package top.wcpe.mc.testkit.task

import top.wcpe.mc.testkit.provision.ProvisionPlatform
import top.wcpe.mc.testkit.provision.provisionStagedServerJar
import top.wcpe.mc.testkit.provision.sha256
import top.wcpe.mc.testkit.provision.toHexString
import top.wcpe.mc.testkit.topology.ResolvedBackend
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest

/** 平台或坐标不同的后端，即使 MC 版本相同也不能相互覆盖运行库。 */
internal fun ResolvedBackend.runtimeIdentity(): String =
    listOf(platform.name, version, javaVersion, mavenServer).joinToString("\u0000")

private fun String.digest(): String = toHexString(MessageDigest.getInstance("SHA-256").digest(toByteArray()))

/**
 * 每个默认运行目录有独立清单。标记防止配置切换后把旧运行目录回写到新版本，也防止二次同步
 * 把已经释放过运行副本的目录当成完整快照。非框架管理的持久运行目录不参与同步和释放。
 */
internal class BackendRuntimeCache(
    private val layout: RunLayout,
    private val backend: ResolvedBackend,
    readEnv: (String) -> String? = { null },
) {
    private val store = layout.runtimeStore
    private val run = layout.backendRunDir(backend.name)
    private val platform = ProvisionPlatform.fromId(backend.platform.name)
    private val overrideJar = readEnv(platform.jarEnv)?.takeIf { it.isNotBlank() }?.let(::File)
    private val scope = listOf(
        run.absolutePath,
        backend.name,
        backend.runtimeIdentity(),
        platform.versionEnv?.let(readEnv),
        overrideJar?.let { if (it.isFile) it.sha256() else it.absolutePath },
    ).joinToString("\u0000").digest()
    private val marker = run.resolve(".mc-testkit-runtime")
    internal val manifest = layout.persistentBackendCacheDir(backend.name).resolve("${layout.indexPrefix()}$scope.index")

    init {
        require(!layout.isPersistentBackendRunDir(backend.name))
        require(backend.name !in setOf("", ".", "..") && backend.name.none { it == '/' || it == '\\' || it == ':' }) {
            "非法后端缓存目录名：${backend.name}"
        }
    }

    fun prepare(): Int {
        require(!Files.isSymbolicLink(run.toPath()) && !Files.isSymbolicLink(manifest.parentFile.toPath()))
        val previous = if (Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS)) marker.readText() else null
        // 旧版目录没有可核验的版本信息。只重建默认运行目录，绝不把旧库归到新版本。
        if (previous != scope && previous != "stored:$scope") {
            RunLayout.PRESERVED_RUNTIME_CACHE_ENTRIES.forEach { deleteCacheTree(run.resolve(it)) }
        }
        cleanRunDirPreservingRuntimeCaches(run)
        Files.createDirectories(run.toPath())
        return store.locked {
            val restored = restore()
            atomicWrite(marker) { it.writeText(scope) }
            restored
        }
    }

    private fun restore(): Int {
        if (!Files.isRegularFile(manifest.toPath(), NOFOLLOW_LINKS)) return 0
        val text = manifest.readText()
        val body = text.substringAfter('\n', "")
        if (text.substringBefore('\n') != "$scope ${body.digest()}") return 0
        val entries = linkedMapOf<String, String>()
        for (line in body.lineSequence().filter { it.isNotEmpty() }) {
            val hash = line.substringBefore(' ')
            val relative = line.substringAfter(' ', "")
            if (!RuntimeObjectStore.DIGEST.matches(hash) || !safePath(relative) || entries.put(relative, hash) != null) return 0
        }
        // 回收、磁盘损坏或切换 GRADLE_USER_HOME 后按整份清单失效，不把半套库交给服务端。
        val hashes = entries.values.toSet()
        if (!hashes.all(store::valid)) return 0
        hashes.forEach { store.touch(store.blob(it)) }
        val copier = PrivateRuntimeCopy()
        var restored = 0
        for ((relative, hash) in entries) {
            val target = run.resolve(relative)
            if (!Files.exists(target.toPath(), NOFOLLOW_LINKS)) {
                copier.copy(store.blob(hash), target)
                restored++
            }
        }
        return restored
    }

    fun sync(release: Boolean): Set<String> = store.locked {
        if (Files.isSymbolicLink(run.toPath()) || Files.isSymbolicLink(manifest.parentFile.toPath()) ||
            !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.readText() != scope
        ) {
            return@locked emptySet()
        }
        val staged = provisionStagedServerJar(run, backend.name)
        val external = if (release) LoomServerJar.find(layout, backend, staged)?.takeIf { it.matches() } else null
        val entries = sortedMapOf<String, String>()
        for (name in RunLayout.PRESERVED_RUNTIME_CACHE_ENTRIES) {
            val directory = run.resolve(name)
            if (!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) continue
            Files.walk(directory.toPath()).use { paths ->
                paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.forEach { path ->
                    val relative = path.toFile().relativeTo(run).invariantSeparatorsPath
                    if (safePath(relative) && path.toFile() != external?.target) entries[relative] = store.publish(path.toFile())
                }
            }
        }
        val body = entries.entries.joinToString("") { (relative, hash) -> "$hash $relative\n" }
        val text = "$scope ${body.digest()}\n$body"
        if (!Files.isRegularFile(manifest.toPath(), NOFOLLOW_LINKS) || manifest.readText() != text) {
            atomicWrite(manifest) { it.writeText(text) }
        }
        if (release) {
            // 仅终态收尾且确认本构建已准备过目录时释放。手动同步、发布失败均保留原件。
            atomicWrite(marker) { it.writeText("stored:$scope") }
            // Paperclip 启动副本由框架生成，下次启动会重新从下载区或显式来源铺设。
            Files.deleteIfExists(staged.toPath())
            if (external != null && external.matches()) Files.deleteIfExists(external.target.toPath())
            entries.forEach { (relative, hash) ->
                val file = run.resolve(relative).toPath()
                // 配套的校验文件、描述文件与 JAR 同属一份快照，不能在对象淘汰后留下一半。
                if (Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.mismatch(file, store.blob(hash).toPath()) == -1L) {
                    Files.delete(file)
                }
            }
        }
        entries.keys.mapTo(linkedSetOf()) { it.substringBefore('/') }
    }

    private fun safePath(relative: String): Boolean {
        val parts = relative.split('/')
        if (parts.size < 2 || parts.first() !in RunLayout.PRESERVED_RUNTIME_CACHE_ENTRIES) return false
        var current = run
        for (part in parts) {
            if (part.isEmpty() || part == "." || part == ".." || part.any { it < ' ' || it == '\\' || it == ':' }) return false
            current = current.resolve(part)
            if (Files.isSymbolicLink(current.toPath())) return false
        }
        return true
    }
}

/** 不穿透符号链接，尤其是指向另一个工程或内存盘的历史 server-base。 */
internal fun deleteCacheTree(root: File) {
    if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) return
    Files.walk(root.toPath()).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}

/** 根工程下可以有多个同名后端。清理范围只覆盖本子项目写出的索引。 */
private fun RunLayout.indexPrefix() = "v1-${workRoot.absolutePath.digest()}-"

private fun RunLayout.indexes(): List<File> {
    val prefix = indexPrefix()
    return persistentServerBaseDir.listFiles().orEmpty()
        .filter { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
        .flatMap { dir ->
            dir.listFiles().orEmpty().filter {
                it.name.startsWith(prefix) && it.name.endsWith(".index") && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)
            }
        }
}

internal fun RunLayout.purgeRuntimeIndexes(): Int = runtimeStore.locked {
    val indexes = indexes()
    indexes.forEach { Files.delete(it.toPath()) }
    indexes.size
}

/** 只汇总本项目可见的清单，其他工作树可以随时移走，无法从本项目枚举全局引用。 */
internal fun RunLayout.runtimeCacheInfo(): String {
    val store = runtimeStore
    val totals = store.maintain()
    return store.locked {
        val indexes = indexes()
        val hashes = indexes.flatMap { file ->
            file.useLines { lines -> lines.drop(1).map { it.substringBefore(' ') }.filter(RuntimeObjectStore.DIGEST::matches).toList() }
        }
        val unique = hashes.toSet()
        val missing = unique.count { !Files.isRegularFile(store.blob(it).toPath(), NOFOLLOW_LINKS) }
        "$totals。本项目 ${indexes.size} 份清单，${hashes.size} 次引用，${unique.size} 种内容，缺失 $missing 个对象"
    }
}
