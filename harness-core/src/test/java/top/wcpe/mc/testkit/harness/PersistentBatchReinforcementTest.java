package top.wcpe.mc.testkit.harness;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 常驻批量「桩侧加固」测试：rearm 内联复位 + 引导钩子回调（纯 POJO 直测）。
 *
 * <p>与 {@link PersistentBatchPluginTest} 的分工：后者钉住复位门与 rearm 切换的
 * <b>基础语义</b>（复位开门、CAS 重获取、字段切换）；本类钉住两项<b>加固</b>的增量行为——
 *
 * <ul>
 *   <li><b>加固 1</b>：{@code rearm} 内联 {@code resetForNextScenario()}，
 *       即 rearm 一手包办「复位门 + 切字段」，不再需要消费方分两步调。
 *       核心命题：摆出 finished 门已关闭的现场，调 rearm 后门必须重新打开。</li>
 *   <li><b>加固 2</b>：引导钩子在 rearm 成功路径被回调，且参数正确
 *       （requester、newScenarioId）。这给消费方一个 per-scenario bootstrap
 *       的干净接缝，做装备/READY 重发/超时 arm 等每场景初始化。</li>
 * </ul>
 *
 * <p>实例化路径说明见 {@link PersistentBatchPluginTest} 类注释：插件构造链在纯 JVM
 * 不可用，故状态时序下沉为 {@link ScenarioRearmController} 后在此直接钉死。
 */
class PersistentBatchReinforcementTest {

    @TempDir
    File tempDir;

    /** 记录钩子调用的控制器工厂：钩子参数记下来，验证 rearm 成功路径会回调它。 */
    private static final class HookRecording {
        final List<String> scenarioIds = new ArrayList<>();
        final List<Object> requesters = new ArrayList<>();

        ScenarioRearmController newController() {
            return new ScenarioRearmController(null,
                () -> Logger.getLogger("mc-testkit-test"),
                (requester, newScenarioId) -> {
                    requesters.add(requester);
                    scenarioIds.add(newScenarioId);
                });
        }
    }

    /** 摆出「上一场景已判定落定」的现场：finished 门关闭。 */
    private static void closeFinishedGate(ScenarioRearmController controller) {
        controller.finished.set(true);
    }

    // ---- 加固 1：rearm 内联复位 ----

    @Test
    @DisplayName("加固1核心：finished 门已关闭时 rearm 内联复位，门重新打开")
    void rearmInlineResetReopensClosedGate() {
        ScenarioRearmController controller = new HookRecording().newController();
        closeFinishedGate(controller);
        assertTrue(controller.finished.get(), "前提：判定后 finished 门应处于关闭态");

        controller.rearm(null, "scenario-b", new File(tempDir, "next.properties").getAbsolutePath());

        assertFalse(controller.finished.get(),
            "rearm 必须内联复位——finished 门应由关闭变打开，"
                + "否则新场景的第一条断言被旧门挡死、静默忽略");
    }

    @Test
    @DisplayName("加固1：rearm 内联复位后 CAS 能重新获取（第二次判定不被挡）")
    void rearmInlineResetAllowsCasReacquire() {
        ScenarioRearmController controller = new HookRecording().newController();
        closeFinishedGate(controller);

        controller.rearm(null, "scenario-b", new File(tempDir, "b.properties").getAbsolutePath());

        // rearm 内联复位后，CAS(false→true) 必须能成功——这正是「第二次判定不被挡」的门控语义。
        assertTrue(controller.finished.compareAndSet(false, true),
            "rearm 内联复位后必须能重新获取 CAS 门，否则新场景判定会被旧门挡死");
    }

    @Test
    @DisplayName("加固1：rearm 复位与切换一体——场景切了、门也开了，无需分两步")
    void rearmResetsAndSwitchesAtomically() {
        ScenarioRearmController controller = new HookRecording().newController();
        closeFinishedGate(controller);

        File newTarget = new File(tempDir, "nested/scenario-c.properties");
        controller.rearm(null, "scenario-c", newTarget.getAbsolutePath());

        // 三个断言一起钉住「rearm 一手包办」的完整语义：
        // 门开了 + 场景切了 + 结果文件切了——消费方不再需要自己记得先调 resetForNextScenario。
        assertFalse(controller.finished.get(), "rearm 必须内联复位 finished 门");
        assertEquals("scenario-c", controller.scenarioId, "rearm 必须切换场景 id");
        assertEquals(newTarget.getAbsolutePath(), controller.resultFile.getAbsolutePath(),
            "rearm 必须切换结果文件路径");
    }

