package top.wcpe.mc.testkit.task

import top.wcpe.mc.testkit.bot.ProcessLedger
import top.wcpe.mc.testkit.contract.McTestkitResultFile
import top.wcpe.mc.testkit.provision.sha256
import top.wcpe.mc.testkit.verify.ResultReader
import java.io.File
import java.io.Serializable
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.util.concurrent.TimeUnit

/** 不指定的类别永远保留。所有天数都相对同一次盘点的开始时间计算。 */
internal class RetentionPolicy(property: (String) -> String?) : Serializable {
    private val values = listOf(
        "cacheMaxAgeDays",
        "cacheMaxMiB",
        "indexMaxAgeDays",
        "seedMaxAgeDays",
        "temporaryMaxAgeDays",
        "reportMaxAgeDays",
        "failureMaxAgeDays",
        "keepRecentSuccesses",
    ).associateWith { key ->
        property(key)?.let { value ->
            requireNotNull(value.toLongOrNull()?.takeIf { it >= 0 }) { "mcTestkit.$key 必须为非负整数" }
        }
    }

    val byteLimit = values["cacheMaxMiB"]?.let { Math.multiplyExact(it, 1024L * 1024) }
    val recent = Math.toIntExact(values["keepRecentSuccesses"] ?: 1)
    val archive = property("archiveResults")?.toBooleanStrict() ?: false
    val automatic = property("autoPrune")?.toBooleanStrict() ?: false

    init {
        require(!automatic || enabled()) { "自动回收至少需要指定一个保留天数或容量" }
    }

    fun enabled() = values.any { (k, v) -> k != "keepRecentSuccesses" && v != null }

    fun expired(category: String, lastUsed: Long, now: Long): Boolean {
        val days = values["${category}MaxAgeDays"] ?: return false
        return lastUsed in 1..now && now - lastUsed >= TimeUnit.DAYS.toMillis(days)
    }
}

private const val RECOVERY_MARKER = ".mc-testkit-interrupted"
private val TEMP = Regex("""\.mct-[0-9]+\.part""")
private val HISTORY = Regex("""(pass|fail)-([0-9a-f]{16})-[0-9a-f]{32}-([0-9a-f]{64})\.properties""")
private val REFERENCE = Regex("""v1-[0-9a-f]{64}-[0-9a-f]{64}\.ref""")

private fun File.regular() = Files.isRegularFile(toPath(), NOFOLLOW_LINKS)
private fun File.present() = Files.exists(toPath(), NOFOLLOW_LINKS)
private fun File.pinned() = resolveSibling("$name.keep").present()
private fun File.requireLocal() {
    require(generateSequence(absoluteFile) { it.parentFile }.none { Files.isSymbolicLink(it.toPath()) }) {
        "拒绝维护包含符号链接的目录：$name"
    }
}

private fun File.children(): List<File> {
    requireLocal()
    if (Files.notExists(toPath(), NOFOLLOW_LINKS)) return emptyList()
    return Files.newDirectoryStream(toPath()).use { paths -> paths.map { it.toFile() } }
}

internal fun RunLayout.markInterrupted(directory: File) {
    val marker = directory.resolve(RECOVERY_MARKER)
    atomicWrite(marker) { it.writeText(indexPrefix() + directory.name) }
}

internal val File.runGuard: File get() = parentFile.resolve("retention.lock")

/** 仅对即将由框架替换的本场景结果按需留档。复制出错即中止，不可删掉尚未保存的原件。 */
internal fun RunLayout.archiveResult(scenario: String) {
    val current = resultsDir.resolve(McTestkitResultFile.fileName(scenario))
    if (!current.regular()) return
    current.requireLocal()
    require(current.parentFile == resultsDir)
    val history = workRoot.resolve("history")
    history.requireLocal()
    require(!overlapsPersistent(history))
    val status = try {
        if (ResultReader.readLenient(resultsDir, scenario).isPass) "pass" else "fail"
    } catch (_: IllegalArgumentException) {
        "fail"
    }
    val hash = current.sha256()
    val owner = scenario.runtimeDigest().take(16)
    val id = "${System.currentTimeMillis()}:${System.nanoTime()}".runtimeDigest().take(32)
    atomicWrite(history.resolve("$status-$owner-$id-$hash.properties")) { tmp ->
        Files.copy(current.toPath(), tmp.toPath(), REPLACE_EXISTING, NOFOLLOW_LINKS)
        check(tmp.regular() && tmp.sha256() == hash) { "归档过程中场景结果发生变化" }
    }
}

