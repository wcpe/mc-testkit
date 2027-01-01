package top.wcpe.mc.testkit.task

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.DisplayName
import top.wcpe.mc.testkit.dsl.McbotSpec
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @Test
    @DisplayName("命令只接收本次回执，保留含冒号的输出，错误与凭据不写入异常")
    fun enforcesReplyIdentityAndRedactsFailures() {
        val reply = "E2E_CMD_DONE:req:PASS:first:second".toByteArray()
        assertEquals("first:second", McbotCommand.output(reply, "req"))
        assertFailsWith<IllegalArgumentException> { McbotCommand.request("", "req", "list") }
        assertFailsWith<IllegalArgumentException> { McbotCommand.request("demo", "req", "界".repeat(11000)) }
        assertFailsWith<IllegalStateException> { McbotCommand.output(reply, "new") }
        for (invalid in listOf(
            "E2E_CMD_DONE:req:FAIL:未知命令 sentinel",
            "E2E_CMD_DONE:req:FAIL:未授权 sentinel",
            "E2E_CMD_DONE:req:OTHER:sentinel",
            "E2E_CMD_DONE:old:PASS:sentinel",
            "CHAT:req:PASS:sentinel",
        )) {
            val failure = assertFailsWith<IllegalStateException> { McbotCommand.output(invalid.toByteArray(), "req") }
            assertTrue("sentinel" !in failure.message.orEmpty())
        }
        assertFailsWith<IllegalStateException> { McbotCommand.output(reply + byteArrayOf(-1), "req") }
    }

    @Test
    @DisplayName("多字节消息按字节限制，命令输出断言和批量命令保持声明顺序")
    fun validatesPayloadAndCommandInputs() {
        val spec = McbotSpec()
        spec.sendPayload("demo:req", byteArrayOf())
        spec.sendPayload("demo:req", ByteArray(32767))
        assertFailsWith<IllegalArgumentException> { spec.sendPayload("demo:req", ByteArray(32768)) }
        assertFailsWith<IllegalArgumentException> { spec.execCommand("list", expectedOutput = "  ") }
        assertFailsWith<IllegalArgumentException> { spec.execCommands(emptyList()) }
        spec.execCommand("list", expectedOutput = "DemoBot")
        spec.execCommands(listOf("kitcontrol open", "kitcontrol grant"))
        val steps = spec.actions.filterIsInstance<top.wcpe.mc.testkit.dsl.McbotStep.ExecCommand>()
        assertEquals("DemoBot", steps.first().expectedOutput)
        assertEquals(listOf("list", "kitcontrol open", "kitcontrol grant"), steps.map { it.text })
    }
}
