package top.wcpe.mc.testkit.task

import top.wcpe.mc.testkit.provision.sha256
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit

/** 同一 Gradle 用户目录内只保存一份内容。锁覆盖缓存事务，不跨越服务器运行期。 */
internal class RuntimeObjectStore(val root: File) {
    val seedDirectory: File get() = root.resolve("seeds")
    private val objects = root.resolve("objects")

    val references: File get() = root.resolve("references")
    fun managed(hash: String): File = root.resolve("managed/$hash")

    fun <T> locked(action: () -> T): T = withRuntimeLock(root.resolve("store.lock"), true, action)

    /** 只记录摘要，不把其它工程的路径、端口和文件名写入用户目录。 */
    fun reference(index: File): File = references.resolve(index.nameWithoutExtension + ".ref")

    fun pin(index: File, hashes: Collection<String>) {
        require(!Files.isSymbolicLink(references.toPath()))
        val entries = hashes.toSortedSet().mapIndexed { i, hash -> i.toString() to hash }.toMap()
        RuntimeIndex(reference(index), index.nameWithoutExtension).write(entries)
    }

    fun blob(hash: String): File {
        require(DIGEST.matches(hash))
        return objects.resolve(hash.take(2)).resolve(hash)
    }

    /** 已有对象与原文件逐字节比较，避免同大小、同时间戳误命中。损坏时原子替换，不原地写。 */
    fun publish(source: File): String {
        val hash = source.sha256()
        val target = blob(hash)
        val path = target.toPath()
        check(!Files.isSymbolicLink(objects.toPath()) && !Files.isSymbolicLink(path.parent))
        if (Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.mismatch(source.toPath(), path) == -1L) {
            touch(target)
            return hash
        }
        val fresh = !Files.exists(path, NOFOLLOW_LINKS)
        atomicWrite(target) { tmp ->
            Files.copy(source.toPath(), tmp.toPath(), REPLACE_EXISTING, NOFOLLOW_LINKS)
            check(Files.isRegularFile(tmp.toPath(), NOFOLLOW_LINKS) && tmp.sha256() == hash) {
                "运行库在回写期间发生变化：$source"
            }
        }
        // 旧版对象无法从当前工程推断全部引用。只对本版创建的对象授予安全维护资格。
        if (fresh) {
            val marker = managed(hash)
            require(!Files.isSymbolicLink(marker.parentFile.toPath()))
            atomicWrite(marker) {}
        }
        return hash
    }

    fun valid(hash: String): Boolean {
        val file = blob(hash)
        return !Files.isSymbolicLink(objects.toPath()) && !Files.isSymbolicLink(file.parentFile.toPath()) &&
            Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.sha256() == hash
    }

    fun touch(file: File) {
        // 最近使用时间仅供回收策略判定，热路径每小时至多更新一次。
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > TimeUnit.HOURS.toMillis(1)) {
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(now))
        }
    }

    /** 两个上限都为空时只读统计。按最后使用时间淘汰，清单缺对象时由后端冷启动。 */
    fun maintain(maxAgeDays: Long? = null, maxBytes: Long? = null): String = locked {
        require(maxAgeDays == null || maxAgeDays >= 0)
        require(maxBytes == null || maxBytes >= 0)
        val cutoff = maxAgeDays?.let { System.currentTimeMillis() - TimeUnit.DAYS.toMillis(it) }
        val files = objects.walkTopDown().maxDepth(2)
            .onEnter { !Files.isSymbolicLink(it.toPath()) }
            .filter { DIGEST.matches(it.name) && blob(it.name) == it && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
            .sortedBy { it.lastModified() }
            .toList()
        var bytes = files.sumOf { it.length() }
        var removed = 0
        for (file in files) {
            if ((cutoff != null && file.lastModified() <= cutoff) || (maxBytes != null && bytes > maxBytes)) {
                val size = file.length()
                Files.delete(file.toPath())
                if (!Files.isSymbolicLink(managed(file.name).parentFile.toPath())) {
                    Files.deleteIfExists(managed(file.name).toPath())
                }
                bytes -= size
                removed++
            }
        }
        "共享运行库剩余 ${files.size - removed} 个对象，$bytes 字节，本次回收 $removed 个对象"
    }

    companion object {
        val DIGEST = Regex("[0-9a-f]{64}")
    }
}

/**
 * 先按锁的真实位置在本机进程内串行，再用文件锁覆盖不同进程。
 * 避免同一 JVM 的另一类加载器在等待期间关闭同一文件描述符，意外释放进程级文件锁。
 * 预览不创建目录或锁文件。尚无锁时只能看到一次近似快照，执行回收必定重新加锁计算。
 */
internal fun <T> withRuntimeLock(file: File, create: Boolean, action: () -> T): T =
    synchronized(file.canonicalPath.intern()) {
        val path = file.toPath()
        if (create) {
            Files.createDirectories(path.parent)
        } else if (!Files.exists(path, NOFOLLOW_LINKS)) {
            return@synchronized action()
        }
        val access = if (create) setOf(CREATE, WRITE, NOFOLLOW_LINKS) else setOf(READ, NOFOLLOW_LINKS)
        FileChannel.open(path, access).use { channel ->
            // 同一守护进程中可能还装着使用旧锁协议的插件。
            var lock = tryRuntimeLock(channel, !create)
            while (lock == null) {
                Thread.sleep(25)
                lock = tryRuntimeLock(channel, !create)
            }
            lock.use { action() }
        }
    }

private fun tryRuntimeLock(channel: FileChannel, shared: Boolean) = try {
    channel.lock(0L, Long.MAX_VALUE, shared)
} catch (_: OverlappingFileLockException) {
    null
}

/** 临时文件和目标同目录。不能原子提交时保留原文件，由调用方报告失败。 */
internal fun <T> atomicWrite(target: File, write: (File) -> T): T {
    val dir = Files.createDirectories(target.toPath().parent)
    val tmp = Files.createTempFile(dir, ".mct-", ".part")
    try {
        val result = write(tmp.toFile())
        Files.move(tmp, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        return result
    } finally {
        Files.deleteIfExists(tmp)
    }
}

/** 支持 reflink 的 Linux 文件系统可共享数据块。其它情况退回独立副本，绝不把可写文件硬链接到对象。 */
internal class PrivateRuntimeCopy {
    private var tryClone = File.separatorChar == '/' && File("/bin/cp").canExecute()

    fun copy(source: File, target: File) {
        atomicWrite(target) { tmp ->
            if (tryClone && source.length() >= 1024 * 1024) {
                val cloned = try {
                    ProcessBuilder("/bin/cp", "--reflink=always", "--", source.absolutePath, tmp.absolutePath)
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0
                } catch (_: IOException) {
                    false
                }
                if (cloned) return@atomicWrite
                tryClone = false
            }
            Files.copy(source.toPath(), tmp.toPath(), REPLACE_EXISTING)
        }
    }
}
