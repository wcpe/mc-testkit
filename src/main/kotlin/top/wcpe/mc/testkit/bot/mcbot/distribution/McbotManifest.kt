package top.wcpe.mc.testkit.bot.mcbot.distribution

import top.wcpe.mc.testkit.provision.JsonLite
import top.wcpe.mc.testkit.provision.sha256
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal val stableVersion = Regex("""v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")
internal val fullRevision = Regex("[0-9a-f]{40}([0-9a-f]{24})?")
internal const val MANIFEST = "manifest.json"
internal const val CHECKSUMS = "checksums.txt"
internal const val MAX_METADATA_BYTES = 1024L * 1024

/** 顺序与 mcbot 的 schemaVersion=1 清单、校验文件一致。文件名只从本表派生。 */
internal enum class McbotPlatform(val goos: String, val goarch: String) {
    LINUX_X64("linux", "amd64"),
    LINUX_ARM64("linux", "arm64"),
    WINDOWS_X64("windows", "amd64"),
    MAC_X64("darwin", "amd64"),
    MAC_ARM64("darwin", "arm64"),
    ;

    val file = "mcbot-$goos-$goarch" + if (goos == "windows") ".exe" else ""

    companion object {
        fun current() = detect(System.getProperty("os.name"), System.getProperty("os.arch"))

        fun detect(os: String, arch: String): McbotPlatform {
            val goos = when {
                os.startsWith("Windows", ignoreCase = true) -> "windows"
                os.startsWith("Mac OS", ignoreCase = true) || os.equals("Darwin", true) || os.equals("macOS", true) -> "darwin"
                else -> os.lowercase()
            }
            val goarch = when (arch.lowercase()) {
                "amd64", "x86_64", "x64" -> "amd64"
                "aarch64", "arm64" -> "arm64"
                else -> null
            }
            return requireNotNull(entries.find { it.goos == goos && it.goarch == goarch }) {
                "mcbot 不支持当前平台 $os/$arch。"
            }
        }
    }
}

/** 校验全部五个平台的清单和校验文件，下载时只返回当前平台需要的字段。 */
internal data class McbotManifest(val revision: String, val mcprotoVersion: String, val size: Long, val sha256: String) {
    fun verify(binary: File) {
        check(binary.isRegularFile() && binary.length() == size) { "mcbot ${binary.name} 缺失或长度不符，应为 $size 字节。" }
        check(binary.sha256() == sha256) { "mcbot ${binary.name} 的 SHA-256 校验失败。" }
    }

    companion object {
        private val digest = Regex("[0-9a-f]{64}")

        fun read(dir: File, version: String, platform: McbotPlatform): McbotManifest {
            val manifest = dir.resolve(MANIFEST)
            val sums = dir.resolve(CHECKSUMS)
            for (file in listOf(manifest, sums)) {
                check(file.isRegularFile() && file.length() in 1..MAX_METADATA_BYTES) { "${file.name} 缺失或长度异常。" }
            }
            val root = JsonLite.asObject(JsonLite.parse(manifest.readText()))
            val revision = root["revision"] as? String
            val proto = root["mcprotoVersion"] as? String
            check(root["schemaVersion"] == 1L && root["version"] == version) { "mcbot 清单格式或版本与 $version 不符。" }
            check((root["goVersion"] as? String)?.startsWith("go1.") == true) { "mcbot 清单 Go 版本无效。" }
            check(revision != null && fullRevision.matches(revision)) { "mcbot 清单修订号无效。" }
            check(proto != null && stableVersion.matches(proto)) { "mcbot 清单 mcproto 版本无效。" }

            val assets = JsonLite.asArray(root["assets"])
            check(assets.size == McbotPlatform.entries.size) { "mcbot 清单必须包含五个平台。" }
            val entries = McbotPlatform.entries.mapIndexed { index, target ->
                val asset = JsonLite.asObject(assets[index])
                checkPlatform(asset, target, proto)
                val size = asset["size"] as? Long
                val hash = asset["sha256"] as? String
                check(size != null && size > 0 && hash != null && digest.matches(hash)) { "${target.file} 的长度或摘要无效。" }
                McbotManifest(revision, proto, size, hash)
            }
            val expected = buildString {
                for (target in McbotPlatform.entries) append("${entries[target.ordinal].sha256}  ${target.file}\n")
                append("${manifest.sha256()}  $MANIFEST\n")
            }
            check(sums.readText() == expected) { "mcbot $CHECKSUMS 与 $MANIFEST 的 SHA-256 不一致。" }
            return entries[platform.ordinal]
        }

        private fun checkPlatform(asset: Map<String, Any?>, target: McbotPlatform, proto: String) {
            val npmOS = if (target.goos == "windows") "win32" else target.goos
            val npmCPU = if (target.goarch == "amd64") "x64" else target.goarch
            check(
                asset["goos"] == target.goos && asset["goarch"] == target.goarch && asset["file"] == target.file &&
                    asset["npmOS"] == npmOS && asset["npmCPU"] == npmCPU,
            ) { "mcbot 清单平台或文件名不符，应为 ${target.file}。" }
            val dependency = JsonLite.asArray(asset["dependencies"]).map(JsonLite::asObject)
                .singleOrNull { it["path"] == "github.com/wcpe/mcproto" }
            check(dependency?.get("version") == proto) { "${target.file} 的 mcproto 依赖不符。" }
        }
    }
}

private fun File.isRegularFile() = Files.isRegularFile(toPath(), LinkOption.NOFOLLOW_LINKS)
