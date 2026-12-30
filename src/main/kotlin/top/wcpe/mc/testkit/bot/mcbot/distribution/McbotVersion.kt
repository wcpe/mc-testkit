package top.wcpe.mc.testkit.bot.mcbot.distribution

import top.wcpe.mc.testkit.provision.JsonLite
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val PROBE_TIMEOUT_SECONDS = 10L
private const val MAX_VERSION_BYTES = 16 * 1024

/** 直接传参以保留含空格的路径。并行限量读标准输出，避免错误程序写满管道使等待失去超时保护。 */
internal fun probeMcbotVersion(binary: File): String {
    val process = ProcessBuilder(binary.absolutePath, "version", "--json")
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
    try {
        process.outputStream.close()
        val output = FutureTask { process.inputStream.use { it.readNBytes(MAX_VERSION_BYTES + 1) } }
        thread(isDaemon = true, name = "mcbot-version") { output.run() }
        check(process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "mcbot version --json 超时。" }
        check(process.exitValue() == 0) { "mcbot version --json 退出码为 ${process.exitValue()}。" }
        val bytes = output.get(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        check(bytes.size <= MAX_VERSION_BYTES) { "mcbot 版本输出过大。" }
        return String(bytes, Charsets.UTF_8)
    } finally {
        // 等待操作系统释放程序文件，尤其是 Windows 上随后要清理的暂存目录。
        if (process.isAlive) process.destroyForcibly().waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }
}

/** 本地允许指定精确版本的 Go 模块构建；发行缓存还必须与该次发布的修订及协议依赖完全一致。 */
internal fun verifyMcbotVersion(
    json: String,
    version: String,
    platform: McbotPlatform,
    manifest: McbotManifest?,
): String {
    val info = JsonLite.asObject(JsonLite.parse(json))
    val build = info["build"]
    val revision = info["revision"] as? String
    val module = manifest == null && build == "module"
    check(build == "release" || module) { "mcbot 需要正式构建，不能使用开发版。" }
    check(info["version"] == version && info["moduleVersion"] == version) {
        "mcbot 报告的版本或模块版本与 $version 不匹配。"
    }
    check(info["goos"] == platform.goos && info["goarch"] == platform.goarch) { "mcbot 实际平台与 ${platform.file} 不符。" }
    check(info["mcprotoReplaced"] == false && (info["mcprotoVersion"] as? String)?.matches(stableVersion) == true) {
        "mcbot 的 mcproto 依赖缺失或被替换。"
    }
    if (module) {
        check(revision == "unknown" && info["modified"] == null) { "mcbot 模块构建的修订信息异常。" }
    } else {
        check(revision != null && fullRevision.matches(revision) && info["modified"] == false) { "mcbot 正式版修订信息无效。" }
        if (manifest != null) {
            check(revision == manifest.revision && info["mcprotoVersion"] == manifest.mcprotoVersion) {
                "mcbot 的修订或 mcproto 版本与发行清单不一致。"
            }
        }
    }
    val ipc = JsonLite.asObject(info["ipc"])
    check(ipc["version"] == "v1" && ipc["transport"] == "stdio-json") { "mcbot 需要支持 stdio-json IPC v1。" }
    return "$version（$build，修订 $revision，${platform.goos}/${platform.goarch}）"
}
