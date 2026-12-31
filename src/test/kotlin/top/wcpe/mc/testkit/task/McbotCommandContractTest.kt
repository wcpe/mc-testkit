package top.wcpe.mc.testkit.task

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.DisplayName
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class McbotCommandContractTest {
    @Test
    @DisplayName("console 命令夹具接入原生任务并保持无 npm 依赖")
    fun wiresExecCommandGraph() {
        val fixture = File("src/test/fixtures/mcbot-command").canonicalFile
        val output = GradleRunner.create()
            .withProjectDir(fixture)
            .withPluginClasspath()
            .withArguments(
                "e2eExecCommandDemoWithBot",
                "-Ptarget=folia",
                "--offline",
                "--dry-run",
                "--max-workers=1",
                "--project-cache-dir",
                File("build/test-project-cache/mcbot-command").canonicalPath,
            )
            .build()
            .output
        assertTrue(":launchExecCommandDemoBot " in output, output)
        assertTrue(":e2eExecCommandDemo " in output, output)
        assertTrue(":npmInstallE2eBot " !in output, output)
    }
}
