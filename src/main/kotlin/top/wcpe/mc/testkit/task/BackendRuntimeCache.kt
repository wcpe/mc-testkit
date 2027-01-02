package top.wcpe.mc.testkit.task

import top.wcpe.mc.testkit.provision.PAPERCLIP_MAIN_CLASS_PREFIX
import top.wcpe.mc.testkit.provision.ProvisionPlatform
import top.wcpe.mc.testkit.provision.ServerLauncher
import top.wcpe.mc.testkit.provision.copyWithDigest
import top.wcpe.mc.testkit.provision.provisionStagedServerJar
import top.wcpe.mc.testkit.provision.sha256
import top.wcpe.mc.testkit.topology.ResolvedBackend
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** 平台或坐标不同的后端，即使 MC 版本相同也不能相互覆盖运行库。 */
internal fun ResolvedBackend.runtimeIdentity(): String =
    listOf(platform.name, version, javaVersion, mavenServer).joinToString("\u0000")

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
    private val overrideDigest by lazy { overrideJar?.let { if (it.isFile) it.sha256() else it.absolutePath } }
    private val versionOverride = platform.versionEnv?.let(readEnv)
    private val declaration by lazy { declarationFor(overrideDigest) }
    private fun declarationFor(source: String?): String =
        listOf(
            run.absolutePath,
            backend.name,
            backend.runtimeIdentity(),
            versionOverride,
            source,
        ).joinToString("\u0000").runtimeDigest()

    private val marker = run.resolve(".mc-testkit-runtime")
    private val directory = layout.persistentBackendCacheDir(backend.name)
    private fun index(scope: String) = RuntimeIndex(directory.resolve("${layout.indexPrefix()}$scope.index"), scope)
    internal val manifest: File get() = index(declaration).file

    init {
        require(!layout.isPersistentBackendRunDir(backend.name))
        require(backend.name !in setOf("", ".", "..") && backend.name.none { it == '/' || it == '\\' || it == ':' }) {
            "非法后端缓存目录名：${backend.name}"
        }
    }

    /**
     * 默认目录的旧四棵树不能混入新一轮。正常回收后只有空目录；中断、旧版或人工修改留下的文件
     * 先在同一文件系统隔离，既不信任它们，也不把它们当作可丢弃的完整副本。
     */
    fun beginStaging() {
        require(!Files.isSymbolicLink(run.toPath()) && !Files.isSymbolicLink(directory.toPath()))
        Files.deleteIfExists(marker.toPath())
        val recovery = lazy { Files.createTempDirectory(layout.workRoot.toPath(), "interrupted-${backend.name}-") }
        for (name in RunLayout.PRESERVED_RUNTIME_CACHE_ENTRIES) {
            val old = run.resolve(name).toPath()
            if (!Files.exists(old, NOFOLLOW_LINKS)) continue
            val emptyTree = Files.walk(old).use { paths -> paths.allMatch { Files.isDirectory(it, NOFOLLOW_LINKS) } }
            if (emptyTree) {
                deleteCacheTree(old.toFile())
            } else {
                Files.move(old, recovery.value.resolve(name))
            }
        }
        // 只在隔离完成后标记。旧现场、移动中断或归属不明的目录不进入回收范围。
        if (recovery.isInitialized()) layout.markInterrupted(recovery.value.toFile())
        cleanRunDirPreservingRuntimeCaches(run)
        Files.createDirectories(run.toPath())
    }

    /** 无外部解析步骤的独立调用。任务入口分两步执行，以保持单独 prepare 不触发下载。 */
    fun prepare(): Int {
        beginStaging()
        return activate(declaration, null, null)
    }

    /** 将 Paperclip 的拷贝和内容识别合为一次读取，实际启动的文件就是本次绑定的副本。 */
    fun stageLauncher(source: File, java: String, logger: (String) -> Unit): File {
        if (ServerLauncher.readMainClass(source)?.startsWith(PAPERCLIP_MAIN_CLASS_PREFIX) != true) {
            prepareLaunch(source, java, logger)
            return source
        }
        val staged = provisionStagedServerJar(run, backend.name)
        val digest = atomicWrite(staged) { source.canonicalFile.copyWithDigest(it) }
        val owner = if (source == overrideJar) declarationFor(digest) else declaration
        restoreForLaunch(staged, java, digest, owner, logger)
        return staged
    }

    /** 此时模板、钩子和插件已就位，服务端构件也已解析。清单身份使用最终字节而非快照坐标。 */
    fun prepareLaunch(launcher: File, java: String, logger: (String) -> Unit = {}): Int {
        val jarHash = if (launcher == overrideJar) checkNotNull(overrideDigest) else launcher.sha256()
        return restoreForLaunch(launcher, java, jarHash, declaration, logger)
    }

    private fun restoreForLaunch(
        launcher: File,
        java: String,
        jarHash: String,
        owner: String,
        logger: (String) -> Unit,
    ): Int {
        val seedKey = backend.seedKey(jarHash, java)
        val inputs = sortedMapOf<String, String>()
        visitRuntimeFiles { path, file -> inputs[path] = file.sha256() }
        run.resolve("plugins").listFiles().orEmpty()
            .filter { it.extension == "jar" && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
            .forEach { inputs["plugins/${it.name}"] = it.sha256() }
        val snapshot = inputs.entries.joinToString("\n") { (path, hash) -> "$hash $path" }
        val scope = "$owner:$seedKey:$snapshot".runtimeDigest()
        val seed = RuntimeSeed.from(layout, backend, seedKey, launcher)
        return activate(scope, seed, seedKey.takeIf { seed != null }, jarHash, logger, owner)
    }

    private fun activate(
        scope: String,
        candidate: RuntimeSeed?,
        seedKey: String?,
        jarHash: String? = null,
        logger: (String) -> Unit = {},
        owner: String = declaration,
    ): Int = store.locked {
        val local = index(scope)
        val project = local.read()?.takeIf(::usable)
        if (project != null) {
            store.pin(local.file, project.values)
            store.touch(local.file)
        }
        val seed = if (project == null) candidate?.restore()?.takeIf(::usable) else null
        if (seed != null) store.touch(checkNotNull(candidate).index.file)
        val entries = project ?: seed.orEmpty()
        val copier = PrivateRuntimeCopy()
        var restored = 0
        // 当前模板和钩子的显式输入优先。上轮残留已隔离，遇目录冲突必须明确拒绝。
        for ((relative, hash) in entries) {
            val target = run.resolve(relative)
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) {
                require(Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS)) { "运行库路径类型冲突：$relative" }
            } else {
                copier.copy(store.blob(hash), target)
                restored++
            }
        }
        entries.values.toSet().forEach { store.touch(store.blob(it)) }
        // 只有完整恢复成功才允许收尾。无标记的中间态不能回写。
        atomicWrite(marker) { it.writeText(listOf(owner, scope, seedKey.orEmpty(), jarHash.orEmpty()).joinToString(":")) }
        val source = when {
            project != null -> "项目清单"
            seed != null -> "全局基础种子"
            else -> "冷启动"
        }
        logger("后端 ${backend.name} 运行库来源：$source，恢复 $restored 个文件")
        restored
    }

    private fun usable(entries: Map<String, String>): Boolean =
        entries.keys.all(::safePath) && entries.values.toSet().all(store::valid)

    private fun visitRuntimeFiles(block: (String, File) -> Unit) {
        for (name in RunLayout.PRESERVED_RUNTIME_CACHE_ENTRIES) {
            val directory = run.resolve(name)
            if (!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) continue
            require(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) { "运行库目录类型冲突：$name" }
            Files.walk(directory.toPath()).use { paths ->
                paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.forEach { path ->
                    val relative = path.toFile().relativeTo(run).invariantSeparatorsPath
                    if (safePath(relative)) block(relative, path.toFile())
                }
            }
        }
    }

    fun sync(release: Boolean): Set<String> = store.locked {
        if (Files.isSymbolicLink(run.toPath()) || Files.isSymbolicLink(directory.toPath()) ||
            !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS)
        ) {
            return@locked emptySet()
        }
        val fields = marker.readText().split(':')
        if (fields.size != 4 || fields.first() != declaration || !RuntimeObjectStore.DIGEST.matches(fields[1])) {
            return@locked emptySet()
        }
        val scope = fields[1]
        val staged = provisionStagedServerJar(run, backend.name)
        val seed = if (fields[2].isNotEmpty()) {
            if (!Files.isRegularFile(staged.toPath(), NOFOLLOW_LINKS)) return@locked emptySet()
            if (!RuntimeObjectStore.DIGEST.matches(fields[2]) || staged.sha256() != fields[3]) return@locked emptySet()
            RuntimeSeed.from(layout, backend, fields[2], staged) ?: return@locked emptySet()
        } else {
            null
        }
        val external = if (release) LoomServerJar.find(layout, backend, staged)?.takeIf { it.matches() } else null
        val files = sortedMapOf<String, File>()
        visitRuntimeFiles { path, file -> files[path] = file }
        val project = index(scope)
        val previous = project.read()
        // 旧清单中的路径突然消失时不能用短清单覆盖最后一份完整快照。
        if (previous != null && !files.keys.containsAll(previous.keys)) return@locked emptySet()
        if (seed != null && !seed.hasRequiredPaths(files.keys)) return@locked emptySet()
        val entries = files.filterValues { it != external?.target }.mapValues { store.publish(it.value) }
        if (seed != null && !seed.publish(entries)) return@locked emptySet()
        // 先登记新旧引用的并集，再发布清单、缩小引用。中断只会多保留，不会漏保护旧快照。
        store.pin(project.file, previous.orEmpty().values + entries.values)
        project.write(entries)
        if (previous != null && !entries.values.toSet().containsAll(previous.values)) {
            store.pin(project.file, entries.values)
        }
        if (release) {
            atomicWrite(marker) { it.writeText("stored:$scope") }
            Files.deleteIfExists(staged.toPath())
            if (external != null && external.matches()) Files.deleteIfExists(external.target.toPath())
            entries.forEach { (relative, hash) ->
                val file = run.resolve(relative).toPath()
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
internal fun RunLayout.indexPrefix() = "v1-${workRoot.absolutePath.runtimeDigest()}-"

internal fun RunLayout.indexes(): List<File> {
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
    val store = runtimeStore
    indexes.forEach {
        Files.delete(it.toPath())
        if (!Files.isSymbolicLink(store.references.toPath())) Files.deleteIfExists(store.reference(it).toPath())
    }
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
        val seeds = store.seedDirectory.listFiles().orEmpty().count { it.name.endsWith(".index") }
        "$totals，基础种子 $seeds 份。本项目 ${indexes.size} 份清单，${hashes.size} 次引用，${unique.size} 种内容，缺失 $missing 个对象"
    }
}
