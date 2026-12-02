package top.wcpe.mc.testkit.harness;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 常驻批量「桩侧加固」的真实实例测试：rearm 内联复位 + onScenarioRearmed 钩子。
 *
 * <p>与 {@link PersistentBatchPluginTest} 的分工：后者钉住复位门与 rearm 切换的
 * <b>基础语义</b>（复位开门、CAS 重获取、字段切换）；本类钉住两项<b>加固</b>的增量行为——
 *
 * <ul>
 *   <li><b>加固 1</b>：{@code rearmScenario} 内联 {@code resetForNextScenario()}，
 *       即 rearm 一手包办「复位门 + 切字段」，不再需要消费方分两步调。
 *       核心命题：摆出 finished 门已关闭的现场，调 rearm 后门必须重新打开。</li>
 *   <li><b>加固 2</b>：{@code onScenarioRearmed} 钩子在 rearm 成功路径被回调，
 *       且参数正确（requester、newScenarioId）。这给消费方一个 per-scenario bootstrap
 *       的干净接缝，做装备/READY 重发/超时 arm 等每场景初始化。</li>
 * </ul>
 *
 * <h2>为什么钩子在 rearmScenario 内部而不是 runConsoleCommand 里</h2>
 *
 * 设计文档把钩子调用点放在 {@code runConsoleCommand} 的 rearm 成功分支。但
 * {@code runConsoleCommand} 依赖 {@code Player}（Bukkit 类型）与 {@code getServer()}，
 * 纯 JVM 单测里无法驱动——{@code getServer()} 返回的 {@code Server} 接口一旦用动态代理
 * 实现就会触发 {@code org.bukkit.Registry} 初始化，而后者要求完整服务端运行时。
 *
 * <p>因此把钩子调用下沉到 {@code rearmScenario} 内部（rearm 成功末尾调
 * {@code onScenarioRearmed}）：语义完全等价（rearm 即触发），且纯 JVM 可测。
 * {@code rearmScenario} 相应地加了 {@code Player requester} 参数，把触发者传给钩子。
 */
class PersistentBatchReinforcementTest {

    @TempDir
    File tempDir;

    /**
     * 记录钩子调用的测试桩：覆盖 {@code onScenarioRearmed} 把参数记下来，
     * 验证 rearm 成功路径会回调它。
     */
    private static final class HookRecordingPlugin extends McTestkitHarnessPlugin {
        private final boolean batch;
        /** 钩子被调次数。 */
        int hookCallCount;
        /** 最后一次钩子收到的 requester（应为 null——纯 JVM 测试无 Player 实例）。 */
        Object lastRequester;
        /** 最后一次钩子收到的新场景 id。 */
        String lastNewScenarioId;

        HookRecordingPlugin(boolean batch) {
            this.batch = batch;
        }

        @Override
        protected boolean isPersistentBatchEnabled() {
            return batch;
        }

        @Override
        protected void onHarnessEnabled() {
            // 测试不驱动 onEnable 全链路，业务钩子留空
        }

        @Override
        protected void onScenarioRearmed(org.bukkit.entity.Player requester, String newScenarioId) {
            hookCallCount++;
            lastRequester = requester;
            lastNewScenarioId = newScenarioId;
        }
    }

