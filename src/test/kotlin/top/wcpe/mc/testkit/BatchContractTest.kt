package top.wcpe.mc.testkit

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.DisplayName
import top.wcpe.mc.testkit.contract.McTestkitEnv
import top.wcpe.mc.testkit.contract.McTestkitTaskNames
import top.wcpe.mc.testkit.dsl.BatchSpec
import top.wcpe.mc.testkit.dsl.HookContext
import top.wcpe.mc.testkit.dsl.McTestkitExtension
import top.wcpe.mc.testkit.dsl.ScenarioHook
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 常驻批量车道（常驻批量复用）的 DSL 形态与命名 / 契约扩展测试。
 *
 * 验证：`batch(...)` 忠实记录声明（成员引用、沉降窗口、continueOnFail、场间清场钩子），
 * 任务名与 env 常量符合契约。编排行为（V1-V10 校验、任务注册）见 BatchValidationFunctionalTest。
 */
class BatchContractTest {

    /** 测试用具名清场钩子（fun interface ScenarioHook 须用具名类而非 lambda，配置缓存红线）。 */
    private class NoopCleanupHook : ScenarioHook {
        override fun run(context: HookContext) = Unit
    }

    private fun extension(): McTestkitExtension {
        val project = ProjectBuilder.builder().build()
        project.plugins.apply(McTestkitPlugin::class.java)
        return project.extensions.getByType(McTestkitExtension::class.java)
    }

    @Test
    @DisplayName("声明批量应按顺序记录成员场景引用")
    fun recordScenarioReferencesInDeclarationOrder() {
        val ext = extension()
        ext.batch("chest-suite") {
            scenarios("chest-open", "chest-take", "chest-put")
        }
        val batch = ext.declaredBatches.single()
        assertEquals("chest-suite", batch.name)
        assertEquals(listOf("chest-open", "chest-take", "chest-put"), batch.scenarioRefs)
    }

    @Test
    @DisplayName("批量未配置时沉降窗口与 continueOnFail 应取默认值")
    fun defaultRearmSettleAndContinueOnFail() {
        val ext = extension()
        ext.batch("suite")
        val batch = ext.declaredBatches.single()
        assertEquals(BatchSpec.DEFAULT_REARM_SETTLE_SECONDS, batch.rearmSettleSeconds)
        assertEquals(5L, BatchSpec.DEFAULT_REARM_SETTLE_SECONDS)
        assertTrue(batch.continueOnFail, "continueOnFail 默认 true（聚合跑完，批量价值在多场景一览）")
        assertTrue(batch.betweenHooks.isEmpty())
    }

    @Test
    @DisplayName("批量应记录自定义沉降窗口与 continueOnFail")
    fun recordCustomSettleAndContinueOnFail() {
        val ext = extension()
        ext.batch("suite") {
            scenarios("a")
            rearmSettleSeconds = 0
            continueOnFail = false
        }
        val batch = ext.declaredBatches.single()
        assertEquals(0L, batch.rearmSettleSeconds)
        assertTrue(!batch.continueOnFail)
    }

    @Test
    @DisplayName("批量应按声明顺序记录场间清场钩子")
    fun recordBetweenScenariosHooks() {
        val ext = extension()
        ext.batch("suite") {
            scenarios("a")
            betweenScenarios(NoopCleanupHook())
        }
        val batch = ext.declaredBatches.single()
        assertEquals(1, batch.betweenHooks.size)
    }

    @Test
    @DisplayName("多次调用 scenarios 应累加成员引用")
    fun accumulateScenarioReferencesAcrossCalls() {
        val ext = extension()
        ext.batch("suite") {
            scenarios("a", "b")
            scenarios("c")
        }
        assertEquals(listOf("a", "b", "c"), ext.declaredBatches.single().scenarioRefs)
    }

    @Test
    @DisplayName("不同命名风格的批量名应生成稳定的任务名称")
    fun generateStableBatchTaskNames() {
        assertEquals("e2eBatchChestSuite", McTestkitTaskNames.batch("chest-suite"))
        assertEquals("e2eBatchChestSuite", McTestkitTaskNames.batch("chestSuite"))
        assertEquals("stopBatchChestSuite", McTestkitTaskNames.stopBatch("chest-suite"))
        assertEquals("stopBatchChestSuite", McTestkitTaskNames.stopBatch("chestSuite"))
    }

    @Test
    @DisplayName("常驻批量 env 常量应使用固定名称与统一前缀")
    fun useFixedBatchEnvironmentVariables() {
        // 服务端侧（编排→桩）：与 harness-core 侧同名逐字对齐
        assertEquals("MC_TESTKIT_E2E_PERSISTENT_BATCH", McTestkitEnv.PERSISTENT_BATCH)
        // bot 侧（编排→bot，批量专用）
        assertEquals("MC_TESTKIT_E2E_BATCH_SCENARIO", McTestkitEnv.BATCH_SCENARIO)
        assertEquals("MC_TESTKIT_E2E_BATCH_RESULT_FILE", McTestkitEnv.BATCH_RESULT_FILE)
        assertEquals("MC_TESTKIT_E2E_BATCH_MODE", McTestkitEnv.BATCH_MODE)
        listOf(
            McTestkitEnv.PERSISTENT_BATCH,
            McTestkitEnv.BATCH_SCENARIO,
            McTestkitEnv.BATCH_RESULT_FILE,
            McTestkitEnv.BATCH_MODE,
        ).forEach { assertTrue(it.startsWith(McTestkitEnv.PREFIX), "$it 应带统一前缀") }
    }
}
