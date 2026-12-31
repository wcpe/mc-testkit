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
                temp.resolve("cache").absolutePath,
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