/** 读者和发布者共用事务锁。运行状态登记与维护共用入口锁，禁止在盘点和删除之间接手实例。 */
internal fun RunLayout.maintainRetention(policy: RetentionPolicy, apply: Boolean, log: (String) -> Unit) {
    require(!apply || policy.enabled()) { "回收至少需要指定一个保留天数或容量" }
    val store = runtimeStore
    for (dir in listOf(store.root, workRoot, persistentServerBaseDir)) {
        dir.requireLocal()
        require(!overlapsPersistent(dir)) { "维护范围与持久运行目录重叠" }
    }
    resultsDir.requireLocal()
    withRuntimeLock(resultsDir.runGuard, apply) {
        withRuntimeLock(store.root.resolve("store.lock"), apply) {
            val state = resultsDir.resolve(RunOutputState.FILE_NAME)
            if (!closed(state) || ProcessLedger.records(resultsDir).any { it.isAlive() }) {
                log("保留全部：运行中或现场状态不明，预计回收 0 字节")
            } else {
                RetentionPlan(this, store, policy).run(apply, log)
            }
        }
    }
}

/** 新构建可以接管遗留状态，维护则更保守，必须明确记录没有残留进程。 */
private fun closed(state: File): Boolean {
    if (!state.present()) return true
    if (!state.regular()) return false
    return when (RunOutputState.read(state)) {
        RunOutputState.Prior.ClosedOk, is RunOutputState.Prior.ContainedFailure -> state.useLines {
            it.drop(4).firstOrNull() == "live="
        }
        else -> false
    }
}

