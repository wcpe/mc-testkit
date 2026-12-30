package top.wcpe.mc.testkit.bot.mcbot.distribution

import org.gradle.api.logging.Logging
import top.wcpe.mc.testkit.provision.DownloadProgress
import top.wcpe.mc.testkit.provision.Downloader
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** 只在任务执行期调用。显式路径优先，其次是已校验缓存，最后才允许访问固定版本的 GitHub Release。 */
internal object McbotBinaryResolver {
    fun resolve(version: String, executable: File?, cacheDir: File, offline: Boolean): File =
        McbotDistribution().resolve(version, executable, cacheDir, offline)
}

/** 下载与版本探测可在单测中分别替换，无需联网、安装语言运行时或改变系统属性。 */
internal class McbotDistribution(
    private val download: (String, File, Long) -> Unit = ::downloadAsset,
    private val probe: (File) -> String = ::probeMcbotVersion,
) {
    fun resolve(version: String, executable: File?, cacheDir: File, offline: Boolean): File {
        require(stableVersion.matches(version)) { "mcbot 需指定带 v 的固定正式版本，例如 v0.35.0。" }
        val platform = McbotPlatform.current()
        if (executable != null) {
            val binary = executable.absoluteFile
            require(binary.isFile && binary.canExecute()) { "指定的本地 mcbot 文件不存在或不可执行，请检查 executable。" }
            return checked("本地程序 executable") {
                val summary = verifyMcbotVersion(probe(binary), version, platform, null)
                resolved(binary, "本地程序", summary)
            }
        }

        val parent = cacheDir.absoluteFile.resolve("mcbot/$version")
        val dir = parent.resolve("${platform.goos}-${platform.goarch}")
        val binary = dir.resolve(platform.file)
        val cached = try {
            val manifest = McbotManifest.read(dir, version, platform)
            manifest.verify(binary)
            check(binary.canExecute()) { "缓存文件不可执行。" }
            manifest
        } catch (ex: Exception) {
            if (offline) {
                throw IllegalStateException("离线模式下 mcbot $version 缓存缺失或损坏，请联网重新获取 ${platform.file}。")
            }
            null
        }
        if (cached != null) {
            return checked("缓存 $version") {
                val summary = verifyMcbotVersion(probe(binary), version, platform, cached)
                resolved(binary, "缓存", summary)
            }
        }

        return checked("GitHub Release $version（${platform.file}）") {
            Files.createDirectories(parent.toPath())
            val staging = Files.createTempDirectory(parent.toPath(), ".${dir.name}-").toFile()
            try {
                val url = "https://github.com/wcpe/mcbot/releases/download/$version"
                download("$url/$CHECKSUMS", staging.resolve(CHECKSUMS), MAX_METADATA_BYTES)
                download("$url/$MANIFEST", staging.resolve(MANIFEST), MAX_METADATA_BYTES)
                val manifest = McbotManifest.read(staging, version, platform)
                val candidate = staging.resolve(platform.file)
                download("$url/${platform.file}", candidate, manifest.size)
                manifest.verify(candidate)
                check(candidate.setExecutable(true) && candidate.canExecute()) { "无法设置 mcbot 执行权限。" }
                val summary = verifyMcbotVersion(probe(candidate), version, platform, manifest)
                // 即使取消发生在最后一次下载回调之后，也不将作废的请求发布为缓存。
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                publish(staging, dir, platform, manifest)
                resolved(binary, "GitHub Release", summary)
            } finally {
                staging.deleteRecursively()
            }
        }
    }

    /** 冷缓存整目录原子发布。并发胜者已发布同一份内容时直接复用，修复旧缓存时最后才替换程序。 */
    private fun publish(staging: File, dir: File, platform: McbotPlatform, manifest: McbotManifest) {
        if (!dir.exists()) {
            try {
                Files.move(staging.toPath(), dir.toPath(), ATOMIC_MOVE)
                return
            } catch (ex: IOException) {
                if (!dir.isDirectory) throw ex
            }
        }
        check(!Files.isSymbolicLink(dir.toPath())) { "mcbot 缓存目录不能是符号链接。" }
        for (name in listOf(MANIFEST, CHECKSUMS, platform.file)) {
            val target = dir.resolve(name)
            val source = staging.resolve(name)
            if (target.isFile && !Files.isSymbolicLink(target.toPath()) &&
                (name != platform.file || target.canExecute()) && Files.mismatch(source.toPath(), target.toPath()) == -1L
            ) {
                continue
            }
            Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
        manifest.verify(dir.resolve(platform.file))
    }

    private fun resolved(binary: File, source: String, summary: String): File {
        Logging.getLogger(McbotBinaryResolver::class.java).lifecycle("mcbot 来源为 $source，实际版本 $summary。")
        return binary
    }

    private fun checked(source: String, action: () -> File): File = try {
        action()
    } catch (ex: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IllegalStateException("解析 mcbot 时被中断。", ex)
    } catch (ex: Exception) {
        // 下载和进程异常可能带重定向参数、本机路径或任意子进程输出。
        throw IllegalStateException("无法使用 mcbot $source，请检查程序版本、平台和制品完整性（${ex.javaClass.simpleName}）。")
    }
}

private fun downloadAsset(url: String, target: File, limit: Long) {
    Downloader.download(
        url,
        target,
        progress = DownloadProgress { written, total ->
            check(!Thread.currentThread().isInterrupted) { "mcbot 下载被中断。" }
            check(written <= limit && total <= limit) { "mcbot ${target.name} 超出长度限制 $limit 字节。" }
        },
    )
}
