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
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit

/** 同一 Gradle 用户目录内只保存一份内容。锁覆盖缓存事务，不跨越服务器运行期。 */
internal class RuntimeObjectStore(private val root: File) {
    val seedDirectory: File get() = root.resolve("seeds")
    private val objects = root.resolve("objects")

    /** 文件锁覆盖不同 JVM。不同插件类加载器也可能在同一 JVM 遇到重叠锁。 */
    fun <T> locked(action: () -> T): T {
        Files.createDirectories(root.toPath())
        FileChannel.open(root.resolve("store.lock").toPath(), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            while (true) {
                val lock = try {
                    channel.lock()
                } catch (_: OverlappingFileLockException) {
                    Thread.sleep(25)
                    continue
                }
                lock.use { return action() }
            }
        }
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
        atomicWrite(target) { tmp ->
            Files.copy(source.toPath(), tmp.toPath(), REPLACE_EXISTING, NOFOLLOW_LINKS)
            check(Files.isRegularFile(tmp.toPath(), NOFOLLOW_LINKS) && tmp.sha256() == hash) {
                "运行库在回写期间发生变化：$source"
            }
        }
        return hash
    }

    fun valid(hash: String): Boolean {
        val file = blob(hash)
        return !Files.isSymbolicLink(objects.toPath()) && !Files.isSymbolicLink(file.parentFile.toPath()) &&
            Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.sha256() == hash
    }

    fun touch(file: File) {
        // 最近使用时间仅供手动回收，热路径每小时至多更新一次。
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
