package top.wcpe.mc.testkit.harness;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 常驻批量地基测试：复位幂等门 + 运行期重指（纯 POJO 直测）。
 *
 * <p>这组测试钉住 go/no-go 判据里<b>不依赖服务端调度</b>的那部分核心命题：
 * {@link ScenarioRearmController#resetForNextScenario()} 真正复位幂等门、
 * {@link ScenarioRearmController#rearm} 真正切换场景与结果文件。
 *
 * <h2>为什么直接测状态机而不是插件实例</h2>
 *
 * paper-api 的插件构造链被双重封锁：无参构造器运行期校验服务端插件类加载器，
 * 四参初始化构造器又依赖服务端注入的加载器设施（{@code DummyPluginLoaderImplHolder}
 * 静态初始化需要真实插件加载环境）——纯 JVM 里<b>任何构造路径都拿不到插件实例</b>。
 * 因此复位/重指/钩子时序下沉为 {@link ScenarioRearmController} 纯 POJO，
 * 这里用正常 {@code new} 直测真代码；插件本体只剩三行委托，由编译与审查保证。
 *
 * <h2>为什么不测 finish() 的完整关服/复位调度链路</h2>
 *
 * {@code finish()} 末尾走 {@code getServer().getScheduler().runTaskLater(...)} 与
 * {@code getServer().shutdown()}，需要完整服务端运行时，纯 JVM 无法驱动。
 * 那部分「写结果文件后，常驻批量走 reset 调度、每场景起停走 shutdown」的条件分流
 * 由代码审查 + 编译保证——分流到的 reset 正是本测试钉死的同一个方法。
 */
class PersistentBatchPluginTest {

    @TempDir
    File tempDir;

    /** 建一个状态机：真实 logger（不 mock——{@link Logger#getLogger} 本身就是可用的真实件）。 */
    private ScenarioRearmController newController() {
        return new ScenarioRearmController(null,
            () -> Logger.getLogger("mc-testkit-test"),
            (requester, newScenarioId) -> {
            });
    }

    /** 摆出「上一场景已判定落定」的现场：把 finished 门关上。 */
    private static void closeFinishedGate(ScenarioRearmController controller) {
        controller.finished.set(true);
    }

    @Test
    @DisplayName("复位把已关闭的 finished 门重新打开")
    void resetReopensClosedGate() {
        ScenarioRearmController controller = newController();
        closeFinishedGate(controller);
        assertTrue(controller.finished.get(), "前提：判定后 finished 门应处于关闭态");

        controller.resetForNextScenario();

        assertFalse(controller.finished.get(), "复位必须把已关闭的 finished 门重新打开");
    }

    @Test
    @DisplayName("go/no-go 门控核心：复位后 CAS(false→true) 能重新获取，第二次判定不被第一次的门挡住")
    void resetAllowsCasToBeAcquiredAgain() {
        ScenarioRearmController controller = newController();
        closeFinishedGate(controller);

        controller.resetForNextScenario();

        // finished 门是 finish() 的唯一入口闸：第一次判定 compareAndSet(false,true) 成功后，
        // 若不复位，第二次判定的 CAS 会因门仍是 true 而失败、直接 return，结果文件根本不写。
        assertTrue(controller.finished.compareAndSet(false, true),
            "复位后必须能重新获取 CAS 门，否则第二次判定会被第一次的门挡死");
    }

    @Test
    @DisplayName("复位清空触发者引用，下一场景回执不误发上一场景触发者")
    void resetClearsAssertionCaller() {
        ScenarioRearmController controller = newController();

        controller.resetForNextScenario();

        assertNull(controller.assertionCaller, "复位必须清空 assertionCaller");
        assertFalse(controller.finished.get(), "复位必须同时松开 finished 门");
    }

    @Test
    @DisplayName("rearm 正确切换 scenarioId 与 resultFile")
    void rearmSwitchesScenarioAndResultFile() {
        ScenarioRearmController controller = newController();
        File newTarget = new File(tempDir, "nested/next.properties");

        controller.rearm(null, "scenario-z", newTarget.getAbsolutePath());

        assertEquals("scenario-z", controller.scenarioId, "rearm 必须把场景 id 切到新场景");
        assertEquals(newTarget.getAbsolutePath(), controller.resultFile.getAbsolutePath(),
            "rearm 必须把结果文件切到新路径，下一次判定才不会串到上一场景的文件");
    }

    @Test
    @DisplayName("rearm 反复切换：同一进程可连续重指多个场景")
    void rearmIsRepeatable() {
        ScenarioRearmController controller = newController();

        for (String scenario : new String[]{"s1", "s2", "s3"}) {
            File target = new File(tempDir, scenario + ".properties");
            controller.rearm(null, scenario, target.getAbsolutePath());
            assertEquals(scenario, controller.scenarioId);
            assertEquals(target.getAbsolutePath(), controller.resultFile.getAbsolutePath());
            // rearm 已内联复位：每重指一次门就被松开一次，验证「复位+重指」可无限交替
            assertFalse(controller.finished.get(), "rearm 内联复位后门必须处于打开态");
        }
    }
}
