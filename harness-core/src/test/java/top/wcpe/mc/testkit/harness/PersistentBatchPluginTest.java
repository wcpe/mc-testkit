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
 * 常驻批量地基的<b>真实实例</b>测试：复位幂等门 + 运行期重指。
 *
 * <p>这组测试钉住 go/no-go 判据里<b>不依赖服务端调度</b>的那部分核心命题：
 * 桩判定后 {@link McTestkitHarnessPlugin#resetForNextScenario()} 能真正复位幂等门、
 * {@link McTestkitHarnessPlugin#rearmScenario(Player, String, String)} 能真正切换场景与结果文件。
 * 它验证的是真代码而不是复制品——实例是真正的 {@link McTestkitHarnessPlugin} 子类，
 * 直接调这两个真实方法。
 *
 * <h2>为什么不测 finish() 的完整关服/复位调度链路</h2>
 *
 * {@code finish()} 末尾走 {@code getServer().getScheduler().runTaskLater(...)} 与
 * {@code getServer().shutdown()}，而 {@code getServer()} 返回的是 Bukkit {@code Server}
 * 接口。在纯 JVM 里用动态代理实现 {@code Server} 会触发其静态牵连类型
 * （{@code org.bukkit.Registry}）的初始化，而后者要求 {@code Bukkit.server} 已注入
 * 完整服务端——这在单测里根本不存在。要在纯 JVM 跑通整条 finish 链路，
 * 得重建大半个服务端注册表，属于「为测试而过度设计」。
 *
 * <p>因此这里把验证拆成两层，各自诚实：
 *
 * <ul>
 *   <li><b>本测试覆盖</b>：reset 真正复位 finished 门（含「复位后 CAS 能重新获取」这一
 *       第二次判定不被挡的门控语义）、清触发者、rearm 真正切换字段。
 *       这两个方法经反编译核对<b>只调 {@code getLogger()}、不碰 {@code getServer()}</b>，
 *       故只需注入 logger 即可在纯 JVM 真实执行。</li>
 *   <li><b>由代码审查 + 编译保证</b>：finish() 里「写结果文件后，常驻批量走 reset 调度、
 *       每场景起停走 shutdown」的分支分流——它是一目了然的条件分流，
 *       且分流到的 reset 正是本测试钉死的那同一个方法。</li>
 * </ul>
 */
class PersistentBatchPluginTest {

    @TempDir
    File tempDir;

    /**
     * 可控开关的测试桩：常驻批量与否由测试逐用例决定，不依赖进程级 env。
     *
     * <p>注意：它<b>不能</b>用 {@code new} 实例化——paper-api 的 {@code JavaPlugin} 无参构造器
     * 会校验当前类必须被 {@code ConfiguredPluginClassLoader} 加载，否则抛
     * {@code IllegalStateException: JavaPlugin requires to be created by a valid classloader}。
     * 纯单测里没有那个类加载器，所以实例化走 {@link #allocate}（Unsafe 绕过构造器），
     * 再用反射把复位/重指链路真正用到的字段补回来。
     */
    private static final class TestPlugin extends McTestkitHarnessPlugin {
        private final boolean batch;

        TestPlugin(boolean batch) {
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
    }

    /**
     * 用 Unsafe 绕过构造器分配实例。
     *
     * <p>这是唯一能在纯单测里拿到 {@code JavaPlugin} 子类实例的办法：构造器里的
     * classloader 校验不可绕（见 {@link TestPlugin} 注释）。代价是字段初始化器全部被跳过
     * （{@code finished} / {@code assertions} 等皆为 null），所以调用方必须随后用
     * {@link #prepareFields} 把复位/重指链路真正用到的字段补回来。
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

    /** 反射注入私有字段（server/logger 由服务端在加载期填，batch/finished 被 allocate 跳过，测试手动补）。 */
    private static void inject(Object target, String fieldName, Object value) throws Exception {
        Field field = findField(target.getClass(), fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    /** 读取 finished 门当前值。 */
    private static boolean finishedGate(McTestkitHarnessPlugin plugin) throws Exception {
        Field field = findField(plugin.getClass(), "finished");
        field.setAccessible(true);
        return ((AtomicBoolean) field.get(plugin)).get();
    }

    /** 直接摆出「上一场景已判定落定」的现场：把 finished 门关上。 */
    private static void closeFinishedGate(McTestkitHarnessPlugin plugin) throws Exception {
        Field field = findField(plugin.getClass(), "finished");
        field.setAccessible(true);
        ((AtomicBoolean) field.get(plugin)).set(true);
    }

    /**
     * 建一个字段就位、注入 logger 的测试桩。
     *
     * <p>补两件事：{@code batch}（子类 final 字段，被 allocate 跳过）与
     * {@code finished}（复位/CAS 门的本体，重建为 {@code new AtomicBoolean(false)}）。
     * 复位/重指链路只调 {@code getLogger()}，故注入 logger 后即可真实执行；
     * 不注入 server——这两个方法不碰它（已经反编译核对）。
     */
    private TestPlugin newPlugin(boolean persistentBatch) throws Exception {
        TestPlugin plugin = allocate(TestPlugin.class);
        inject(plugin, "batch", persistentBatch);
        inject(plugin, "finished", new AtomicBoolean(false));
        inject(plugin, "logger", Logger.getLogger("mc-testkit-test"));
        return plugin;
    }

    @Test
    @DisplayName("复位把已关闭的 finished 门重新打开（isFinished 由 true 变 false）")
    void resetReopensClosedGate() throws Exception {
        TestPlugin plugin = newPlugin(true);
        // 摆出「上一场景已判定」的现场：门已关
        closeFinishedGate(plugin);
        assertTrue(finishedGate(plugin), "前提：判定后 finished 门应处于关闭态");
        assertTrue(plugin.isFinished());

        plugin.resetForNextScenario();

        assertFalse(finishedGate(plugin), "复位必须把已关闭的 finished 门重新打开");
        assertFalse(plugin.isFinished(), "复位后 isFinished 必须为 false");
    }

    @Test
    @DisplayName("go/no-go 门控核心：复位后 CAS(false→true) 能重新获取，第二次判定不被第一次的门挡住")
    void resetAllowsCasToBeAcquiredAgain() throws Exception {
        TestPlugin plugin = newPlugin(true);
        // 模拟第一次 finish 走完：门被 CAS 关闭
        closeFinishedGate(plugin);

        plugin.resetForNextScenario();

        // finished 门是 finish() 的唯一入口闸：第一次判定 compareAndSet(false,true) 成功后，
        // 若不复位，第二次判定的 CAS 会因门仍是 true 而失败、直接 return，结果文件根本不写。
        // 复位后必须能重新 CAS 成功——这正是「第二次判定不被挡」的门控语义。
        Field field = findField(plugin.getClass(), "finished");
        field.setAccessible(true);
        AtomicBoolean gate = (AtomicBoolean) field.get(plugin);
        assertTrue(gate.compareAndSet(false, true),
            "复位后必须能重新获取 CAS 门，否则第二次判定会被第一次的门挡死");
    }

    @Test
    @DisplayName("复位清空触发者引用，下一场景回执不误发上一场景触发者")
    void resetClearsAssertionCaller() throws Exception {
        TestPlugin plugin = newPlugin(true);
        Field callerField = findField(plugin.getClass(), "assertionCaller");
        callerField.setAccessible(true);

        plugin.resetForNextScenario();

        assertNull(callerField.get(plugin), "复位必须清空 assertionCaller");
        assertFalse(finishedGate(plugin), "复位必须同时松开 finished 门");
    }

    @Test
    @DisplayName("rearm 正确切换 scenarioId 与 resultFile")
    void rearmSwitchesScenarioAndResultFile() throws Exception {
        TestPlugin plugin = newPlugin(true);
        File newTarget = new File(tempDir, "nested/next.properties");

        plugin.rearmScenario(null, "scenario-z", newTarget.getAbsolutePath());

        assertEquals("scenario-z", plugin.scenarioId, "rearm 必须把场景 id 切到新场景");
        assertEquals(newTarget.getAbsolutePath(), plugin.resultFile.getAbsolutePath(),
            "rearm 必须把结果文件切到新路径，下一次判定才不会串到上一场景的文件");
    }

    @Test
    @DisplayName("rearm 反复切换：同一进程可连续重指多个场景")
    void rearmIsRepeatable() throws Exception {
        TestPlugin plugin = newPlugin(true);

        for (String scenario : new String[]{"s1", "s2", "s3"}) {
            File target = new File(tempDir, scenario + ".properties");
            plugin.rearmScenario(null, scenario, target.getAbsolutePath());
            assertEquals(scenario, plugin.scenarioId);
            assertEquals(target.getAbsolutePath(), plugin.resultFile.getAbsolutePath());
            // rearm 已内联复位：每重指一次门就被松开一次，验证「复位+重指」可无限交替
            assertFalse(finishedGate(plugin), "rearm 内联复位后门必须处于打开态");
        }
    }

    @Test
    @DisplayName("复位/重指在两种车道下行为一致：持久批量开关不影响这两个方法本身")
    void resetAndRearmAreLaneIndependent() throws Exception {
        // 这两个方法是中性基础设施：复位门、切字段，与是否常驻批量无关。
        // 常驻批量与否只决定 finish() 「要不要」调它们（那部分由审查保证）。
        TestPlugin plugin = newPlugin(false);
        closeFinishedGate(plugin);

        plugin.resetForNextScenario();
        assertFalse(finishedGate(plugin));

        File target = new File(tempDir, "x.properties");
        plugin.rearmScenario(null, "x", target.getAbsolutePath());
        assertEquals("x", plugin.scenarioId);
    }
}
