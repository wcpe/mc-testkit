package top.wcpe.mc.testkit.harness;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.io.File;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * mc-testkit E2E 桩插件公共基类（共享胶水构件）。
 *
 * <p>封装桩插件与 mc-testkit 编排之间的**协议胶水**（docs/API.md §3.3 / §3.4 / §3.5）：
 *
 * <ul>
 *   <li>场景 id / 结果文件经环境变量读取（{@link McTestkitEnv}），未下发时回退 config.yml
 *       （{@code result-file} 相对 dataFolder）；</li>
 *   <li>持久手测（serve）保留场景 id → 桩**空闲**：不驱动、不判定、不关服（持久手测 serve）；</li>
 *   <li>判定收尾：{@link #pass(String, Map)} / {@link #fail(String)} 经
 *       {@link McTestkitResultWriter} **原子**写出结果文件后延迟关服（幂等门防重复写 / 重复关服）；</li>
 *   <li>控制消息：{@link #sendReady(Player)} 发 {@code E2E_READY:<scenario>}（冻结协议）；</li>
 *   <li>console 命令通道（FR-30，ADR-0027）：自动注册插件消息通道
 *       {@link McTestkitProtocol#COMMAND_CHANNEL}，收到 {@code E2E_CMD:<id>:<command>} 后
 *       <b>投主线程</b>以服务端 console 身份执行，并通过同一通道回
 *       {@code E2E_CMD_DONE:<id>:<PASS|FAIL>:<output>}。消费方无需任何接线；</li>
 *   <li>调度：{@link #runLater(long, Runnable)} / {@link #runOnMainThread(Runnable)} 兼容
 *       Paper（Bukkit 调度器）与 Folia（GlobalRegionScheduler，反射调用、编译期不依赖 Folia 专有类）。</li>
 * </ul>
 *
 * <p>消费方继承本类，在 {@link #onHarnessEnabled()} 里驱动 / 判定自己的业务场景；
 * 监听自己的 Bukkit 事件注册到 {@code server.getPluginManager()} 即可。
 * 本类刻意**不含**任何业务逻辑与示例场景。覆盖 {@link #onDisable()} 时须调用 {@code super.onDisable()}。
 */
public abstract class McTestkitHarnessPlugin extends JavaPlugin implements Listener {

    /**
     * console 命令回执里 output 的字符上限。
     *
     * <p>自定义 payload 有硬性大小上限（Bukkit {@code Messenger.MAX_MESSAGE_SIZE} = 32766 字节，
     * 超出时 {@code sendPluginMessage} 直接抛 {@code IllegalArgumentException}）。UTF-8 下一个汉字
     * 占 3 字节，故按字符留足余量取 8000；截断时**明确写出已被截断**，不静默丢内容。
     */
    private static final int MAX_OUTPUT_CHARS = 8000;

    /** 命令通道载荷的字符集（与机器人侧 {@code Buffer.from(text, 'utf8')} 对齐）。 */
    private static final Charset CHANNEL_CHARSET = Charset.forName("UTF-8");

    /**
     * 编排下发的场景 id（未下发为 null；serve 空闲时为空闲保留 id）。
     *
     * <p>去 final 化（volatile）：常驻批量模式下 {@link #rearmScenario(Player, String, String)}
     * 会在运行期把它重指到下一个场景；普通「每场景起停」车道下启动期赋值后不再变。
     */
    protected volatile String scenarioId = McTestkitEnv.scenarioIdOrNull();

    /**
     * 结果文件：env 下发优先（写到 verify 读取处），未下发回退 config.yml 的 result-file。
     *
     * <p>volatile 理由同 {@link #scenarioId}：常驻批量模式运行期随场景一起重指。
     */
    protected volatile File resultFile;

    /** 判定是否已结束（幂等门：防重复写结果文件 / 重复关服）。 */
    private final AtomicBoolean finished = new AtomicBoolean(false);

    /**
     * 是否启用常驻批量复用模式。
     *
     * <p>由 env {@link McTestkitEnv#PERSISTENT_BATCH} 显式启用（加法非破坏）：
     * 未启用时本插件的行为与既有「每场景起停」车道完全一致——判定写结果文件后照常关服。
     * 启用后 {@link #finish} 在写结果文件后<b>不关服</b>，而是复位幂等门待命，
     * 从而一个服务端进程一次起停能连续判定多个场景。
     */
    private final boolean persistentBatch = McTestkitEnv.isPersistentBatch();

    /**
     * 当前是否处于常驻批量复用模式。
     *
     * <p>收口成 protected 方法而不是让 {@link #finish} 直接读字段，理由与
     * {@link #shutdownDelayTicks()} 相同：给消费方 / 测试一个受控的覆盖接缝。
     * 默认实现只读构造期定格的 env 开关，运行期不变；测试桩可覆盖它以脱离进程级 env
     * 真正驱动常驻批量路径（进程 env 无法在单测里逐用例改写）。
     *
     * @return 启用常驻批量返回 true
     */
    protected boolean isPersistentBatchEnabled() {
        return persistentBatch;
    }

    /**
     * 服务端断言登记表：让"只有服务端内部才看得见的事实"成为可判定的对象。
     *
     * <p>见 {@link McTestkitServerAssertions} 的类注释——它解决的是"判据卡在
     * 一句可能永远不会到来的聊天回执上"这个结构性问题。
     */
    private final McTestkitServerAssertions assertions = new McTestkitServerAssertions();

    /** Folia 全局区域调度器（仅 Folia 运行时非 null；反射取，避免编译期依赖 Folia 专有类）。 */
    private volatile Object foliaGlobalScheduler;

    /** Folia 异步调度器（{@code AsyncScheduler}）；非 Folia 时缓存 {@link #NOT_FOLIA} 哨兵。 */
    private volatile Object foliaAsyncScheduler;

    /**
     * 命令通道的入站监听器（FR-30，ADR-0027）。
     *
     * <p>做成字段而不是匿名内部类：注销入站通道时 {@code unregisterIncomingPluginChannel} 要求
     * 传入**同一个监听器实例**，否则注销不生效、重载后同一个包会被处理两次。
     */
    private final PluginMessageListener commandListener = new CommandChannelListener();

    /**
     * 消费方业务启动钩子：在 onEnable 完成协议准备（场景 / 结果文件 / serve 判断）后调用。
     *
     * <p>serve 空闲模式下**不会被调用**（桩空闲，不驱动、不判定、不关服）。
     * 子类在此注册监听器、读取业务配置、驱动场景。
     */
    protected abstract void onHarnessEnabled();

    @Override
    public final void onEnable() {
        // 配置是可选的：桩的职责是"用服务端内部事实做判定"，多数桩不需要任何配置项。
        // 强行 saveDefaultConfig 会在桩没打包 config.yml 时直接抛 IllegalArgumentException，
        // 表现为"插件写了但因为缺配置文件起不来"——这个异常与桩的判定毫无关系，
        // 却会让整条 E2E 卡死在"断言永不执行"上，排查方向被彻底带偏。
        String fromEnv = McTestkitEnv.envOrNull(McTestkitEnv.RESULT_FILE);
        String fromConfig = null;
        if (hasBundledConfig()) {
            reloadConfig();
            fromConfig = getConfig().getString("result-file", "result.properties");
        }
        String resultName = fromConfig == null || fromConfig.isEmpty() ? DEFAULT_RESULT_FILE : fromConfig;
        this.resultFile = fromEnv != null ? new File(fromEnv) : new File(getDataFolder(), resultName);

        // 命令通道在 serve 空闲判断之前接上：它在 serve 下同样有用（人手测时也能驱动 console 命令），
        // 而注册本身不驱动、不判定、不关服，不违背 serve「桩空闲」的语义。
        registerCommandChannel();

        // serve 空闲：不注册监听、不启动业务，把服务端留给真人客户端手测（与旧模板行为一致）
        if (McTestkitEnv.isServeIdle()) {
            getLogger().info("[E2E] 持久手测模式（serve）：桩空闲，不驱动场景、不判定、不关服。");
            return;
        }
        getServer().getPluginManager().registerEvents(this, this);
        onHarnessEnabled();
    }

    /** 结果文件默认名（无 config.yml 时使用）。 */
    private static final String DEFAULT_RESULT_FILE = "result.properties";

    /**
     * 桩是否自带 {@code config.yml}。
     *
     * <p>用 {@code getResource} 探测而不是 try/catch 兜异常：后者会把"配置写坏了"
     * 也一并吞掉，让真正的配置错误静默通过。
     *
     * @return 自带配置返回 {@code true}
     */
    private boolean hasBundledConfig() {
        return getResource("config.yml") != null;
    }

    /**
     * 注销命令通道。
     *
     * <p>子类覆盖本方法时**必须调用 {@code super.onDisable()}**：入站 / 出站通道不注销的话，
     * 插件重载后同一个通道会堆积多个注册，一条请求被处理多次（命令被执行多次）。
     */
    @Override
    public void onDisable() {
        try {
            getServer().getMessenger()
                .unregisterIncomingPluginChannel(this, McTestkitProtocol.COMMAND_CHANNEL, commandListener);
            getServer().getMessenger()
                .unregisterOutgoingPluginChannel(this, McTestkitProtocol.COMMAND_CHANNEL);
        } catch (RuntimeException e) {
            // 收尾阶段抛异常会让停服流程报错，且它不影响测试结论——记录后继续
            getLogger().warning("[E2E] 注销命令通道失败：" + e.getMessage());
        }
    }

    /** 判 PASS：原子写结果文件 + 延迟关服（幂等）。 */
    protected final void pass(String message, Map<String, String> details) {
        finish(McTestkitResultWriter.STATUS_PASS, message, details);
    }

    /** 判 PASS（无明细键）。 */
    protected final void pass(String message) {
        pass(message, java.util.Collections.emptyMap());
    }

    /** 判 FAIL：原子写结果文件 + 延迟关服（幂等）。 */
    protected final void fail(String message) {
        finish(McTestkitResultWriter.STATUS_FAIL, message, java.util.Collections.emptyMap());
    }

    /**
     * 判 FAIL（带场景明细键）：原子写结果文件 + 延迟关服（幂等）。
     *
     * <p>明细键与 {@link #pass(String, Map)} 同形态——失败现场的排障读数（期望值、观测值、
     * 计数）以独立键落盘，消费方断言 / 人工排查直接读字段而不是抠 message 文本。
     */
    protected final void fail(String message, Map<String, String> details) {
        finish(McTestkitResultWriter.STATUS_FAIL, message, details);
    }

    /** 判定是否已结束（消费方据此短路重复驱动 / 重复上报）。 */
    protected final boolean isFinished() {
        return finished.get();
    }

    /**
     * 登记一条**服务端侧断言**。
     *
     * <p>断言体在服务端线程上执行，直接读世界 / 实体 / 插件内部状态，返回布尔结论与原因。
     * 机器人侧只需发送 {@link McTestkitProtocol#assertionRequest(String)} 触发，
     * 不再解析任何聊天文本。
     *
     * <p>结论经既有的 {@link #pass} / {@link #fail} 落盘——因此幂等门、
     * 原子写出、"插件不得抢在机器人之前写 PASS"这些既有保障全部继续生效。
     *
     * @param name 断言名（与机器人触发时逐字一致）
     * @param body 断言体
     */
    protected final void registerServerAssertion(String name, McTestkitServerAssertions.Body body) {
        // 反向跨表查重（与 registerProbe 里的检查对称）。
        //
        // 断言与取证共用同一个触发前缀，而 handleAssertionChat 先查 probes 再走断言：
        // 若先 registerProbe("state") 再 registerServerAssertion("state")（顺序由消费方 onEnable
        // 的书写顺序决定），后者会成功登记却永远不被执行——机器人发 E2E_ASSERT:state 只收到
        // 取证回显，表象是「断言永远超时」，而真正的失败原因可能就此被掩盖。
        //
        // 只在 registerProbe 里查重是不够的：那只挡住了「先断言后取证」这一种顺序。
        if (probes.containsKey(name)) {
            throw new IllegalArgumentException(
                "断言名「" + name + "」与已登记的取证重名——二者共用触发前缀，"
                    + "同名会让该断言永远不被执行（取证优先分流），因此直接拒绝");
        }
        assertions.register(name, body);
    }

    /**
     * 登记一条<b>取证</b>（probe）能力：只回显结果，不判定、不写结果文件、不关服。
     *
     * <h2>为什么必须与断言分开（这是踩过的坑）</h2>
     *
     * 断言一旦返回 {@code pass}，基类就写结果文件并<b>关服</b>——那是判定的正确语义：
     * 结论落定即收尾。但如果把"只是想看一眼"的取证也注册成断言，它会：
     *
     * <ol>
     *   <li>抢先写出 {@code PASS}；</li>
     *   <li>关掉服务端；</li>
     *   <li>于是机器人随后上报的真实 {@code FAIL} 打在已关闭的服务端上，根本到不了。</li>
     * </ol>
     *
     * <p>结果就是<b>真实失败被自己的取证结论洗成通过</b>。真机上发生过：
     * 一个恒 PASS 的名字解析探针掩盖了"状态挂不上"的失败，连跑多次"全绿"里有假绿。
     * 这种假通过比直接失败危险得多——它看起来是好的。
     *
     * <p>因此取证走独立通道：结果只经聊天回显给触发者，判定权完全留在机器人/编排那一侧。
     *
     * @param name 取证名（与断言名共用命名空间，重名会被拒绝）
     * @param body 取证体：返回一段给人读的说明
     */
    protected final void registerProbe(String name, java.util.function.Supplier<String> body) {
        // 与 registerServerAssertion 对齐：空名 / 空体在登记期就拒绝，而不是等到机器人触发时
        // 才炸在 putIfAbsent 的 NPE 上（那会把"登记写错"伪装成"服务端异常"）。
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("取证名不得为空白——空名字无法被机器人触发，也就永远不会有结果");
        }
        if (body == null) {
            throw new IllegalArgumentException("取证体不得为 null——登记一条空取证等于承诺一个永远不会到来的结果");
        }
        // 与断言共用命名空间：handleAssertionChat 先查 probes 再走断言，若同名两边都登记成功，
        // 断言会被取证永久遮蔽——机器人发 E2E_ASSERT:<name> 却只收到取证回显，断言体次次不执行，
        // 表象是"断言永远超时"。故此处跨表查重，让冲突在登记期（onEnable）就暴露。
        if (assertions.find(name) != null) {
            throw new IllegalArgumentException(
                "取证名「" + name + "」与已登记的服务端断言重名——二者共用触发前缀，"
                    + "同名会让该断言永远不被执行（取证优先分流），因此直接拒绝");
        }
        if (probes.putIfAbsent(name, body) != null) {
            throw new IllegalArgumentException("取证名「" + name + "」已被登记，不允许重复登记");
        }
    }

    /** 已登记的取证名。 */
    protected final java.util.Set<String> probeNames() {
        return probes.keySet();
    }

    /**
     * 已登记的服务端断言名（供诊断与排错）。
     *
     * @return 断言名集合
     */
    protected final java.util.Set<String> serverAssertionNames() {
        return assertions.names();
    }

    /**
     * 取证表：只回显、不判定。与断言分开，见 {@link #registerProbe}。
     *
     * <p>用并发容器：登记发生在 onEnable，触发发生在聊天线程与主线程之间。
     */
    private final java.util.Map<String, java.util.function.Supplier<String>> probes =
        new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 执行一条已登记的服务端断言并据此判定。
     *
     * <p>找不到该名字时**判 FAIL 并说明已登记了哪些**：静默忽略会让机器人一直等到超时，
     * 而超时的原因（名字拼错 / 桩没登记）与"断言真的没通过"完全不同。
     *
     * @param name 断言名
     */
    /**
     * 最近一次触发断言的玩家：用于把完成回执发回给<b>触发者</b>。
     *
     * <p>记玩家而不是广播：断言是点对点触发-应答，发给全服会让无关的机器人与玩家
     * 也收到控制消息，而控制协议本就该只走这条点对点的边。
     */
    private volatile Player assertionCaller;

    private void runServerAssertion(String name) {
        if (isFinished()) {
            // 已判定过：不再覆盖结论（幂等门在 finish 里也有，这里提前短路省掉一次执行）。
            return;
        }
        McTestkitServerAssertions.Body body = assertions.find(name);
        if (body == null) {
            fail("请求的服务端断言「" + name + "」未登记。已登记："
                + (serverAssertionNames().isEmpty() ? "（无）" : serverAssertionNames()));
            return;
        }
        if (body.isAsync()) {
            // 异步断言：它自己会等 I/O（读文件、读磁盘），在主线程上等会卡住整个 tick。
            // 结论回来后再**切回主线程**落定——写结果文件与关服都是主线程动作。
            //
            // 走 runAsync 而不是直接 getServer().getScheduler()：Folia 根本没有 BukkitScheduler
            // （那个类只在 Paper/Spigot 存在），直接调用会抛 UnsupportedOperationException，
            // 而抛点在调度器 lambda 内、被区域线程吞进日志——表现为「断言永远超时」，一次 fail() 都不会走。
            runAsync(() -> {
                McTestkitServerAssertions.Outcome asyncOutcome;
                try {
                    asyncOutcome = body.run();
                } catch (RuntimeException e) {
                    String reason = "服务端断言「" + name + "」执行时抛出 "
                        + e.getClass().getSimpleName() + "：" + e.getMessage();
                    runOnMainThread(() -> fail(reason));
                    return;
                } catch (Throwable t) {
                    // 断言体里可能抛 Error（如 NoClassDefFoundError / AssertionError）。
                    // 让它们逃出去只会静默变成超时，所以一并转成明确失败。
                    String reason = "服务端断言「" + name + "」执行时抛出 "
                        + t.getClass().getSimpleName() + "：" + t.getMessage();
                    runOnMainThread(() -> fail(reason));
                    return;
                }
                runOnMainThread(() -> settleAssertion(name, asyncOutcome));
            });
            return;
        }
        McTestkitServerAssertions.Outcome outcome;
        try {
            outcome = body.run();
        } catch (RuntimeException e) {
            // 断言体抛异常时如实判失败并带上异常类型：把它咽掉会让"断言里写错了"表现为"断言没通过"。
            fail("服务端断言「" + name + "」执行时抛出 "
                + e.getClass().getSimpleName() + "：" + e.getMessage());
            return;
        }
        if (outcome == null) {
            fail("服务端断言「" + name + "」返回了 null —— 断言体必须给出结论，"
                + "返回空值无法与「没有结论」区分");
            return;
        }
        settleAssertion(name, outcome);
    }

    /**
     * 把一次断言结果落定：写结论、回执触发者。
     *
     * <p>抽取出来是因为同步与异步两条路径都要走这一段，而它们对
     * "先写结论、后发回执"的顺序要求是相同的。
     *
     * @param name    断言名
     * @param outcome 结果
     */
    private void settleAssertion(String name, McTestkitServerAssertions.Outcome outcome) {
        if (outcome == null) {
            fail("服务端断言「" + name + "」返回了 null —— 断言体必须给出结论，"
                + "返回空值无法与「没有结论」区分");
            return;
        }
        if (outcome.passed) {
            pass(outcome.message);
        } else {
            fail(outcome.message, outcome.facts);
        }
        // 回执在结论落定**之后**发：先有结论再通知，否则机器人可能在结果文件
        // 尚未写出时就读到旧的/空的文件，把"还没写"误判成"没通过"。
        notifyAssertionDone(name, outcome.passed);
    }

    /**
     * 向触发者回报断言已完成。
     *
     * <p>只报"跑没跑 + 通过与否"，不重复结论正文——正文在结果文件里，
     * 两处各写一份必然漂移。
     *
     * @param name   断言名
     * @param passed 是否通过
     */
    private void notifyAssertionDone(String name, boolean passed) {
        Player caller = assertionCaller;
        if (caller == null || !caller.isOnline()) {
            return;
        }
        try {
            sendControlMessage(caller, McTestkitProtocol.assertionDone(name, passed));
        } catch (RuntimeException e) {
            // 回执只是可观测性，发不出去不该影响结论——结论已经写进结果文件了。
            getLogger().warning("[E2E] 断言完成回执发送失败（结论不受影响）：" + e.getMessage());
        }
    }

    /**
     * 冻结协议的聊天入口：机器人发 {@code E2E_ASSERT:<name>} 即执行对应断言。
     *
     * <p>由基类自己监听，消费方不必各写一遍——那样每加一个桩都要重复实现
     * 同一段前缀解析，而重复的那份迟早会漏掉某种情况。
     *
     * @param event 异步聊天事件
     */
    @EventHandler
    public final void onAssertionChat(AsyncPlayerChatEvent event) {
        handleAssertionChat(event.getPlayer(), event.getMessage());
    }

    /**
     * 聊天触发入口：机器人发 {@code E2E_ASSERT:<name>} 即执行对应断言。
     *
     * <p>为什么用聊天而不是命令：命令需要注册权限节点，而测试伴侣不该给服务端加可见命令面；
     * 聊天前缀已有成熟先例（{@code E2E_READY:} / {@code E2E_STRESS_RESULT:}），
     * 且机器人侧已经稳定使用这条通道。
     *
     * @param player 发送者
     * @param message 聊天内容
     * @return 是否已作为断言请求处理
     */
    protected final boolean handleAssertionChat(Player player, String message) {
        String prefix = McTestkitProtocol.ASSERTION_PREFIX;
        if (message == null || !message.startsWith(prefix)) {
            return false;
        }
        String name = message.substring(prefix.length()).trim();
        assertionCaller = player;
        // 取证优先分流：它是"只看一眼"，绝不能走到判定路径上（那会写 PASS 并关服，
        // 把机器人随后的真实结论吞掉）。协议前缀相同，行为截然不同。
        java.util.function.Supplier<String> probe = probes.get(name);
        if (probe != null) {
            getLogger().info("[E2E] 收到取证请求：" + name);
            runOnMainThread(() -> {
                String text;
                try {
                    text = probe.get();
                } catch (RuntimeException e) {
                    text = "取证执行抛出 " + e.getClass().getSimpleName() + "：" + e.getMessage();
                }
                sendControlMessage(player, McTestkitProtocol.probeResult(name, text));
            });
            return true;
        }
        getLogger().info("[E2E] 收到服务端断言请求：" + name);
        // 断言体要读世界对象，必须在归属线程执行（Folia 上尤其如此）。
        runOnMainThread(() -> runServerAssertion(name));
        return true;
    }

    /** 发送就绪信号：{@code E2E_READY:<scenario>}，通知机器人可开始驱动。 */
    protected final void sendReady(Player player) {
        String id = scenarioId == null ? "" : scenarioId;
        sendControlMessage(player, McTestkitProtocol.readyMessage(id));
    }

    /** 经聊天通道向机器人发送控制消息（冻结控制协议，docs/API.md §3.4）。 */
    protected final void sendControlMessage(Player player, String message) {
        getLogger().info("[E2E] 发送控制消息 -> " + player.getName() + ": " + message);
        player.sendMessage(message);
    }

    /**
     * 注册 console 命令通道（入站 + 出站）。
     *
     * <p><b>出站必须一起注册</b>：Bukkit 的 {@code sendPluginMessage} 会先校验
     * {@code isOutgoingChannelRegistered}，不注册则回执直接抛 {@code ChannelNotRegisteredException}。
     *
     * <p>注册失败只记 warn、不让 onEnable 抛出去：这条通道是新增能力，缺了它场景照常跑完，
     * 但**不能静默**——否则机器人侧只会等到超时，看不出是这里没注册成功。
     */
    private void registerCommandChannel() {
        try {
            getServer().getMessenger().registerOutgoingPluginChannel(this, McTestkitProtocol.COMMAND_CHANNEL);
            getServer().getMessenger()
                .registerIncomingPluginChannel(this, McTestkitProtocol.COMMAND_CHANNEL, commandListener);
        } catch (RuntimeException e) {
            getLogger().warning("[E2E] 注册命令通道 " + McTestkitProtocol.COMMAND_CHANNEL
                + " 失败，FR-30 的 console 命令通道在本服不可用：" + e.getMessage());
        }
    }

    /**
     * 处理一条 console 命令请求，并把回执发回请求者。
     *
     * <h2>线程约定</h2>
     *
     * 入站 payload 回调发生在网络线程，而命令会读写世界对象（Folia 上跨线程直接抛线程检查异常、
     * Paper 的 {@code AsyncCatcher} 也会拦），因此**整段执行投到主线程**。
     * 回执也在主线程发（Bukkit 发包须主线程）。
     *
     * <h2>输出捕获</h2>
     *
     * 优先走 Paper 的 {@code Server#createCommandSender(Consumer&lt;Component&gt;)}：它返回
     * {@code FeedbackForwardingSender}，把命令输出转发给给定的消费者，因此能拿到真实业务输出。
     * 而 {@code VanillaCommandWrapper.getListener} 明确支持该类型（走 {@code asVanilla()}），
     * 命令照常执行——这一点已由反编译 1.20.1 服务端确认，不是推测。
     *
     * <p>该 API 自 Paper 1.16 起提供；更早的纯 Spigot / 老 Paper 上不存在，此时回退到真实
     * console 发送者，{@code output} 只报执行结果说明。回退是**降级而非失败**：命令照常执行，
     * 只是拿不到业务输出。用反射调用是因为 harness-core 的编译目标是 Java 8 且要跨
     * 1.7.10–1.21 运行，直接调 {@code createCommandSender} 会在缺该方法的服务端上抛
     * {@code NoSuchMethodError}，把「降级」变成「崩溃」。
     *
     * @param requester 触发者（回执发回给他；已离线时只记日志）
     * @param id        请求 id
     * @param raw       原始命令（可带前导 {@code /}）
     */
    // 常驻批量重指命令前缀已挪到 PersistentBatchRearm.COMMAND_PREFIX（纯 JDK，可独立单测）。
    // 该命令复用 E2E_CMD 通道（v2 鉴权双闸）而不新增 plugin message 通道——原型期足够；
    // 它不会真正下发给服务端 console 执行，而是在 runConsoleCommand 里被短路识别。

    private void runConsoleCommand(Player requester, String id, String raw) {
        String command = raw.startsWith("/") ? raw.substring(1) : raw;
        boolean passed;
        String output;
        // 常驻批量内部命令短路：识别「重指场景」请求，不真正 dispatch 给 console。
        // 它在 dispatchCommand 之前被拦截，因此不会污染服务端的真实命令面。
        // 解析逻辑抽在 PersistentBatchRearm（纯 JDK），以便在纯 JUnit 里钉死边界。
        if (PersistentBatchRearm.isRearmCommand(command)) {
            PersistentBatchRearm.Target target = PersistentBatchRearm.parse(command);
            if (!isPersistentBatchEnabled()) {
                passed = false;
                output = "常驻批量模式未启用（MC_TESTKIT_E2E_PERSISTENT_BATCH），忽略重指请求";
                getLogger().warning("[E2E] 收到重指请求但常驻批量未启用，已忽略 id=" + id);
            } else if (target == null) {
                passed = false;
                output = "重指命令格式应为：mc-testkit-rearm <newScenarioId> <resultFilePath>";
                getLogger().warning("[E2E] 重指请求参数不完整 id=" + id + " 命令=/" + command);
            } else {
                rearmScenario(requester, target.scenarioId, target.resultFilePath);
                passed = true;
                output = "已重指场景 -> " + target.scenarioId + "，结果文件 -> " + target.resultFilePath;
                getLogger().info("[E2E] console 命令完成 -> " + requester.getName() + " id=" + id
                    + " 命令=/" + command + " 结果=" + output);
                sendCommandDone(requester, McTestkitProtocol.commandDone(id, passed, output));
                return;
            }
            // 格式错误 / 未启用两条失败路径汇到统一回执
            if (output.length() > MAX_OUTPUT_CHARS) {
                output = output.substring(0, MAX_OUTPUT_CHARS) + "…（回执超出插件消息上限，已截断）";
            }
            getLogger().warning("[E2E] console 命令失败 -> " + requester.getName() + " id=" + id
                + " 命令=/" + command + " 结果=" + output);
            sendCommandDone(requester, McTestkitProtocol.commandDone(id, passed, output));
            return;
        }
        if (command.trim().isEmpty()) {
            passed = false;
            output = "命令为空";
        } else {
            // 收集命令往 sender 写的每一行；拿不到捕获通道时保持为空，此时只回执行结果说明
            java.util.List<String> captured = new java.util.ArrayList<>();
            CommandSender sender = commandFeedbackSender(captured);
            try {
                passed = getServer().dispatchCommand(sender, command);
                if (!passed) {
                    output = "命令未被服务端接受（未知命令或无控制台权限）";
                } else if (captured.isEmpty()) {
                    output = "命令已被服务端接受并执行";
                } else {
                    output = String.join(" | ", captured);
                }
            } catch (RuntimeException e) {
                // 命令执行体自己抛出的异常：必须带上类型与消息，否则「失败」二字对排查毫无帮助
                passed = false;
                output = "命令执行时抛出 " + e.getClass().getSimpleName() + "：" + e.getMessage();
            }
        }
        // 超长输出会撞自定义 payload 的硬上限（超出即抛异常、回执发不出去），故截断并明说
        if (output.length() > MAX_OUTPUT_CHARS) {
            output = output.substring(0, MAX_OUTPUT_CHARS) + "…（回执超出插件消息上限，已截断）";
        }
        if (passed) {
            getLogger().info("[E2E] console 命令完成 -> " + requester.getName() + " id=" + id
                + " 命令=/" + command + " 结果=" + output);
        } else {
            getLogger().warning("[E2E] console 命令失败 -> " + requester.getName() + " id=" + id
                + " 命令=/" + command + " 结果=" + output);
        }
        sendCommandDone(requester, McTestkitProtocol.commandDone(id, passed, output));
    }

    /**
     * 取一个能把命令输出回传的 sender；拿不到就退回真实 console sender。
     *
     * <p>走 Paper 的 {@code Server#createCommandSender(Consumer)}：它返回
     * {@code FeedbackForwardingSender}，命令写的每一行都会转给这个消费者。用反射调用有两个
     * 硬理由，缺一不可：
     *
     * <ol>
     *   <li><b>版本兼容</b>：该方法在 Paper 1.16+ 才有，纯 Spigot / 更早的 Paper 上没有。
     *       直接调用会在这些服务端上抛 {@code NoSuchMethodError}，把「降级」变成「崩溃」。</li>
     *   <li><b>Java 8 字节码</b>：harness-core 编译目标是 Java 8 且跨 1.7.10–1.21 运行，
     *       编译期不假设该方法存在更安全。</li>
     * </ol>
     *
     * <p>消费者收到的 {@code Component} 转成纯文本再收集：回执是给断言与日志看的，
     * 保留颜色码会让「输出里到底写了什么」更难读。
     *
     * @param captured 收集命令输出的列表（按服务端调用顺序）
     * @return 能捕获输出的 sender；该服务端不支持时返回真实 console sender（此时列表保持为空）
     */
    private CommandSender commandFeedbackSender(final java.util.List<String> captured) {
        CommandSender console = getServer().getConsoleSender();
        try {
            java.lang.reflect.Method create = getServer().getClass()
                .getMethod("createCommandSender", java.util.function.Consumer.class);
            Object sender = create.invoke(getServer(), new java.util.function.Consumer<Object>() {
                @Override
                public void accept(Object component) {
                    String text = componentText(component);
                    if (text != null && !text.trim().isEmpty()) {
                        captured.add(text.trim());
                    }
                }
            });
            if (sender instanceof CommandSender) {
                return (CommandSender) sender;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            // 该方法不存在（纯 Spigot / 老 Paper）或签名不同：降级到 console sender，
            // 命令照常执行，只是拿不到业务输出。不告警——这是预期内的版本差异，不是故障。
        }
        return console;
    }

    /**
     * 把 Adventure {@code Component} 转成不带颜色码的纯文本。
     *
     * <p>同样用反射：harness-core 不能编译期依赖 Adventure（旧服务端没有），
     * 而 {@code PlainTextComponentSerializer} 在 Paper 各版本上都在。
     *
     * @param component Adventure 组件
     * @return 纯文本；转换失败时返回 {@code null}（调用方会跳过这一行）
     */
    private String componentText(Object component) {
        if (component == null) {
            return null;
        }
        try {
            Class<?> serializerClass =
                Class.forName("net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer");
            Object serializer = serializerClass.getMethod("plainText").invoke(null);
            Object text = serializerClass.getMethod("serialize", Class.forName("net.kyori.adventure.text.Component"))
                .invoke(serializer, component);
            return text == null ? null : text.toString();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    /**
     * 经命令通道把回执发回请求者。
     *
     * <p>单个玩家发、不广播：控制流量只该走触发-应答这一条点对点的边。
     * 发送失败（玩家已离线 / 通道未注册）只记日志——此时回执无处可去，机器人侧会按超时收场。
     */
    private void sendCommandDone(Player requester, String message) {
        try {
            if (!requester.isOnline()) {
                getLogger().warning("[E2E] 命令回执无处发送，触发者已离线：" + message);
                return;
            }
            requester.sendPluginMessage(this, McTestkitProtocol.COMMAND_CHANNEL, message.getBytes(CHANNEL_CHARSET));
        } catch (RuntimeException e) {
            getLogger().warning("[E2E] 发送命令回执失败（" + e.getClass().getSimpleName() + "）：" + e.getMessage());
        }
    }

    /** 延迟在主线程 / 全局区域执行（Folia 走 GlobalRegionScheduler.runDelayed，否则 Bukkit runTaskLater）。 */
    protected final void runLater(long delayTicks, Runnable task) {
        Object folia = resolveFoliaScheduler();
        if (folia != null) {
            // GlobalRegionScheduler.runDelayed(Plugin, Consumer<ScheduledTask>, long)；delay 须 >= 1
            invokeScheduler(folia, "runDelayed", this, (Consumer<Object>) ignored -> task.run(), Math.max(1L, delayTicks));
        } else {
            getServer().getScheduler().runTaskLater(this, task, delayTicks);
        }
    }

    /**
     * 异步执行一段任务（不占主线程 / 区域线程）。
     *
     * <p><b>为什么不直接 {@code getServer().getScheduler().runTaskAsynchronously(...)}</b>：
     * Folia 没有 {@code BukkitScheduler}。该类在 Paper/Spigot 存在，但在 Folia 上取调度器会抛
     * {@code UnsupportedOperationException}——而本插件在 {@code plugin.yml} 里声明了
     * {@code folia-supported: true}，Folia 会真的加载它。
     *
     * <p>抛点在调度器回调的 lambda 内，异常被区域线程吞进日志：调用方（异步断言）因此
     * 一次 {@code fail()} 都走不到，外部只表现为「断言永远超时」，与真正的失败原因毫无关系。
     *
     * <p>故这里按运行时选路：Folia 走 {@code AsyncScheduler.runNow}，否则回退 Bukkit。
     * <b>两条路都包在同一个 try 里</b>——只要调度器投递失败（反射签名对不上、Folia 版本差异
     * 导致链接失败、拿不到 BukkitScheduler 等），一律退回独立线程，保证任务仍会执行。
     * 静默不执行会让结论永远不出现，那是这里最不能接受的失败形态。
     */
    protected final void runAsync(Runnable task) {
        Object folia = resolveFoliaAsyncScheduler();
        try {
            if (folia != null) {
                // AsyncScheduler.runNow(Plugin, Consumer<ScheduledTask>)
                invokeScheduler(folia, "runNow", this, (Consumer<Object>) ignored -> task.run());
            } else {
                getServer().getScheduler().runTaskAsynchronously(this, task);
            }
            return;
        } catch (RuntimeException | LinkageError e) {
            // 两条路都要兜底，不能只兜 Bukkit 那条。
            //
            // 反射分支的失败形态尤其隐蔽：invokeScheduler 在方法签名对不上时抛
            // IllegalStateException，而它若在 try 之外就会一路抛给调用方——对异步断言而言，
            // 抛点落在聊天事件处理器里，区域线程 / 事件总线只会把它记进日志，断言体一次都不执行，
            // 也就一次 fail() 都不会走，外部看到的仍然只有「断言永远超时」。
            //
            // LinkageError 同样要接：Folia 版本差异可能让 AsyncScheduler 的方法在链接期就失败
            // （NoSuchMethodError / NoClassDefFoundError），它不是 Exception。
            getLogger().warning("[E2E] 无法通过服务端调度器异步执行，改用独立线程："
                + e.getClass().getSimpleName() + "：" + e.getMessage());
            AsyncThreadFallback.run(task);
        }
    }

    /** 立即在主线程 / 全局区域执行（Folia 走 GlobalRegionScheduler.run，否则 Bukkit runTask）。 */
    protected final void runOnMainThread(Runnable task) {
        Object folia = resolveFoliaScheduler();
        if (folia != null) {
            // GlobalRegionScheduler.run(Plugin, Consumer<ScheduledTask>)
            invokeScheduler(folia, "run", this, (Consumer<Object>) ignored -> task.run());
        } else {
            getServer().getScheduler().runTask(this, task);
        }
    }

    /**
     * 把任务投递到<b>某个世界的归属线程</b>（Folia 上是该世界的区域线程，Paper 上是主线程）。
     *
     * <h2>为什么需要它（而不是直接用 {@link #runOnMainThread}）</h2>
     *
     * Folia 上"全局区域"和"某世界的区域"是两个不同的执行上下文。
     * 对世界做写入类操作（{@code World#save()}、读写区块/实体状态）必须在该世界的区域线程上，
     * 否则要么抛线程检查异常，要么直接拿到 {@code null}：
     *
     * <pre>
     * NullPointerException: Cannot read field "regioniser" because the return value of
     * "io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion()" is null
     * </pre>
     *
     * <p>这条异常真机出现过：桩在全局区域线程上调 {@code World#save()}，Paper 上正常，
     * Folia 上直接空指针。而它看起来像"桩写错了"，本质是**调度上下文用错了**。
     *
     * @param world 目标世界
     * @param task  要在该世界归属线程执行的任务
     */
    protected final void runOnWorldThread(org.bukkit.World world, Runnable task) {
        Object regionScheduler = resolveRegionScheduler();
        if (regionScheduler != null) {
            // 用 `execute(Plugin, Location, Runnable)`，不用 `run(Plugin, World, Consumer)`。
            //
            // 三条实测理由（folia-api 1.20.1 的真实签名，已用 javap 核对）：
            // 1. `execute` 是接口的**抽象方法**，`run(Plugin, World, …)` 只是 default 方法；
            //    `Class#getMethod` 在实现类上找 default 接口方法会落空。
            // 2. `run` 的抽象形态要求区块坐标 `(Plugin, World, int, int, Consumer)`，
            //    而这里表达的是"在某世界的线程上跑一下"，没有特定区块。
            // 3. `execute` 直接收 `Runnable`，不需要再包一层 Consumer。
            //
            // Location 取世界出生点：`execute(Plugin, Location, Runnable)` 会按该位置
            // 解析出所属区域，正是我们要的那条线程。
            invokeScheduler(regionScheduler, "execute", this, world.getSpawnLocation(), task);
        } else {
            // Paper：世界操作本来就在主线程，等价于直接投递。
            runOnMainThread(task);
        }
    }

    /**
     * 取区域调度器（仅 Folia 非 null）。
     *
     * <p>反射获取，编译期不依赖 Folia 专有类——桩要能同时跑在两种服务端上。
     *
     * @return 区域调度器；非 Folia 返回 {@code null}
     */
    private Object resolveRegionScheduler() {
        if (resolveFoliaScheduler() == null) {
            return null;
        }
        try {
            Object server = getServer();
            java.lang.reflect.Method m = server.getClass().getMethod("getRegionScheduler");
            return m.invoke(server);
        } catch (ReflectiveOperationException e) {
            getLogger().warning("[E2E] 取不到 RegionScheduler：" + e.getMessage());
            return null;
        }
    }

    /**
     * 判定后到关服之间等待多久（ticks）。
     *
     * <p><b>为什么需要这个空隙</b>：结果文件写出与关服是两件事，而机器人 / 消费方可能还要读最后的
     * 聊天回执（例如 {@code E2E_ASSERT_DONE}）。立刻关服会让「已写入的结论」发不出去，表现为对端超时。
     *
     * <p>默认 20 ticks（1 秒）。桩若有 {@code shutdown-delay-ticks} 之类的配置项，覆盖本方法返回它即可——
     * 基类不读配置文件（它属于通用胶水层，不认识各桩的配置结构）。
     *
     * @return 延迟 ticks；返回 0 或缺省时按默认值处理，不会真的「零延迟但仍走一次调度」
     */
    protected long shutdownDelayTicks() {
        return DEFAULT_SHUTDOWN_DELAY_TICKS;
    }

    /** 默认的判定后关服延迟（ticks），1 秒。 */
    protected static final long DEFAULT_SHUTDOWN_DELAY_TICKS = 20L;

    private void finish(String status, String message, Map<String, String> details) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        if (McTestkitResultWriter.STATUS_PASS.equals(status)) {
            getLogger().info("[E2E][PASS] " + message);
        } else {
            getLogger().severe("[E2E][FAIL] " + message);
        }
        try {
            new McTestkitResultWriter(resultFile).write(status, message, details);
        } catch (RuntimeException e) {
            // 结果文件是测试结论唯一真源，写失败必须出声（但不再抛给 onEnable 链路，避免掩盖场景本身）
            getLogger().severe("写入 E2E 结果文件失败：" + e.getMessage());
        }
        // 结论写入之后再留一段空隙：立刻收尾会让末尾回执发不出去，对端只能等到超时。
        // 延迟 <= 0 视为「不留空隙」，直接收尾（由配置方显式选择）。
        long delay = shutdownDelayTicks();
        if (isPersistentBatchEnabled()) {
            // 常驻批量模式：结论已落盘，不关服——复位幂等门待命，让同一进程接着判定下一个场景。
            // 同样留空隙再复位：回执（E2E_ASSERT_DONE）要先发出去，复位不能抢在它前面。
            getLogger().info("[E2E] 常驻批量模式：结论已写，桩复位待命（不关服），场景=" + scenarioId);
            if (delay <= 0) {
                runOnMainThread(this::resetForNextScenario);
            } else {
                runLater(delay, this::resetForNextScenario);
            }
            return;
        }
        // 每场景起停车道（默认）：行为保持原样，判定后延迟关服。
        if (delay <= 0) {
            runOnMainThread(() -> getServer().shutdown());
        } else {
            runLater(delay, () -> getServer().shutdown());
        }
    }

    /**
     * 判定落盘后复位桩，待命下一个场景（常驻批量模式的核心）。
     *
     * <p>这是「常驻批量复用」地基的关键动作：一次判定写完结果文件后，
     * 把单次幂等门 {@link #finished} 复位为 false、清空触发者引用，
     * 让同一个服务端进程能接着判定下一个场景——而不是像普通车道那样一判定就关服。
     *
     * <p>幂等门复位后，下一次 {@link #pass}/{@link #fail} 会重新经 CAS 进入判定收尾，
     * 写出<b>新的</b>结果文件（此时 {@link #resultFile} 通常已被 {@link #rearmScenario} 重指）。
     */
    protected void resetForNextScenario() {
        finished.set(false);
        assertionCaller = null;
        getLogger().info("[E2E] 常驻批量：桩已复位待命（幂等门已松开），场景=" + scenarioId);
    }

    /**
     * 运行期重指场景与结果文件（常驻批量模式的运行期通道接缝）。
     *
     * <p>把 {@link #scenarioId} 切到新场景、{@link #resultFile} 切到新路径，
     * 让下一次判定的结论写到<b>新场景自己的</b>结果文件，而不会串到上一场景的文件里。
     *
     * <h2>复位与重指绑定</h2>
     *
     * rearm 的语义就是「上一场景已终结，准备下一场景」——因此方法开头就内联
     * {@link #resetForNextScenario()} 复位幂等门，而不是等消费方自己记得调。
     * 编排不变量保证了安全性：rearm 到达时上一场景 {@code finish()} 已完成
     * （结果文件已写出），编排只认文件出现才推进循环，故此处复位不会抹掉在途判定。
     *
     * <p>与 {@code finish()} 里延迟调度的 {@code resetForNextScenario} 是幂等重叠：
     * {@code finished.set(false)} 重复执行无害。但内联复位<b>结构性消除了一个竞态</b>：
     * 否则 bot N+1 的断言可能抢在 {@code finish()} 延迟调度的复位之前到达，
     * 被仍是 true 的 finished 门挡死、静默忽略——表象是「断言永远超时」，
     * 而真实原因（竞态）被埋得干干净净。
     *
     * @param requester         触发 rearm 的 bot 玩家（{@code null} 表示无触发者，如测试直调）
     * @param newScenarioId     新场景 id
     * @param newResultFilePath 新结果文件绝对路径
     */
    protected void rearmScenario(Player requester, String newScenarioId, String newResultFilePath) {
        // 复位与重指绑定：rearm 即「上一场景终结」，幂等门必须在切字段之前松开，
        // 否则切完字段后新场景的第一条断言就会被旧门挡住。
        resetForNextScenario();
        String old = this.scenarioId;
        this.scenarioId = newScenarioId;
        this.resultFile = new File(newResultFilePath);
        getLogger().info("[E2E] 常驻批量：重指场景 " + old + " -> " + newScenarioId
            + "，结果文件 -> " + newResultFilePath);
        onScenarioRearmed(requester, newScenarioId);
    }

    /**
     * 场景重指完成后的每场景引导钩子（常驻批量模式）。
     *
     * <p>默认空实现。消费方覆盖它做 per-scenario bootstrap：装备发放、READY 重发、
     * 超时 arm 等每场景初始化。携带 {@code requester} 是因为 READY 可直接发给它——
     * 它是触发本次 rearm 的 bot 玩家，正是需要知道「桩已备好」的那一方。
     *
     * <p>调用时机：{@link #rearmScenario(Player, String, String)} 成功执行后、回执发送前。
     * 此刻场景 id 与结果文件已切换、幂等门已复位，桩处于「待命下一场景」的干净状态。
     *
     * @param requester     触发 rearm 的 bot 玩家（可能为 {@code null}）
     * @param newScenarioId 重指到的新场景 id
     */
    protected void onScenarioRearmed(Player requester, String newScenarioId) {
        // 默认空实现：消费方按需覆盖
    }

    /** 反射解析 Folia 全局区域调度器；非 Folia（Paper）返回 null。 */
    private Object resolveFoliaScheduler() {
        Object cached = foliaGlobalScheduler;
        if (cached != null) {
            return cached;
        }
        try {
            // RegionizedServer 是 Folia 专有类：存在即判定为 Folia 运行时（Paper 无此类）
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            Object resolved = Bukkit.getServer().getClass().getMethod("getGlobalRegionScheduler").invoke(Bukkit.getServer());
            foliaGlobalScheduler = resolved;
            return resolved;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 反射解析 Folia 的 {@code AsyncScheduler}；非 Folia（Paper）返回 null。
     *
     * <p>与 {@link #resolveFoliaScheduler()} 分开解析：两者是不同的调度器对象
     * （{@code GlobalRegionScheduler} 跑主线程 / 全局区域，{@code AsyncScheduler} 跑异步），
     * 不能共用一个缓存字段，否则异步任务会被塞进主线程调度器而卡住 tick。
     *
     * <p>缓存一个哨兵值区分「已确认非 Folia」与「还没查过」，避免每次调用都走一遍反射。
     */
    private Object resolveFoliaAsyncScheduler() {
        Object cached = foliaAsyncScheduler;
        if (cached != null) {
            return cached == NOT_FOLIA ? null : cached;
        }
        try {
            // RegionizedServer 是 Folia 专有类：存在即判定为 Folia 运行时（Paper 无此类）
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            Object resolved = Bukkit.getServer().getClass().getMethod("getAsyncScheduler").invoke(Bukkit.getServer());
            foliaAsyncScheduler = resolved;
            return resolved;
        } catch (Throwable ignored) {
            foliaAsyncScheduler = NOT_FOLIA;
            return null;
        }
    }

    /** {@link #resolveFoliaAsyncScheduler()} 的「确认非 Folia」哨兵（与「还没查过」区分开）。 */
    private static final Object NOT_FOLIA = new Object();

    /** 反射调用 Folia 调度器方法（避免编译期依赖 Folia 专有类型）。 */
    private static void invokeScheduler(Object scheduler, String method, Object... args) {
        Class<?>[] paramTypes = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            Object arg = args[i];
            if (arg instanceof Plugin) {
                paramTypes[i] = Plugin.class;
            } else if (arg instanceof org.bukkit.Location) {
                // RegionScheduler.execute(Plugin, Location, Runnable) 的第二个参数。
                //
                // 漏掉这一支会让 Location 被当成 Consumer 去找签名，于是
                // `getMethod("execute", Plugin, Consumer, Consumer)` 永远找不到，
                // 报"反射调用 Folia 调度器失败"——而真正原因只是参数类型没覆盖到。
                paramTypes[i] = org.bukkit.Location.class;
            } else if (arg instanceof Runnable) {
                paramTypes[i] = Runnable.class;
            } else if (arg instanceof Long) {
                paramTypes[i] = Long.TYPE;
            } else {
                paramTypes[i] = Consumer.class;
            }
        }
        try {
            scheduler.getClass().getMethod(method, paramTypes).invoke(scheduler, args);
        } catch (Throwable t) {
            throw new IllegalStateException("反射调用 Folia 调度器失败：" + method, t);
        }
    }

    /**
     * 命令通道的入站监听器（FR-30，ADR-0027）：解出 {@code <id>:<command>} 并投主线程执行。
     *
     * <p>做成独立类而不是让基类直接实现 {@link PluginMessageListener}：基类已实现
     * {@link Listener}，两者方法签名无关但混在一起会让「注销时须传同一实例」这件事更难做对。
     */
    private final class CommandChannelListener implements PluginMessageListener {

        @Override
        public void onPluginMessageReceived(String channel, Player player, byte[] message) {
            // 先记一条到达日志：通道「收不到」是最难排查的故障（机器人侧只表现为超时），
            // 有这一行就能立刻区分「payload 没到」与「到了但解析/执行有问题」。
            getLogger().info("[E2E] 收到命令通道消息 channel=" + channel
                + " 来自=" + (player == null ? "<null>" : player.getName())
                + " 字节数=" + (message == null ? -1 : message.length));
            if (!McTestkitProtocol.COMMAND_CHANNEL.equals(channel)) {
                return;
            }
            // 载荷按 UTF-8 解码（与机器人侧 Buffer.from(text, 'utf8') 对齐）
            String payload = new String(message, CHANNEL_CHARSET);
            if (!commandChannelAuthorized(player, payload)) {
                return;
            }
            String id = McTestkitProtocol.commandRequestId(payload);
            String command = McTestkitProtocol.commandRequestBody(payload);
            if (id == null || command == null) {
                // 不是命令请求（或 id 缺失）：不猜、不执行，只记日志——
                // 静默忽略会让机器人侧一直等到超时，看不出是载荷格式不对
                getLogger().warning("[E2E] 收到无法解析的命令请求，已忽略");
                return;
            }
            // 回调多半在网络线程：命令会读写世界对象，必须切主线程（与 E2E_ASSERT 的线程约定一致）
            runOnMainThread(() -> runConsoleCommand(player, id, command));
        }

        /**
         * 命令通道鉴权（双闸，fail-closed）。
         *
         * <p>闸一（通道令牌）：{@code MC_TESTKIT_E2E_CMD_TOKEN} 未配置或请求令牌不符即拒绝——
         * 该通道命令以 console 身份执行（等价于控制台全权），绝不能裸奔；
         * 拒绝响应不含令牌，日志也不打印令牌值。
         *
         * <p>闸二（发送者名单）：令牌正确之外还要求发送者玩家名在
         * {@code MC_TESTKIT_E2E_CMD_SENDERS}（逗号分隔）内；名单缺失或为空时按「无 bot 场景」
         * 处理——console 命令此时没有合法来源，拒绝一切请求。
         *
         * @return true 才放行，false 已拒绝（回复/日志均已处理）
         */
        private boolean commandChannelAuthorized(Player player, String payload) {
            String expectedToken = McTestkitEnv.envOrNull(McTestkitEnv.CMD_TOKEN);
            String requestToken = McTestkitProtocol.commandRequestToken(payload);
            if (expectedToken == null || !expectedToken.equals(requestToken)) {
                // 不解析 id 段以外的内容——v1 帧的"第二个字段"其实是命令头，不能拿去发回执
                String rawId = McTestkitProtocol.commandRequestId(payload);
                getLogger().warning("[E2E] 拒绝命令请求：令牌未配置或不符"
                    + " 来自=" + (player == null ? "<null>" : player.getName()));
                if (rawId != null && requestToken != null && player != null) {
                    // v2 帧但令牌错：以 id 回执 FAIL，让机器人侧早死而不是等超时（回执不含令牌）
                    sendCommandDone(player,
                        McTestkitProtocol.commandDone(rawId, false, "command rejected: token mismatch"));
                }
                return false;
            }
            String senders = McTestkitEnv.envOrNull(McTestkitEnv.CMD_SENDERS);
            String sender = player == null ? null : player.getName();
            boolean allowed = false;
            if (senders != null && sender != null) {
                for (String name : senders.split(",")) {
                    if (name.trim().equals(sender)) {
                        allowed = true;
                        break;
                    }
                }
            }
            if (!allowed) {
                getLogger().warning("[E2E] 拒绝命令请求：发送者不在许可名单"
                    + " 来自=" + (player == null ? "<null>" : player.getName()));
                String rawId = McTestkitProtocol.commandRequestId(payload);
                if (rawId != null && player != null) {
                    sendCommandDone(player,
                        McTestkitProtocol.commandDone(rawId, false, "command rejected: sender not allowed"));
                }
                return false;
            }
            return true;
        }
    }
}