    @Test
    @DisplayName("加固1：rearm 内联复位清空触发者引用")
    void rearmInlineResetClearsAssertionCaller() {
        ScenarioRearmController controller = new HookRecording().newController();
        closeFinishedGate(controller);

        controller.rearm(null, "scenario-b", new File(tempDir, "b.properties").getAbsolutePath());

        assertNull(controller.assertionCaller,
            "rearm 内联复位必须清空 assertionCaller，否则新场景回执误发上一场景触发者");
    }

    // ---- 加固 2：引导钩子 ----

    @Test
    @DisplayName("加固2核心：rearm 成功路径回调引导钩子，参数正确")
    void rearmTriggersOnScenarioRearmedHook() {
        HookRecording recording = new HookRecording();
        ScenarioRearmController controller = recording.newController();
        assertTrue(recording.scenarioIds.isEmpty(), "前提：钩子尚未被调");

        controller.rearm(null, "scenario-d", new File(tempDir, "scenario-d.properties").getAbsolutePath());

        assertEquals(1, recording.scenarioIds.size(), "rearm 成功路径必须回调引导钩子恰好一次");
        assertEquals("scenario-d", recording.scenarioIds.get(0), "钩子收到的场景 id 必须是重指到的新场景");
        assertNull(recording.requesters.get(0), "纯 JVM 测试无 Player 实例，requester 应为 null（直调时传 null）");
    }

    @Test
    @DisplayName("加固2：连续 rearm 每次都触发钩子（per-scenario bootstrap 语义）")
    void rearmTriggersHookEveryTime() {
        HookRecording recording = new HookRecording();
        ScenarioRearmController controller = recording.newController();

        for (int i = 1; i <= 3; i++) {
            String scenario = "s" + i;
            controller.rearm(null, scenario, new File(tempDir, scenario + ".properties").getAbsolutePath());
            assertEquals(i, recording.scenarioIds.size(), "第 " + i + " 次 rearm 后钩子应被调 " + i + " 次");
            assertEquals(scenario, recording.scenarioIds.get(i - 1));
        }
    }

    @Test
    @DisplayName("加固2：空钩子下 rearm 不炸——不覆盖钩子的消费方正常工作")
    void noopHookDoesNotBreakRearm() {
        // 消费方不覆盖 onScenarioRearmed 时插件注入的是空实现：
        // 空钩子不能炸、不能影响复位/切换主流程。
        ScenarioRearmController controller = new ScenarioRearmController(null,
            () -> Logger.getLogger("mc-testkit-test"),
            (requester, newScenarioId) -> {
            });
        closeFinishedGate(controller);

        File target = new File(tempDir, "x.properties");
        controller.rearm(null, "x", target.getAbsolutePath());

        assertFalse(controller.finished.get(), "空钩子下 rearm 仍须正常复位");
        assertEquals("x", controller.scenarioId, "空钩子下 rearm 仍须正常切换场景");
    }

    @Test
    @DisplayName("加固2：钩子在状态就位后回调——钩子里读到的已是新场景")
    void hookRunsAfterStateSwitched() {
        List<String> observedInsideHook = new ArrayList<>();
        ScenarioRearmController[] self = new ScenarioRearmController[1];
        ScenarioRearmController controller = new ScenarioRearmController(null,
            () -> Logger.getLogger("mc-testkit-test"),
            (requester, newScenarioId) -> observedInsideHook.add(self[0].scenarioId));
        self[0] = controller;

        controller.rearm(null, "scenario-e", new File(tempDir, "e.properties").getAbsolutePath());

        // 钩子语义是 per-scenario bootstrap：回调时场景 id 必须已切到新值，
        // 否则消费方在钩子里发的 READY/装备会带上一场景的 id。
        assertEquals(1, observedInsideHook.size());
        assertEquals("scenario-e", observedInsideHook.get(0), "钩子回调时场景 id 必须已切换就位");
    }
}