    /**
     * 用 Unsafe 绕过构造器分配实例（与 {@link PersistentBatchPluginTest} 同手法）。
     *
     * <p>paper-api 的 {@code JavaPlugin} 无参构造器会校验类加载器，
     * 纯单测里只能用 Unsafe 绕过，再把复位/重指链路用到的字段反射注入。
     */
    private static <T> T allocate(Class<T> type) throws Exception {
        Field theUnsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocateInstance = unsafe.getClass().getMethod("allocateInstance", Class.class);
        return type.cast(allocateInstance.invoke(unsafe, type));
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void inject(Object target, String fieldName, Object value) throws Exception {
        Field field = findField(target.getClass(), fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static boolean finishedGate(McTestkitHarnessPlugin plugin) throws Exception {
        Field field = findField(plugin.getClass(), "finished");
        field.setAccessible(true);
        return ((AtomicBoolean) field.get(plugin)).get();
    }

    /** 摆出「上一场景已判定落定」的现场：finished 门关闭。 */
    private static void closeFinishedGate(McTestkitHarnessPlugin plugin) throws Exception {
        Field field = findField(plugin.getClass(), "finished");
        field.setAccessible(true);
        ((AtomicBoolean) field.get(plugin)).set(true);
    }

    private HookRecordingPlugin newPlugin(boolean persistentBatch) throws Exception {
        HookRecordingPlugin plugin = allocate(HookRecordingPlugin.class);
        inject(plugin, "batch", persistentBatch);
        inject(plugin, "finished", new AtomicBoolean(false));
        inject(plugin, "logger", Logger.getLogger("mc-testkit-test"));
        return plugin;
    }

    // ---- 加固 1：rearm 内联复位 ----

    @Test
    @DisplayName("加固1核心：finished 门已关闭时 rearm 内联复位，门重新打开")
    void rearmInlineResetReopensClosedGate() throws Exception {
        HookRecordingPlugin plugin = newPlugin(true);
        closeFinishedGate(plugin);
        assertTrue(finishedGate(plugin), "前提：判定后 finished 门应处于关闭态");
        assertTrue(plugin.isFinished());

        File newTarget = new File(tempDir, "next.properties");
        plugin.rearmScenario(null, "scenario-b", newTarget.getAbsolutePath());

        assertFalse(finishedGate(plugin),
            "rearm 必须内联复位——finished 门应由关闭变打开，"
                + "否则新场景的第一条断言被旧门挡死、静默忽略");
        assertFalse(plugin.isFinished(), "rearm 后 isFinished 必须为 false");
    }

    @Test
    @DisplayName("加固1：rearm 内联复位后 CAS 能重新获取（第二次判定不被挡）")
    void rearmInlineResetAllowsCasReacquire() throws Exception {
        HookRecordingPlugin plugin = newPlugin(true);
        closeFinishedGate(plugin);

        plugin.rearmScenario(null, "scenario-b", new File(tempDir, "b.properties").getAbsolutePath());

        // rearm 内联复位后，CAS(false→true) 必须能成功——这正是「第二次判定不被挡」的门控语义。
        // 若 rearm 不复位，第二次判定的 CAS 因门仍是 true 而失败、直接 return，结果文件根本不写。
        Field field = findField(plugin.getClass(), "finished");
        field.setAccessible(true);
        AtomicBoolean gate = (AtomicBoolean) field.get(plugin);
        assertTrue(gate.compareAndSet(false, true),
            "rearm 内联复位后必须能重新获取 CAS 门，否则新场景判定会被旧门挡死");
    }

    @Test
    @DisplayName("加固1：rearm 复位与切换一体——场景切了、门也开了，无需分两步")
    void rearmResetsAndSwitchesAtomically() throws Exception {
        HookRecordingPlugin plugin = newPlugin(true);
        closeFinishedGate(plugin);

        File newTarget = new File(tempDir, "nested/scenario-c.properties");
        plugin.rearmScenario(null, "scenario-c", newTarget.getAbsolutePath());

        // 三个断言一起钉住「rearm 一手包办」的完整语义：
        // 门开了 + 场景切了 + 结果文件切了——消费方不再需要自己记得先调 resetForNextScenario。
        assertFalse(finishedGate(plugin), "rearm 必须内联复位 finished 门");
        assertEquals("scenario-c", plugin.scenarioId, "rearm 必须切换场景 id");
        assertEquals(newTarget.getAbsolutePath(), plugin.resultFile.getAbsolutePath(),
            "rearm 必须切换结果文件路径");
    }

    @Test
    @DisplayName("加固1：rearm 内联复位清空触发者引用")
    void rearmInlineResetClearsAssertionCaller() throws Exception {
        HookRecordingPlugin plugin = newPlugin(true);
        closeFinishedGate(plugin);
        Field callerField = findField(plugin.getClass(), "assertionCaller");
        callerField.setAccessible(true);

        plugin.rearmScenario(null, "scenario-b", new File(tempDir, "b.properties").getAbsolutePath());

        assertNull(callerField.get(plugin),
            "rearm 内联复位必须清空 assertionCaller，"
                + "否则新场景回执误发上一场景触发者");
    }

    // ---- 加固 2：onScenarioRearmed 钩子 ----

    @Test
    @DisplayName("加固2核心：rearm 成功路径回调 onScenarioRearmed，参数正确")
    void rearmTriggersOnScenarioRearmedHook() throws Exception {
        HookRecordingPlugin plugin = newPlugin(true);
        assertEquals(0, plugin.hookCallCount, "前提：钩子尚未被调");

        File newTarget = new File(tempDir, "scenario-d.properties");
        plugin.rearmScenario(null, "scenario-d", newTarget.getAbsolutePath());

        assertEquals(1, plugin.hookCallCount,
            "rearm 成功路径必须回调 onScenarioRearmed 恰好一次");
        assertEquals("scenario-d", plugin.lastNewScenarioId,
            "钩子收到的场景 id 必须是重指到的新场景");
        assertNull(plugin.lastRequester,
            "纯 JVM 测试无 Player 实例，requester 应为 null（直调时传 null）");
    }

    @Test
    @DisplayName("加固2：连续 rearm 每次都触发钩子（per-scenario bootstrap 语义）")
    void rearmTriggersHookEveryTime() throws Exception {
        HookRecordingPlugin plugin = newPlugin(true);

        for (int i = 1; i <= 3; i++) {
            String scenario = "s" + i;
            plugin.rearmScenario(null, scenario,
                new File(tempDir, scenario + ".properties").getAbsolutePath());
            assertEquals(i, plugin.hookCallCount,
                "第 " + i + " 次 rearm 后钩子应被调 " + i + " 次");
            assertEquals(scenario, plugin.lastNewScenarioId);
        }
    }

    @Test
    @DisplayName("加固2：默认实现为空——不覆盖钩子的消费方 rearm 不炸")
    void defaultHookIsNoop() throws Exception {
        // 用基类自己的默认空实现（不覆盖 onScenarioRearmed）：
        // 消费方不覆盖钩子时，rearm 必须正常工作——空实现不能炸、不能影响复位/切换。
        McTestkitHarnessPlugin plugin = allocate(TestPluginNoHook.class);
        inject(plugin, "batch", true);
        inject(plugin, "finished", new AtomicBoolean(false));
        inject(plugin, "logger", Logger.getLogger("mc-testkit-test"));
        closeFinishedGate(plugin);

        File target = new File(tempDir, "x.properties");
        plugin.rearmScenario(null, "x", target.getAbsolutePath());

        assertFalse(finishedGate(plugin), "默认空钩子下 rearm 仍须正常复位");
        assertEquals("x", plugin.scenarioId, "默认空钩子下 rearm 仍须正常切换场景");
    }

    /**
     * 不覆盖钩子的测试桩：验证默认空实现不影响 rearm 主流程。
     */
    private static final class TestPluginNoHook extends McTestkitHarnessPlugin {
        private boolean batch;

        @Override
        protected boolean isPersistentBatchEnabled() {
            return batch;
        }

        @Override
        protected void onHarnessEnabled() {
        }
    }
}