/** 在同一事务内先构造完整计划。实际执行中断时先移除过期清单，再释放引用，最后才删除对象。 */
private class RetentionPlan(
    private val layout: RunLayout,
    private val store: RuntimeObjectStore,
    private val policy: RetentionPolicy,
) {
    private val now = System.currentTimeMillis()
    private val rows = mutableListOf<Item>()
    private val pinned = mutableSetOf<String>()
    private val retiring = mutableSetOf<File>()
    private val unique = mutableMapOf<String, Long>()
    private var uncertain = false

    private class Item(
        val owner: String,
        val file: File,
        val bytes: Long,
        val modified: Long,
        val reason: String?,
        val remove: () -> Unit,
    )

    private fun item(
        owner: String,
        file: File,
        reason: String?,
        bytes: Long = file.length(),
        modified: Long = file.lastModified(),
        remove: () -> Unit = { Files.delete(file.toPath()) },
    ): Boolean {
        val keep = if (file.pinned()) "手工保留" else reason
        rows.add(Item(owner, file, bytes, modified, keep, remove))
        return keep == null
    }

    private fun age(category: String, modified: Long) =
        if (policy.expired(category, modified, now)) null else "未设策略或未到期"

    fun run(apply: Boolean, log: (String) -> Unit) {
        indexes()
        evidence()
        objects()
        for (row in rows) {
            log(
                "${row.owner} ${row.file.name} 字节=${row.bytes} 最后使用=${Instant.ofEpochMilli(row.modified)} " +
                    (row.reason?.let { "保留=$it" } ?: "预计回收=${row.bytes}"),
            )
        }
        val candidates = rows.filter { it.reason == null }
        val bytes = candidates.sumOf { it.bytes }
        val objects = rows.filter { it.owner == "共享对象" }
        log(
            "盘点 ${rows.size} 项，${rows.sumOf { it.bytes }} 字节，" +
                "共享对象 ${objects.size} 个，唯一内容 ${unique.size} 种、${unique.values.sum()} 字节，预计回收 $bytes 字节",
        )
        if (apply) {
            var reclaimed = 0L
            try {
                for (row in candidates) {
                    row.file.requireLocal()
                    check(!row.file.pinned() && row.file.lastModified() == row.modified) { "维护对象发生变化，请重新预览" }
                    row.remove()
                    reclaimed += row.bytes
                }
            } finally {
                log("本次完成回收 $reclaimed 字节")
            }
        }
    }

    private fun temporary(file: File) {
        if (TEMP.matches(file.name) && file.regular()) item("临时文件", file, age("temporary", file.lastModified()))
    }

    private fun read(file: File, key: String): Map<String, String>? {
        val entries = RuntimeIndex(file, key).read()
        if (entries == null) uncertain = true
        return entries
    }

    private fun indexes() {
        val prefix = layout.indexPrefix()
        val current = mutableSetOf<File>()
        for (dir in layout.persistentServerBaseDir.children()) {
            if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(dir.toPath())) uncertain = true
                continue
            }
            for (file in dir.children()) {
                if (!file.name.startsWith(prefix) || file.extension != "index") continue
                val key = file.nameWithoutExtension.removePrefix(prefix)
                if (!RuntimeObjectStore.DIGEST.matches(key)) continue
                if (!file.regular()) {
                    uncertain = true
                    continue
                }
                val entries = read(file, key)
                val reason = if (entries == null) "清单异常" else age("index", file.lastModified())
                val ref = store.reference(file)
                current += ref
                if (item("项目清单/${dir.name}", file, reason)) retiring += ref else entries?.values?.let(pinned::addAll)
            }
        }
        for (file in store.references.children()) {
            temporary(file)
            if (!REFERENCE.matches(file.name)) continue
            if (!file.regular()) {
                uncertain = true
                continue
            }
            val entries = read(file, file.nameWithoutExtension)
            val reason = when {
                entries == null -> "引用异常"
                file in retiring -> null
                // 清单已删、引用尚未来得及删除时，重试只接手本工程失去清单的引用。
                file.name.startsWith(prefix) && !uncertain && file !in current -> age("index", file.lastModified())
                else -> "所属工程未释放"
            }
            if (!item("工程引用", file, reason)) entries?.values?.let(pinned::addAll)
        }
        for (file in store.seedDirectory.children()) {
            temporary(file)
            if (file.extension != "index" || !RuntimeObjectStore.DIGEST.matches(file.nameWithoutExtension)) continue
            if (!file.regular()) {
                uncertain = true
                continue
            }
            val entries = read(file, file.nameWithoutExtension)
            val reason = if (entries == null) "种子异常" else age("seed", file.lastModified())
            if (!item("共享种子", file, reason)) entries?.values?.let(pinned::addAll)
        }
    }

    private fun objects() {
        val managed = store.root.resolve("managed")
        managed.requireLocal()
        val files = store.root.resolve("objects").children().filter { it.name.matches(Regex("[0-9a-f]{2}")) }
            .flatMap { it.children() }
            .onEach(::temporary)
            .filter { RuntimeObjectStore.DIGEST.matches(it.name) && store.blob(it.name) == it && it.regular() }
            .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        for (marker in managed.children()) {
            temporary(marker)
            if (RuntimeObjectStore.DIGEST.matches(marker.name) && marker.regular() && marker.length() == 0L &&
                Files.notExists(store.blob(marker.name).toPath(), NOFOLLOW_LINKS)
            ) {
                item("残留标记", marker, age("temporary", marker.lastModified()))
            }
        }
        var remaining = files.sumOf { it.length() }
        for (file in files) {
            val marker = store.managed(file.name)
            val actual = file.sha256()
            unique[actual] = file.length()
            val reason = when {
                actual != file.name -> "内容摘要不符"
                uncertain -> "引用不明"
                file.name in pinned -> "仍有引用"
                !marker.regular() || marker.length() != 0L -> "旧版对象或归属不明"
                policy.byteLimit?.let { remaining > it } == true -> null
                else -> age("cache", file.lastModified())
            }
            val remove = item("共享对象", file, reason) {
                Files.delete(file.toPath())
                Files.delete(marker.toPath())
            }
            if (remove) remaining -= file.length()
        }
    }

    private fun evidence() {
        val history = layout.workRoot.resolve("history").children().sortedByDescending { it.lastModified() }
        val successes = mutableMapOf<String, Int>()
        for (file in history) {
            temporary(file)
            val match = HISTORY.matchEntire(file.name) ?: continue
            if (!file.regular()) continue
            val pass = match.groupValues[1] == "pass"
            val reason = when {
                file.sha256() != match.groupValues[3] -> "归档已修改"
                pass && successes.merge(match.groupValues[2], 1, Int::plus)!! <= policy.recent -> "最近成功记录"
                else -> age(if (pass) "report" else "failure", file.lastModified())
            }
            item(if (pass) "成功报告" else "失败证据", file, reason)
        }
        for (file in layout.resultsDir.children()) {
            if (file.regular()) item("当前结果", file, "保留原始现场")
        }
        for (dir in layout.workRoot.children()) {
            if (!dir.name.startsWith("interrupted-") || !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) continue
            val marker = dir.resolve(RECOVERY_MARKER)
            val known = marker.regular() && marker.length() < 1024 && marker.readText() == layout.indexPrefix() + dir.name
            val files = Files.walk(dir.toPath()).use { paths -> paths.map { it.toFile() }.toList() }
            val reason = when {
                !known -> "缺少本工程标记"
                dir.children().any { it != marker && it.name !in RunLayout.PRESERVED_RUNTIME_CACHE_ENTRIES } -> "含额外资料"
                files.any { it.name == ".keep" || it.name.endsWith(".keep") } -> "手工保留"
                files.any { !it.regular() && !Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) } -> "含链接或特殊文件"
                else -> age("failure", dir.lastModified())
            }
            item("中断现场", dir, reason, files.filter { it.regular() }.sumOf { it.length() }) {
                dir.children().filter { it != marker }.forEach(::deleteCacheTree)
                Files.delete(marker.toPath())
                Files.delete(dir.toPath())
            }
        }
    }
}
