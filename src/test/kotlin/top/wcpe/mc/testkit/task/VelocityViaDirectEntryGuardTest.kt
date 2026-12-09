package top.wcpe.mc.testkit.task

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.testkit.MavenServerProbeMain
import java.io.File
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Velocity 经代理场景的直连入口必须在执行期快速失败并指明经代理任务名。
 *
 * 直连入口对该形态构造上无效：prepare 会把后端写成 velocity modern-forwarding，
 * 直连玩家连接一律被拒收，场景桩又在代理侧、后端不会写出结果文件——
 * 不拦截就是空转整个结果超时（默认 600s）再报一个误导性的「后端未写结果」。
 * Waterfall / BungeeCord 不拒直连握手，不受该守卫影响（后端自测型调试仍有意义）。
 */
@Timeout(180)
class VelocityViaDirectEntryGuardTest {
    @TempDir
    lateinit var dir: File

    private fun writeConsumer() {
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"velocity-via-guard\"\n")
        File(dir, "build.gradle.kts").writeText(
            """
            plugins { id("top.wcpe.mc-testkit") }
            mcTestkit {
              backend("s1") {
                port = 25671
                env("PROBE_PORTS", "25671")
                env("PROBE_EXIT_MILLIS", "500")
              }
              proxy("vp") {
                platform = velocity
                port = 25677
                routesTo("s1")
              }
              scenario("smoke") {
                backend = "s1"
                via = "vp"
              }
            }
            """.trimIndent(),
        )
    }

    private fun runner(vararg args: String) = GradleRunner.create()
        .withProjectDir(dir)
        .withPluginClasspath()
        .withEnvironment(System.getenv() + mapOf("MC_TESTKIT_E2E_PAPER_JAR" to probeServerJar().absolutePath))
        .withArguments(*args, "--offline", "--console=plain")

    @Test
    @DisplayName("Velocity 经代理场景直连入口执行期快速失败并指明经代理任务名")
    fun directEntryFailsFastWithGuidanceForVelocityViaScenario() {
        writeConsumer()

        val result = runner("e2eSmoke").buildAndFail()

        assertEquals(TaskOutcome.FAILED, result.task(":e2eSmoke")?.outcome, result.output.takeLast(2000))
        assertTrue(
            result.output.contains("e2eSmokeViaVp"),
            "失败信息须指明经代理入口任务名 e2eSmokeViaVp，实际输出尾部：${result.output.takeLast(1500)}",
        )
        assertTrue(
            result.output.contains("modern-forwarding") || result.output.contains("构造上无效"),
            "失败信息须解释直连为何无效，实际输出尾部：${result.output.takeLast(1500)}",
        )
    }

    @Test
    @DisplayName("Waterfall 经代理场景的直连入口不受守卫影响（直连握手在 bungee 模式下仍可用）")
    fun directEntryIsNotGuardedForWaterfallViaScenario() {
        File(dir, "settings.gradle").writeText("rootProject.name='waterfall-via-unguarded'\n")
        File(dir, "build.gradle").writeText(
            """
            plugins { id 'top.wcpe.mc-testkit' }
            mcTestkit {
              backend('s1') { s ->
                s.port = 25681
                s.env('PROBE_PORTS', '25681')
                s.env('PROBE_EXIT_MILLIS', '500')
              }
              proxy('wf') { s ->
                s.port = 25687
                s.routesTo('s1')
              }
              scenario('smoke') { s ->
                s.backend = 's1'
                s.via = 'wf'
              }
            }
            """.trimIndent(),
        )

        val result = runner("e2eSmoke").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":e2eSmoke")?.outcome, result.output.takeLast(2000))
    }

    /** 探针服务端 jar：清单指向测试类与 Kotlin 标准库所在位置，自身不带任何类。 */
    private fun probeServerJar(): File {
        val classPath = listOf(MavenServerProbeMain::class.java, Unit::class.java)
            .joinToString(" ") { File(it.protectionDomain.codeSource.location.toURI()).toURI().toString() }
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.MAIN_CLASS] = MavenServerProbeMain::class.java.name
            mainAttributes[Attributes.Name.CLASS_PATH] = classPath
        }
        return File(dir, "probe-server.jar").also { jar -> JarOutputStream(jar.outputStream(), manifest).use { } }
    }
}
