package top.wcpe.mc.testkit.task

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.DisplayName
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class McbotPayloadContractTest {
    @Test
    @DisplayName("插件消息夹具接入原生任务并保持无 npm 依赖")
    fun wiresPayloadConsumerGraph() {
        val fixture = File("src/test/fixtures/mcbot-payload").canonicalFile
        val output = GradleRunner.create()
            .withProjectDir(fixture)
            .withPluginClasspath()
            .withArguments(
                "e2ePluginPayloadWithBot",
                "-Ptarget=folia",
                "--offline",
                "--dry-run",
                "--max-workers=1",
                "--project-cache-dir",
                File("build/test-project-cache/mcbot-payload").canonicalPath,
            )
            .build()
            .output
        assertTrue(":launchPluginPayloadBot " in output, output)
        assertTrue(":e2ePluginPayload " in output, output)
        assertTrue(":syncE2eRuntimeCache " in output, output)
        assertTrue(":npmInstallE2eBot " !in output, output)
    }
}
