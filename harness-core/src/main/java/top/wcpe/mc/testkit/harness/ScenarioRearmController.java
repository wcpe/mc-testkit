package top.wcpe.mc.testkit.harness;

import org.bukkit.entity.Player;

import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * 常驻批量的场景状态机：幂等门 + 触发者 + 场景 id/结果文件的复位与重指。
 *
 * <p>抽成与 {@code JavaPlugin} 解耦的纯 POJO 的理由：paper-api 的插件构造链在运行期
 * 校验服务端插件类加载器（无参构造）又依赖服务端注入的加载器设施（四参构造），
 * 纯 JVM 单测<b>任何构造路径都拿不到插件实例</b>——此前测试只能靠 Unsafe 绕过构造器
 * 加反射注入字段，违反项目禁反射规则。状态机下沉后，复位/重指/钩子回调的完整时序
 * 都能在纯 JVM 里用正常 {@code new} 直接测，插件本体只做三行委托。
 *
 * <p>包级私有：它是 {@link McTestkitHarnessPlugin} 的内部实现件，不进公开 API。
 */
final class ScenarioRearmController {

    /** 判定是否已结束（幂等门：防重复写结果文件 / 重复关服）。 */
    final AtomicBoolean finished = new AtomicBoolean(false);

    /** 最近一次触发断言的玩家：完成回执发回给触发者；复位时清空。 */
    volatile Player assertionCaller;

    /** 编排下发的场景 id（未下发为 null；常驻批量运行期随 rearm 重指）。 */
    volatile String scenarioId;

    /** 结果文件：onEnable 期按 env/config 解析；常驻批量运行期随 rearm 重指。 */
    volatile File resultFile;

    private final Supplier<Logger> logger;
    private final BiConsumer<Player, String> rearmHook;

    /**
     * @param initialScenarioId 启动期编排下发的场景 id（{@link McTestkitEnv}）
     * @param logger            日志延迟解析：插件构造期 logger 尚未由服务端注入，
     *                          必须在每次记录时现取而不是构造期定格
     * @param rearmHook         重指完成后的每场景引导钩子（插件的 {@code onScenarioRearmed}）
     */
    ScenarioRearmController(String initialScenarioId,
                            Supplier<Logger> logger,
                            BiConsumer<Player, String> rearmHook) {
        this.scenarioId = initialScenarioId;
        this.logger = logger;
        this.rearmHook = rearmHook;
    }

    /**
     * 复位幂等门并清空触发者，让同一进程能接着判定下一个场景。
     *
     * <p>幂等门复位后，下一次判定会重新经 CAS 进入收尾、写出新的结果文件
     * （此时结果文件通常已被 {@link #rearm} 重指）。
     */
    void resetForNextScenario() {
        finished.set(false);
        assertionCaller = null;
        logger.get().info("[E2E] 常驻批量：桩已复位待命（幂等门已松开），场景=" + scenarioId);
    }

    /**
     * 复位与重指绑定的一体动作：先松开幂等门，再切场景与结果文件，最后回调引导钩子。
     *
     * <p>时序即正确性本身：门必须在切字段<b>之前</b>松开，否则切完字段后新场景的
     * 第一条断言被旧门挡死、静默忽略（表象是「断言永远超时」）；钩子必须在状态全部
     * 就位后回调，消费方才能在里面安全地做 per-scenario bootstrap。
     *
     * @param requester         触发 rearm 的 bot 玩家（{@code null} 表示无触发者，如测试直调）
     * @param newScenarioId     新场景 id
     * @param newResultFilePath 新结果文件绝对路径
     */
    void rearm(Player requester, String newScenarioId, String newResultFilePath) {
        resetForNextScenario();
        String old = this.scenarioId;
        this.scenarioId = newScenarioId;
        this.resultFile = new File(newResultFilePath);
        logger.get().info("[E2E] 常驻批量：重指场景 " + old + " -> " + newScenarioId
            + "，结果文件 -> " + newResultFilePath);
        rearmHook.accept(requester, newScenarioId);
    }
}
