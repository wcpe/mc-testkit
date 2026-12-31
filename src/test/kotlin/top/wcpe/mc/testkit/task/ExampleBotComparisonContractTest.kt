package top.wcpe.mc.testkit.task

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 直接加载对照夹具，避免在测试中手抄一份与实际消费工程无关的声明。 */
class ExampleBotComparisonContractTest {
    @TempDir
    lateinit var temp: File

    @Test
    @DisplayName("同一示例任务按运行时选择依赖，纯原生路径无需准备脚本或安装依赖")
    fun checksBothRuntimeGraphs() {
        // Windows 的系统临时目录可能使用短路径。将锁文件放在工程内的规范路径，
        // 同时隔离两个运行时的项目缓存，避免让 Gradle 在 API 输入目录内清理自己的锁。
        val cacheRoot = File("build/test-project-cache/example-bot-comparison").canonicalFile
        fun graph(driver: String) = GradleRunner.create()
            .withProjectDir(File("src/test/fixtures/example-bot-comparison"))
            .withEnvironment(System.getenv() + ("NATIVE_PROBE_API_DIR" to temp.absolutePath))
            .withArguments(
                "e2eExampleBotWithBot",
                "-Ptarget=folia",
                "-Pdriver=$driver",
                "--offline",
                "--max-workers=1",
                "--project-cache-dir",
                cacheRoot.resolve(driver).absolutePath,
                "--dry-run",
            ).build().output

        val native = graph("mcbot")
        val script = graph("mineflayer")
        for (result in listOf(native, script)) {
            assertTrue(":launchExampleBotBot " in result && ":e2eExampleBot " in result, result)
        }
        for (name in listOf("prepareExampleBot", "npmInstallE2eBot")) {
            assertFalse(":$name " in native, native)
            assertTrue(":$name " in script, script)
        }
    }
}
