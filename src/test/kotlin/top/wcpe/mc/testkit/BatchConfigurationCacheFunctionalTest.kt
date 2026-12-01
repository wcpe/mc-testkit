package top.wcpe.mc.testkit

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 常驻批量车道（常驻批量复用）的 Gradle 配置缓存兼容性集成测试。
 *
 * 批量新增了 `registerBatchTask` 这个注册点，其主任务 / 停任务的动作闭包捕获了
 * `BatchSpec`、成员 `ScenarioSpec` 列表、`ctx` 等——配置缓存要求整个捕获图可序列化。
 * 本测试以无副作用的 `stopBatch<Name>` 收尾任务配合 `--configuration-cache` 触发完整存储：
 * 若捕获图含 `Project`（或 Kotlin SAM 钩子这类不可序列化对象），存储即失败、构建报错。
 *
 * `betweenScenarios` 钩子刻意用具名类（`fun interface ScenarioHook` 的配置缓存红线，
 * 见 BatchSpec 注释）——本测试同时覆盖「声明了场间清场钩子」这一最易踩雷的形态。
 */
class BatchConfigurationCacheFunctionalTest {

    @TempDir
    lateinit var projectDir: File

    private fun write(name: String, text: String) =
        File(projectDir, name).apply { parentFile?.mkdirs() }.writeText(text)

    private fun runner(vararg arguments: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitGradleUserHome)
            .withPluginClasspath()
            .withArguments(arguments.toList() + "--configuration-cache")

    @Test
    @DisplayName("声明批量（含场间清场钩子）后任务动作闭包应兼容配置缓存（存储 + 重用）")
    fun batchTaskClosuresAreConfigurationCacheCompatible() {
        write("settings.gradle.kts", """rootProject.name = "batch-config-cache"""")
        write(
            "build.gradle.kts",
            """
            import top.wcpe.mc.testkit.dsl.HookContext
            import top.wcpe.mc.testkit.dsl.ScenarioHook

            plugins {
                java
                id("top.wcpe.mc-testkit")
            }

            // 具名清场钩子类：fun interface ScenarioHook 须用具名类而非 lambda（Kotlin SAM 产物不可序列化）
            class NoopCleanupHook : ScenarioHook {
                override fun run(context: HookContext) = Unit
            }

            mcTestkit {
                backend("s1") { port = 25565 }
                scenario("chest-open") { backend = "s1"; bot { } }
                scenario("chest-take") { backend = "s1"; bot { } }
                batch("chest-suite") {
                    scenarios("chest-open", "chest-take")
                    betweenScenarios(NoopCleanupHook())
                }
            }
            """.trimIndent(),
        )

        // 第一次运行：配置缓存存储阶段序列化全部注册任务的动作闭包（含批量主任务 / 停任务）
        val firstRun = runner("stopBatchChestSuite").build()
        assertTrue(
            firstRun.output.contains("Configuration cache entry stored"),
            "配置缓存应成功存储（批量动作闭包捕获图不得含 Project / 不可序列化钩子）\n---- 输出 ----\n${firstRun.output}",
        )

        // 第二次运行：配置缓存重用（反序列化动作闭包并执行）
        val secondRun = runner("stopBatchChestSuite").build()
        assertTrue(
            secondRun.output.contains("Reusing configuration cache"),
            "第二次运行应重用配置缓存\n---- 输出 ----\n${secondRun.output}",
        )
    }
}
