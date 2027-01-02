package top.wcpe.mc.testkit.bot.mcbot.distribution

import org.gradle.api.logging.Logging
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotClient
import top.wcpe.mc.testkit.provision.sha256
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit

/** 由独立验收脚本显式启动。常规单测不联网，两个阶段使用不同的 JVM。 */
internal object McbotReleaseProbe {
    private const val TIMEOUT_MS = 10_000L
    private const val CURRENT = "v0.38.1"
    private const val PREVIOUS = "v0.35.0"

    // 固定 GitHub Release API 公布的 checksums.txt 摘要，避免只对照同次下载的文件。
    private val releases = mapOf(
        CURRENT to "32110fd72bf5cbcae2fd36436285cf956f2346fad3ed0bd58ac844c173758583",
        PREVIOUS to "479f3b1c57fdcffcfdde0c771628f721eef4ebcd66ca0805f45c16a68e36f2bd",
    )

    @JvmStatic
    fun main(args: Array<String>) {
        val (phase, root) = args
        val cache = File(root).absoluteFile
        val offline = when (phase) {
            "cold" -> false
            "offline" -> true
            else -> error("未知验收阶段")
        }
        if (!offline) check(cache.list()?.isEmpty() == true) { "冷下载需要全新空目录" }
        val binaries = releases.mapValues { (version, digest) ->
            if (!offline) {
                expectFailure("离线") { McbotBinaryResolver.resolve(version, null, cache, true) }
                check(!cache.resolve("mcbot/$version").exists()) { "离线未命中不应创建版本目录" }
            }
            val binary = McbotBinaryResolver.resolve(version, null, cache, offline)
            verifyRelease(cache, binary, version, digest)
            binary
        }
        if (offline) {
            // 正确版本已缓存，显式指定另一版本仍必须失败。
            expectFailure("本地程序") {
                McbotBinaryResolver.resolve(CURRENT, binaries.getValue(PREVIOUS), cache, true)
            }
            checkDamagedCopy(cache, binaries.getValue(CURRENT))
        }
    }

    private fun verifyRelease(cache: File, binary: File, version: String, digest: String) {
        val platform = McbotPlatform.current()
        val dir = cache.resolve("mcbot/$version/${platform.goos}-${platform.goarch}")
        check(dir.parentFile.list()?.toList() == listOf(dir.name)) { "存在多余平台文件或未清理的暂存目录" }
        check(binary == dir.resolve(platform.file) && binary.canExecute()) { "发行路径或权限错误" }
        check(dir.list()?.toSet() == setOf(MANIFEST, CHECKSUMS, binary.name)) { "交付的文件集合不符" }
        val sums = dir.resolve(CHECKSUMS)
        check(sums.sha256() == digest) { "$version 校验文件与正式发行版不符" }
        val hash = binary.sha256()
        val lines = sums.readLines()
        check("$hash  ${binary.name}" in lines) { "最终程序摘要与正式发行版不符" }
        check("${dir.resolve(MANIFEST).sha256()}  $MANIFEST" in lines) { "清单摘要与正式发行版不符" }
        checkIpc(binary, version)
        Logging.getLogger(javaClass).lifecycle("$version ${binary.name} ${binary.length()} 字节，SHA-256 $hash，IPC 正常退出")
    }

    // 从最终交付路径启动真实程序，核对进程报告、请求应答和退出码，不创建游戏连接。
    private fun checkIpc(binary: File, version: String) {
        val process = ProcessBuilder(binary.absolutePath, "-ipc").redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            McbotClient(process).use { client ->
                client.negotiate(TIMEOUT_MS, version)
                client.ping(TIMEOUT_MS)
                client.preflight(763, setOf("command", "wait_message"), TIMEOUT_MS)
                val actions = setOf("register_channel", "send_payload", "unregister_channel")
                if (version == CURRENT) {
                    val direct = setOf("wait_message", "switch_item", "command")
                    for (protocol in listOf(763, 764, 765, 766, 767, 770, 772)) {
                        client.preflight(protocol, direct, TIMEOUT_MS)
                    }
                    client.preflight(767, actions, TIMEOUT_MS)
                } else {
                    val rejected = runCatching { client.preflight(767, actions, TIMEOUT_MS) }.exceptionOrNull()
                    val reason = rejected?.message.orEmpty()
                    check(rejected is IllegalStateException && ("payload" in reason || "register_channel" in reason)) {
                        "旧版缺少插件消息时须在生成连接前指出缺失的能力"
                    }
                }
                client.quit(TIMEOUT_MS)
                check(process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS) && process.exitValue() == 0) { "mcbot 未正常退出" }
            }
        } finally {
            if (process.isAlive) {
                check(process.destroyForcibly().waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "验收进程未能回收" }
            }
        }
    }

    private fun checkDamagedCopy(cache: File, binary: File) {
        // 破坏性检查只修改本次新建的副本。复制后先验证离线命中，避免权限丢失导致误判。
        val copy = Files.createTempDirectory(cache.toPath(), "damage-").toFile()
        val candidate = copy.resolve(binary.relativeTo(cache))
        check(binary.parentFile.copyRecursively(candidate.parentFile) && candidate.setExecutable(true)) { "无法准备验收副本" }
        fun resolveCopy() = McbotBinaryResolver.resolve(CURRENT, null, copy, true)
        check(resolveCopy() == candidate) { "未命中验收副本" }
        val sums = candidate.parentFile.resolve(CHECKSUMS)
        check(sums.delete()) { "无法构造缺失校验文件的场景" }
        expectFailure("离线") { resolveCopy() }
        binary.parentFile.resolve(CHECKSUMS).copyTo(sums)
        // Linux 可能暂时拒绝写入刚执行过的文件，先破坏独立副本，再替换测试目录中的程序。
        val damaged = Files.copy(binary.toPath(), copy.resolve("damaged").toPath(), COPY_ATTRIBUTES)
        RandomAccessFile(damaged.toFile(), "rw").use {
            val offset = it.length() - 1
            it.seek(offset)
            val original = it.readUnsignedByte()
            it.seek(offset)
            it.writeByte(original xor 1)
        }
        Files.move(damaged, candidate.toPath(), REPLACE_EXISTING)
        check(candidate.length() == binary.length() && candidate.canExecute()) { "损坏副本应保留原始大小与执行权限" }
        expectFailure("离线") { resolveCopy() }
    }

    private fun expectFailure(reason: String, action: () -> Unit) {
        val failure = runCatching(action).exceptionOrNull()
        check(failure is IllegalStateException && reason in failure.message.orEmpty()) { "未按预期拒绝：$reason" }
    }
}
