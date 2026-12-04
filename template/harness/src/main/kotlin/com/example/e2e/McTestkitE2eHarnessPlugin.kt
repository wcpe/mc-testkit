package com.example.e2e

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.permissions.PermissionAttachment
import top.wcpe.mc.testkit.harness.McTestkitEnv
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin
import top.wcpe.mc.testkit.harness.McTestkitProtocol
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * mc-testkit E2E 桩插件骨架（照抄物，框架无关）。
 *
 * 继承共享协议胶水基类 [McTestkitHarnessPlugin]（共享胶水构件）：场景 / 结果文件 env 读取、
 * serve 空闲、结果原子写出 + 关服、Folia 兼容调度、E2E_READY 控制消息——这些不再在此重复。
 *
 * 本类只保留**业务与示例场景**：
 * 1. 入服玩家装备：清背包、给一个示例授权位（演示 PermissionAttachment 模式）；
 * 2. 内置示例场景（smoke / example-bot / cross-server / continuous-stress / multi-bot / crash-takeover / quit-reconnect）；
 * 3. 判定收尾经基类 [pass] / [fail] 完成。
 *
 * 扩展自己的场景：在 [ScenarioName] 加 id → 在 [dispatchScenario] 加分支 → 写驱动 / 判定逻辑。
 */
class McTestkitE2eHarnessPlugin : McTestkitHarnessPlugin(), Listener {

    /** 业务配置（超时窗口；协议部分由基类处理）。 */
    private lateinit var harnessConfig: HarnessConfig

    /**
     * 本次场景：编排 env 下发优先，回退 config.yml 的 scenario（默认 smoke）。
     *
     * 由 [onHarnessEnabled] 在启动期解析并填入（失败即判 FAIL，见 [resolveScenarioOrFail]）。
     * 保留惰性回退只是为了兜住「bootstrap 前就被其他路径读到」的极端情形，正常路径不会走到。
     */
    private var resolvedScenario: ScenarioName? = null

    private val scenario: ScenarioName
        get() = resolvedScenario
            ?: ScenarioName.from(
                McTestkitEnv.scenarioIdOrNull() ?: config.getString("scenario", ScenarioName.SMOKE.id)!!,
            )

    /** 场景是否已开始驱动（首个玩家触发，幂等门）。 */
    private val started = AtomicBoolean(false)

    /** 是否已发过就绪信号（幂等门）。 */
    private val readySignalSent = AtomicBoolean(false)

    /** 为每个被装备玩家挂的授权附件，退出时移除，避免泄漏。 */
    private val permissionAttachments = ConcurrentHashMap<UUID, PermissionAttachment>()

    // ── 持续压测场景（压测编排）状态 ──
    /** 各 bot 玩家上报的压测摘要（玩家名 → E2E_STRESS_RESULT 载荷）。 */
    private val stressResults = ConcurrentHashMap<String, String>()

    /** 压测是否已聚合收尾（幂等门）。 */
    private val stressFinalized = AtomicBoolean(false)

    /** 压测计时是否已开始（首个 bot 加入 CAS，避免多 bot 重复挂计时）。 */
    private val stressClockStarted = AtomicBoolean(false)

    // ── 单场景多 bot 场景（单场景多 bot）状态 ──
    /** 已入服的各 bot 玩家名（多 bot 各唯一 username，单场景多 bot）。 */
    private val multiBotJoined: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 多 bot settle 计时是否已开始（首个 bot 加入 CAS）。 */
    private val multiBotClockStarted = AtomicBoolean(false)

    /** 多 bot 是否已聚合收尾（幂等门）。 */
    private val multiBotFinalized = AtomicBoolean(false)

    // ── 受控重连场景（quit → 离场 ≥N 秒 → 同身份重进）三态观测状态机 ──
    // 状态机迁移：FIRST_JOIN（首进采样）→ QUIT_SEEN（quit 瞬间采样 + 挂中段采样）→
    // REJOINED（重进终采 + 算离场窗口）→ 收 REJOINED 标记落判定。各字段只在主线程事件 / 调度回调里写，
    // 但聊天事件是异步线程，读侧统一走 volatile / 原子引用。
    /** 首次入服采到的身份样本（quit 瞬间 / 重进后两态都与它比对同身份）。 */
    @Volatile private var quitReconnectFirstJoin: QuitReconnectJoinSample? = null

    /** quit 瞬间样本：事件触发墙钟时刻（结果明细展示；时长判定用单调钟，避免校时扰动）。 */
    @Volatile private var quitReconnectQuitAtMs: Long? = null

    /** quit 瞬间的单调钟读数（纳秒；只用于算离场窗口，不做墙钟展示）。 */
    @Volatile private var quitReconnectQuitMonotonicNs: Long? = null

    /** 离场期中段采样是否已挂（幂等门，防多次 quit 事件重复挂调度）。 */
    private val quitReconnectMidSampleArmed = AtomicBoolean(false)

    /** 离场期中段样本：记录窗口过半时该身份是否仍离线；只作观测证据，硬判定由重进终采的精确计时完成。 */
    @Volatile private var quitReconnectMidSample: String? = null

    /** 重进样本（第二次 join）：记录重进墙钟时刻用于结果明细。 */
    @Volatile private var quitReconnectRejoinAtMs: Long? = null

    /** 重进瞬间的单调钟读数（纳秒；与 quit 单调钟读数相减得真实离场窗口）。 */
    @Volatile private var quitReconnectRejoinMonotonicNs: Long? = null

    /**
     * 业务启动钩子（基类已处理协议准备）：先解析场景 id，失败即判 FAIL，再延迟少量 tick bootstrap。
     *
     * **为什么要在这里就解析场景并落 FAIL**：`scenario` 是惰性求值，首次访问发生在
     * `bootstrapScenario()`——那是调度器任务的 lambda 内。DSL 里的 `scenario("...")` 与桩的
     * `ScenarioName` 对不上时，`ScenarioName.from` 会抛 `IllegalStateException`，而该异常在 lambda 内
     * 只进服务端日志、玩家看不到，**结果文件永远不会写出**。
     *
     * 于是编排干等到 resultTimeoutSeconds（默认 600s）才报「桩未写出结果 / 桩可能未正常收尾」，
     * 把排查方向彻底带偏——真实原因是场景 id 对不上，与「没写出结果」毫无关系。
     *
     * 提前解析后，错误立刻变成一条明确的中文 FAIL：谁跟谁不一致、可选值有哪些。
     */
    override fun onHarnessEnabled() {
        harnessConfig = HarnessConfig.from(config)
        // 先解析场景：id 对不上时立刻判 FAIL，而不是让它在调度器 lambda 里静默吞掉
        val resolved = resolveScenarioOrFail() ?: return
        resolvedScenario = resolved
        // 延迟少量 tick 再 bootstrap，给被测插件留出 onEnable 完成的时间
        runLater(BOOTSTRAP_DELAY_TICKS) { bootstrapScenario() }
    }

    /**
     * 判定后到关服的空隙，取 config.yml 的 `shutdown-delay-ticks`。
     *
     * 基类不读配置文件（它是通用胶水层），故由本桩把配置值交给它。这个空隙不是装饰：
     * 结论写进结果文件之后，机器人 / 消费方可能还在等末尾的聊天回执（如 `E2E_ASSERT_DONE`），
     * 立刻关服会让已经写好的结论发不出去，对端只能等到超时。
     */
    override fun shutdownDelayTicks(): Long = harnessConfig.shutdownDelayTicks

    /**
     * 解析本次场景 id；失败时写 FAIL 结果文件并返回 null。
     *
     * 报错要同时给出「DSL 传了什么」与「桩认识哪些」——只写「未知场景」的话，
     * 消费方仍然得去翻两处源码对照。
     */
    private fun resolveScenarioOrFail(): ScenarioName? {
        // `config.getString` 的返回值是 String?：配置里显式写了 null / 空值、或键被删掉时，
        // 默认值不一定生效。这里显式兜底到 SMOKE，避免把一个可空值直接喂给要求非空的 from()。
        val id = McTestkitEnv.scenarioIdOrNull()
            ?: config.getString("scenario")?.takeIf { it.isNotBlank() }
            ?: ScenarioName.SMOKE.id
        return try {
            ScenarioName.from(id)
        } catch (ex: IllegalStateException) {
            val known = ScenarioName.entries.joinToString("、") { it.id }
            fail(
                "桩无法识别本次场景「$id」，与 DSL 的 scenario(\"...\") 不一致。" +
                    "请让两处 id 保持一致；本桩认识的场景：$known。" +
                    "（原始错误：${ex.message}）",
            )
            null
        }
    }

    /** 场景启动：无机器人的 smoke 直接判定；需要玩家的场景挂等待超时。 */
    private fun bootstrapScenario() {
        when (scenario) {
            ScenarioName.SMOKE, ScenarioName.BROKER_MESSAGING -> runSmokeScenario()
            ScenarioName.CONTINUOUS_STRESS -> {
                // 压测计时在「首个 bot 加入」时启动（见 onPlayerJoin）；此处只挂「迟迟无 bot」失败兜底
                logger.info("[E2E] 持续压测场景，等待首个 bot 加入后开始 ${harnessConfig.stressDurationSeconds}s 计时")
                runLater(harnessConfig.waitForPlayerSeconds * TICKS_PER_SECOND) {
                    if (!stressClockStarted.get() && !isFinished()) {
                        fail("持续压测等待首个 bot 加入超时，场景=${scenario.id}")
                    }
                }
            }
            ScenarioName.MULTI_BOT -> {
                // settle 计时在「首个 bot 加入」时启动（见 onPlayerJoin）；此处只挂「迟迟无 bot」失败兜底
                logger.info("[E2E] 单场景多 bot，等待各 bot 入服后 settle 聚合")
                runLater(harnessConfig.waitForPlayerSeconds * TICKS_PER_SECOND) {
                    if (!multiBotClockStarted.get() && !isFinished()) {
                        fail("单场景多 bot 等待首个 bot 加入超时，场景=${scenario.id}")
                    }
                }
            }
            ScenarioName.QUIT_RECONNECT -> {
                // 首进采样在「首个 bot 加入」时发生（见 onPlayerJoin 前置分支，不走单次 started 门）；
                // 此处只挂「迟迟无 bot」失败兜底——判据是首进样本是否已采到，而非 started 门
                logger.info("[E2E] 受控重连场景，等待首个 bot 入服（首进采样）")
                runLater(harnessConfig.waitForPlayerSeconds * TICKS_PER_SECOND) {
                    if (quitReconnectFirstJoin == null && !isFinished()) {
                        fail("受控重连场景等待首个 bot 加入超时，场景=${scenario.id}")
                    }
                }
            }
            else -> {
                logger.info("[E2E] 场景 ${scenario.id} 等待首个玩家加入，超时 ${harnessConfig.waitForPlayerSeconds}s")
                runLater(harnessConfig.waitForPlayerSeconds * TICKS_PER_SECOND) {
                    if (!started.get() && !isFinished()) {
                        fail("等待玩家加入超时，场景=${scenario.id}")
                    }
                }
            }
        }
    }

    /**
     * 烟雾场景：无机器人，仅校验桩自身与被测插件已就绪。
     *
     * 通用骨架只校验「服务端已起、桩已启用」。消费方可在此追加对被测插件的就绪校验，
     * 例如 `server.pluginManager.getPlugin("YourPlugin")?.isEnabled == true`。
     */
    private fun runSmokeScenario() {
        pass(
            "桩插件已就绪，真实服务端启动烟雾场景通过",
            // backendName 来自编排下发的 MC_TESTKIT_E2E_BACKEND_NAME（每后端身份注入）：演示消费方如何取本后端声明名做 per-backend 身份
            mapOf("server" to Bukkit.getServer().name, "backendName" to harnessBackendName()),
        )
    }

    @EventHandler
    fun onPlayerJoin(event: PlayerJoinEvent) {
        // 持续压测：每个 bot 都装备 + 发就绪信号（不走单次 started 门）；首个 bot 加入起计时
        if (scenario == ScenarioName.CONTINUOUS_STRESS) {
            if (stressFinalized.get()) {
                return
            }
            prepareContinuousStressBot(event.player)
            if (stressClockStarted.compareAndSet(false, true)) {
                logger.info("[E2E] 首个压测 bot 已加入，开始 ${harnessConfig.stressDurationSeconds}s 计时")
                runLater(harnessConfig.stressDurationSeconds * TICKS_PER_SECOND) { finalizeContinuousStress() }
            }
            return
        }
        // 单场景多 bot：每个 bot 都装备 + 发就绪信号（不走单次 started 门）；首个 bot 加入起 settle 计时
        if (scenario == ScenarioName.MULTI_BOT) {
            if (multiBotFinalized.get()) {
                return
            }
            prepareTestPlayer(event.player)
            multiBotJoined.add(event.player.name)
            sendControlMessage(event.player, McTestkitProtocol.readyMessage(scenario.id))
            if (multiBotClockStarted.compareAndSet(false, true)) {
                logger.info("[E2E] 首个多 bot 已加入，${MULTI_BOT_SETTLE_SECONDS}s settle 窗口后聚合判定")
                runLater(MULTI_BOT_SETTLE_SECONDS * TICKS_PER_SECOND) { finalizeMultiBot() }
            }
            return
        }
        // 受控重连：同一玩家会入服两次（首进 / 重进），不走单次 started 门，按三态状态机处理
        if (scenario == ScenarioName.QUIT_RECONNECT) {
            if (!isFinished()) {
                handleQuitReconnectJoin(event.player)
            }
            return
        }
        if (isFinished()) {
            return
        }
        // 单次场景门：只让首个入服玩家触发驱动
        if (!started.compareAndSet(false, true)) {
            return
        }
        logger.info("[E2E] 使用玩家 ${event.player.name} 执行场景 ${scenario.id}")
        dispatchScenario(event.player)
    }

    /** 场景派发表：通用骨架演示 example-bot 与 cross-server（集群）；消费方在此加自己的场景分支。 */
    private fun dispatchScenario(player: Player) {
        when (scenario) {
            ScenarioName.EXAMPLE_BOT -> prepareExampleBotScenario(player)
            ScenarioName.CROSS_SERVER -> prepareCrossServerScenario(player)
            ScenarioName.CRASH_TAKEOVER -> prepareCrashTakeoverScenario(player)
            ScenarioName.BOT_COMMAND -> prepareBotCommandScenario(player)
            // 持续压测 / 单场景多 bot / 受控重连在 onPlayerJoin 前置分支处理（不走单次 started 门），不到此
            ScenarioName.CONTINUOUS_STRESS -> Unit
            ScenarioName.MULTI_BOT -> Unit
            ScenarioName.QUIT_RECONNECT -> Unit
            // serve 持久手测在基类 onEnable 已短路（桩空闲），不到此
            ScenarioName.SERVE -> Unit
            // smoke / broker-messaging 不经玩家驱动；其余场景由消费方补充分支
            ScenarioName.SMOKE -> Unit
            ScenarioName.BROKER_MESSAGING -> Unit
        }
    }

    /**
     * bot 命令通道自检场景（FR-29 / FR-30 / FR-31，ADR-0027）——**框架能力的实机验证**。
     *
     * 机器人会用 `execCommand` 以 console 身份执行若干命令，并用 `bot.chat` 以玩家身份执行需要 OP
     * 的命令。桩侧在这里只做一件事：装备玩家（**但不给 OP**，OP 由框架写 `ops.json` 保证）并发就绪
     * 信号，然后等机器人把两段验完，最后按结果文件判定。
     *
     * 判定不在这里做——机器人侧把结论经聊天标记回传（[BOT_COMMAND_PASS_MARKER] /
     * [BOT_COMMAND_FAIL_MARKER]），桩收到即落结论。这样「命令是否真的执行成功、输出是否真的拿到」
     * 由**发起方**判定，而不是由服务端自证。
     */
    private fun prepareBotCommandScenario(player: Player) {
        // 只清背包，不给权限附件：本场景验的就是「OP 由框架的 ops.json 提供」而非桩内授权
        player.inventory.clear()
        sendReadySignal(player)
        armScenarioTimeout()
    }

    /**
     * 跨服集群示例场景（集群编排，照抄物，刻意最薄）。
     *
     * 桩对称：每个后端的桩都「装备入服玩家 + 发就绪信号」，然后等机器人在**本服**发出「切换确认标记」。
     * 机器人经代理 `/server` 切到本服后发标记，桩收到即判 PASS（演示跨服切换链路通，含代理透传的玩家身份）。
     * 真实跨服数据一致性断言（共享库 / 缓存）由消费方在此替换为业务判定，并删掉这段示例。
     */
    private fun prepareCrossServerScenario(player: Player) {
        prepareTestPlayer(player)
        sendReadySignal(player)
        armScenarioTimeout()
    }

    /**
     * 崩溃接管 fallback 示例场景（崩溃接管，照抄物，刻意最薄）。
     *
     * 桩对称：每个后端的桩都「装备 + 发就绪信号 + 挂超时」，差异全在 [onPlayerChat]——
     * **默认后端**收到机器人发的 [TRIGGER_CRASH_MARKER] 即 [simulateCrash] 模拟宕机（不写结果）；
     * 机器人经代理 fallback 落到**存活后端**后发 [CLUSTER_ARRIVED_MARKER]，存活桩收到即判 PASS。
     * 只验**框架层** fallback 路由通；真实「存活服在归属租约 TTL 过期后接管上线」由消费方在存活桩查共享 DB 改判。
     */
    private fun prepareCrashTakeoverScenario(player: Player) {
        prepareTestPlayer(player)
        sendReadySignal(player)
        armScenarioTimeout()
    }

    /**
     * 受控重连示例场景（quit → 离场 ≥N 秒 → 同身份重进）——**框架能力的实机验证 + 三态观测消费方范式**。
     *
     * 三态观测状态机（判定权全在桩侧——只有服务端内部才看得见会话状态，bot 只负责离场再回来）：
     *
     * 1. **首进采样**：记录身份样本（用户名 / UUID / 入服时刻），装备 + 发 READY，bot 据此 quit；
     * 2. **quit 瞬间采样**：[onPlayerQuit] 记 quit 时刻，并按场景约定的离场窗口挂**中段采样**；
     * 3. **离场期中段采样**：窗口过半时看该身份是否**仍离线**（`Bukkit.getPlayer(uuid) == null`）——
     *    这是「离场窗口真的撑出来了」的服务端正证据（只观测写进明细，判定在第 4 步用精确计时做）。
     *    **注意采样点由服务端 tick 排程（`runLater`），低 TPS / 卡顿时可能晚于重进**：
     *    此时明细里记的是「online」且判定已由第 4 步落定，本样本**不能**当作离场期证据；
     * 4. **重进终采**：第二次 join 时比对 UUID（同身份）并算实际离场窗口 = 重进时刻 − quit 时刻，
     *    必须 ≥ 场景约定下界 [QUIT_RECONNECT_ABSENCE_MS]——提前重连（如内核延迟没生效，3s 缺省
     *    撑不出 30s 窗口）在此精确判负；通过后发第二个 READY，bot 据此回重进确认标记；
     * 5. 收重进确认标记后落 PASS，三态样本全部写进结果明细键。
     *
     * 薄示例只验**框架层**「离场窗口可撑出 + 同身份重进」；真实业务语义——离场期间会话租约
     * TTL 过期清场、重进后会话恢复还是重建——由消费方在三态采样点替换为对业务插件内部状态的断言。
     * **复制范式时注意**：中段样本目前只写明细、不进判定（模板刻意不押业务语义）；一旦把它换成
     * 业务读取（「离场期租约是否已清」这类），就必须把该样本**纳入判定**并处理「采样点晚于重进」
     * 的退化情形（如记 `sampledLate` 标记后重采样 / 直接判失败），否则样例通过≠离场期状态被验证过。
     */
    private fun handleQuitReconnectJoin(player: Player) {
        val firstJoin = quitReconnectFirstJoin
        if (firstJoin == null) {
            // 首进采样：记录身份样本（之后 quit / 重进两态都与它比对）
            quitReconnectFirstJoin = QuitReconnectJoinSample(
                name = player.name,
                uuid = player.uniqueId,
                atMs = System.currentTimeMillis(),
            )
            prepareTestPlayer(player)
            sendControlMessage(player, McTestkitProtocol.readyMessage(scenario.id))
            armScenarioTimeout()
            logger.info("[E2E][QUIT-RECONNECT] 首进采样完成：${player.name}（${player.uniqueId}），等待其主动离场")
            return
        }
        // 重进终采：同身份（UUID 一致）是硬判据——离线模式同用户名派生同 UUID，
        // 若此处不一致说明重进者根本不是同一人，后续一切会话恢复语义都无从谈起
        if (player.uniqueId != firstJoin.uuid) {
            fail(
                "受控重连场景重进者身份不符：首进 UUID=${firstJoin.uuid}（${firstJoin.name}），" +
                    "重进 UUID=${player.uniqueId}（${player.name}）——同身份重进不成立",
            )
            return
        }
        val rejoinMonotonicNs = System.nanoTime()
        quitReconnectRejoinMonotonicNs = rejoinMonotonicNs
        val rejoinAtMs = System.currentTimeMillis()
        quitReconnectRejoinAtMs = rejoinAtMs
        val quitAtMs = quitReconnectQuitAtMs
        val quitMonotonicNs = quitReconnectQuitMonotonicNs
        if (quitAtMs == null || quitMonotonicNs == null) {
            fail("受控重连场景状态机异常：未观测到 quit 事件就发生重进（状态迁移缺环）")
            return
        }
        val absenceMs = (rejoinMonotonicNs - quitMonotonicNs) / 1_000_000
        if (absenceMs < QUIT_RECONNECT_ABSENCE_MS) {
            fail(
                "受控重连场景离场窗口不足：实际 ${absenceMs}ms < 场景约定下界 ${QUIT_RECONNECT_ABSENCE_MS}ms。" +
                    "重连延迟未按 delayMs 撑出离场窗口（缺省仅 3000ms）——" +
                    "检查 bot 侧 reconnectOnDisconnect({ delayMs }) 是否传入、或内核版本是否 < 0.4.0",
            )
            return
        }
        // 重进身份与窗口都成立：发第二个 READY，bot 据此回重进确认标记（聊天），
        // 标记到达后才落最终判定——让「bot 视角也确认自己回来了」成为 PASS 的一环
        prepareTestPlayer(player)
        sendControlMessage(player, McTestkitProtocol.readyMessage(scenario.id))
        logger.info(
            "[E2E][QUIT-RECONNECT] 重进终采完成：同身份（${player.uniqueId}），" +
                "离场窗口 ${absenceMs}ms ≥ 下界 ${QUIT_RECONNECT_ABSENCE_MS}ms，等待重进确认标记",
        )
    }

    /**
     * 受控重连：quit 瞬间采样 + 挂离场期中段采样。
     *
     * 中段采样取窗口**过半**时点，只观测、不判定：过半时该身份仍离线是「离场窗口真的撑出来了」
     * 的服务端正证据，写进结果明细键。提前重连的判负不在此处做——重进终采的精确计时
     * （重进时刻 − quit 时刻 < 下界）比任何采样点都准，且必然先于中段采样落定
     * （在线即意味着重进已发生、重进即判负、isFinished 短路本采样）；消费方业务观测
     * （如「离场期内租约是否已过期清场」）替换的正是这个采样点的读取内容。
     */
    private fun handleQuitReconnectQuit(player: Player) {
        val firstJoin = quitReconnectFirstJoin ?: return
        if (player.uniqueId != firstJoin.uuid) {
            return
        }
        // 只认首次 quit：重进后场景收尾关服时玩家被断开还会再触发一次 quit，那不是离场样本
        if (quitReconnectQuitAtMs != null) {
            return
        }
        quitReconnectQuitMonotonicNs = System.nanoTime()
        quitReconnectQuitAtMs = System.currentTimeMillis()
        logger.info("[E2E][QUIT-RECONNECT] quit 瞬间采样：${player.name} 离场，挂离场期中段采样")
        if (quitReconnectMidSampleArmed.compareAndSet(false, true)) {
            val midSampleTicks = (QUIT_RECONNECT_ABSENCE_MS / 2 / 1000) * TICKS_PER_SECOND
            runLater(midSampleTicks) {
                if (isFinished()) {
                    return@runLater
                }
                val onlineNow = Bukkit.getPlayer(firstJoin.uuid) != null
                quitReconnectMidSample = if (onlineNow) {
                    "online（离场窗口过半时该身份已在线——或提前重连、或采样点因低 TPS 晚于重进，" +
                        "判负与否以重进终采的精确计时为准）"
                } else {
                    "offline（离场窗口过半时该身份仍离线，离场成立）"
                }
                logger.info("[E2E][QUIT-RECONNECT] 离场期中段采样：$quitReconnectMidSample")
            }
        }
    }

    /**
     * 受控重连最终判定：重进确认标记到达时三态样本须齐备，全部写进结果明细键。
     *
     * 判定升在主线程（聊天事件是异步线程，写结果 + 关服是主线程动作，基类调度处理）。
     * 若中段采样尚未触发（重连窗口过短、调度还没跑到），如实记「未采到」但不豁免已成立的判据——
     * 窗口下界断言在重进时已判过，这里的缺失只说明采样点排布，不洗白任何失败。
     */
    private fun finalizeQuitReconnect(rejoinedPlayer: Player) {
        val firstJoin = quitReconnectFirstJoin ?: return
        val quitAtMs = quitReconnectQuitAtMs ?: return
        val rejoinAtMs = quitReconnectRejoinAtMs ?: return
        val quitMonotonicNs = quitReconnectQuitMonotonicNs ?: return
        val rejoinMonotonicNs = quitReconnectRejoinMonotonicNs ?: return
        // 只认重进者本人发的标记：旁人（/别的 bot）发同字面量不构成确认
        if (rejoinedPlayer.uniqueId != firstJoin.uuid) {
            return
        }
        val absenceMs = (rejoinMonotonicNs - quitMonotonicNs) / 1_000_000
        runOnMainThread {
            pass(
                "受控重连场景通过：quit 后离场 ${absenceMs}ms（≥ 下界 ${QUIT_RECONNECT_ABSENCE_MS}ms）并以同身份重进",
                linkedMapOf(
                    "player" to firstJoin.name,
                    "uuid" to firstJoin.uuid.toString(),
                    "absenceMs" to absenceMs.toString(),
                    "absenceFloorMs" to QUIT_RECONNECT_ABSENCE_MS.toString(),
                    "stateAtFirstJoin" to "join=${firstJoin.atMs}（首进采样：身份登记）",
                    "stateAtQuit" to "quit=$quitAtMs（quit 瞬间采样：离场计时起点）",
                    "stateMidAbsence" to (quitReconnectMidSample ?: "（未采到：窗口过短或判定先于采样点落定）"),
                    "stateAfterRejoin" to "rejoin=$rejoinAtMs（重进终采：UUID 一致 = 同身份）",
                ),
            )
        }
    }

    /** 持续压测示例场景（压测编排，照抄物，刻意最薄）。
     *
     * 桩对称无角色：每个入服 bot 都装备 + 发就绪信号，bot 据此持续施压并到时上报 `E2E_STRESS_RESULT`；
     * 桩收集各 bot 摘要、到 duration 末由 [finalizeContinuousStress] 聚合写 PASS。**不做业务断言**——
     * 真实「不超卖」等不变量请在 [finalizeContinuousStress] 里查共享 DB / 缓存改判，并删掉这段无条件 PASS。
     */
    private fun prepareContinuousStressBot(player: Player) {
        prepareTestPlayer(player)
        // 每个 bot 都发 READY（N×M 个 bot 各需就绪信号，故不用单次 readySignalSent 门）
        sendControlMessage(player, McTestkitProtocol.readyMessage(scenario.id))
    }

    /** 持续压测收尾（duration 末，幂等）：聚合各 bot 上报摘要 + 写 PASS + 关服。 */
    private fun finalizeContinuousStress() {
        if (!stressFinalized.compareAndSet(false, true)) {
            return
        }
        val reportedBots = stressResults.size
        val onlineCount = Bukkit.getOnlinePlayers().size
        val details = linkedMapOf(
            "onlinePlayers" to onlineCount.toString(),
            "reportedBots" to reportedBots.toString(),
            "stressDurationSeconds" to harnessConfig.stressDurationSeconds.toString(),
        )
        stressResults.toSortedMap().forEach { (name, summary) -> details["bot.$name"] = summary }
        logger.info("[E2E][STRESS] 持续压测收尾：在线=$onlineCount 上报 bot 数=$reportedBots")
        // 薄示例：本服跑完压测即 PASS + 收集各 bot 摘要。真实「不超卖」等业务不变量请在此查共享 DB 改判。
        pass("持续压测场景收尾完成（示例：真实不变量请查共享 DB 断言）", details)
    }

    /**
     * 单场景多 bot settle 收尾（单场景多 bot，首个 bot 加入后 settle 窗口末，幂等）：聚合各 bot username + 写 PASS + 关服。
     *
     * 薄示例只校验「多个各唯一 username 的 bot 都入服」（演示 单场景多 bot 多进程身份注入 + 全回收的真机链路通），
     * 不做业务断言；唯一 username 的精确断言由 CI 步骤 grep 结果文件完成（不把期望数 N 硬塞进通用骨架）。
     */
    private fun finalizeMultiBot() {
        if (!multiBotFinalized.compareAndSet(false, true)) {
            return
        }
        val joined = multiBotJoined.toSortedSet()
        val details = linkedMapOf(
            "count" to joined.size.toString(),
            "joinedBots" to joined.joinToString(","),
        )
        logger.info("[E2E][MULTI-BOT] 多 bot 聚合：count=${joined.size} joinedBots=${joined.joinToString(",")}")
        pass("单场景多 bot 全部入服（示例：唯一 username 由 CI 断言）", details)
    }

    /**
     * 机器人驱动示例场景：装备玩家 → 发就绪信号 → 等机器人自行完成最小动作。
     *
     * 这里刻意做到最薄：只装备 + 发 READY + 挂超时，不点 GUI、不断言背包，
     * 避免把任何业务玩法固化进“通用”骨架。消费方按真实用例在此补驱动与判定。
     */
    private fun prepareExampleBotScenario(player: Player) {
        prepareTestPlayer(player)
        sendReadySignal(player)
        // 示例场景没有服务端侧的成功判据，统一用「机器人完成最小动作」的预期：
        // 直接挂一个较短的成功延时演示「桩判 PASS」的位置。真实场景应改为由
        // 业务事件 / 控制消息回报触发 pass，并删掉这段无条件 PASS。
        runLater(EXAMPLE_PASS_DELAY_TICKS) {
            if (!isFinished()) {
                pass(
                    "机器人驱动示例场景通过（示例：请替换为真实判定）",
                    mapOf("player" to player.name),
                )
            }
        }
        armScenarioTimeout()
    }

    /** 装备入服玩家：清背包 + 给一个示例授权位（演示 PermissionAttachment 用法）。 */
    private fun prepareTestPlayer(player: Player) {
        player.inventory.clear()
        val attachment = permissionAttachments.computeIfAbsent(player.uniqueId) {
            player.addAttachment(this)
        }
        // 示例授权：消费方按被测插件的真实权限节点替换 / 增补
        attachment.setPermission(EXAMPLE_PERMISSION, true)
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        permissionAttachments.remove(event.player.uniqueId)?.remove()
        if (scenario == ScenarioName.QUIT_RECONNECT && !isFinished()) {
            handleQuitReconnectQuit(event.player)
        }
    }

    /**
     * 跨服场景（集群编排）：收到机器人切到本服后发的「切换确认标记」（聊天）即判 PASS。
     *
     * 注：此处用 `AsyncPlayerChatEvent` 接收 bot 控制消息，在较新 Paper（1.19+）已弃用——示例以默认
     * `paper-api:1.20.1` 为准、可直接照抄；消费方若目标后端更高版本，可改用 `AsyncChatEvent`（Adventure
     * 组件，取文本经 `PlainTextComponentSerializer`）替代，控制协议字面量不变。
     */
    @EventHandler
    fun onPlayerChat(event: org.bukkit.event.player.AsyncPlayerChatEvent) {
        // 持续压测：收集各 bot 上报的 E2E_STRESS_RESULT（不触发 pass/fail，N×M bot 不能各自关服）
        if (scenario == ScenarioName.CONTINUOUS_STRESS) {
            if (event.message.startsWith(McTestkitProtocol.STRESS_RESULT_PREFIX)) {
                stressResults[event.player.name] = event.message.removePrefix(McTestkitProtocol.STRESS_RESULT_PREFIX)
                logger.info("[E2E][STRESS] 收到 ${event.player.name} 压测汇总: ${event.message}")
            }
            return
        }
        if (isFinished()) {
            return
        }
        val message = event.message.trim()
        // bot 命令通道自检：机器人验完两段后经标记回传结论，桩据此落判定
        if (scenario == ScenarioName.BOT_COMMAND) {
            handleBotCommandVerdict(event.player.name, message)
            return
        }
        // 受控重连：重进确认标记到达，三态样本齐备，落最终判定
        if (scenario == ScenarioName.QUIT_RECONNECT && message == QUIT_RECONNECT_REJOINED_MARKER) {
            finalizeQuitReconnect(event.player)
            return
        }
        // 崩溃接管：默认后端收到崩溃触发标记 → 模拟宕机（不写结果，由存活后端判定）
        if (scenario == ScenarioName.CRASH_TAKEOVER && message == TRIGGER_CRASH_MARKER) {
            simulateCrash()
            return
        }
        // 跨服 / 崩溃接管：到达（存活）后端收到切换确认标记 → 判 PASS
        if (scenario != ScenarioName.CROSS_SERVER && scenario != ScenarioName.CRASH_TAKEOVER) {
            return
        }
        if (message != CLUSTER_ARRIVED_MARKER) {
            return
        }
        val playerName = event.player.name
        // 异步聊天事件：切回主线程 / 全局区域写结果 + 关服（Folia 兼容，基类处理）
        runOnMainThread {
            pass(
                "机器人经代理到达本服并确认到达（跨服切换 / 崩溃接管 fallback 落存活后端），链路通",
                // backendName 即本到达服的声明名（编排下发 MC_TESTKIT_E2E_BACKEND_NAME，每后端身份注入）：消费方据此判断「切到了哪台」
                mapOf(
                    "player" to playerName,
                    "arrivedServer" to Bukkit.getServer().name,
                    "backendName" to harnessBackendName(),
                ),
            )
        }
    }

    /**
     * 处理 bot 命令通道自检的结论标记。
     *
     * 机器人把两段验证（console 通道拿输出、玩家 OP 发命令）的结果拼成
     * `E2E_BOT_COMMAND_PASS:<明细>` 或 `E2E_BOT_COMMAND_FAIL:<原因>` 回传，桩据此落结论。
     */
    private fun handleBotCommandVerdict(playerName: String, message: String) {
        val passed = message.startsWith(BOT_COMMAND_PASS_MARKER)
        val failed = message.startsWith(BOT_COMMAND_FAIL_MARKER)
        if (!passed && !failed) {
            return
        }
        val detail = message.substring(
            if (passed) BOT_COMMAND_PASS_MARKER.length else BOT_COMMAND_FAIL_MARKER.length,
        ).trim()
        runOnMainThread {
            if (passed) {
                pass(
                    "bot 命令通道实机验证通过：console 通道拿到真实输出 + 玩家 OP 生效",
                    mapOf("player" to playerName, "detail" to detail),
                )
            } else {
                fail("bot 命令通道实机验证失败：$detail")
            }
        }
    }

    /** 发送就绪信号（幂等）：`E2E_READY:<scenario>`，通知机器人可开始驱动。 */
    private fun sendReadySignal(player: Player) {
        if (!readySignalSent.compareAndSet(false, true)) {
            return
        }
        sendControlMessage(player, McTestkitProtocol.readyMessage(scenario.id))
    }

    /** 挂场景整体超时：到时仍未判定则判 FAIL。 */
    private fun armScenarioTimeout() {
        runLater(harnessConfig.scenarioTimeoutSeconds * TICKS_PER_SECOND) {
            if (!isFinished()) {
                fail("场景执行超时: ${scenario.id}")
            }
        }
    }

    /**
     * 模拟本后端崩溃宕机（崩溃接管场景，崩溃接管）：用 `Runtime.halt` 立即结束 JVM——不跑关服钩子、
     * 最贴近真实崩溃，监听端口随之立即关闭，代理在 bot 重连时对本后端连接被拒 → fallback 到存活后端。
     * **刻意不写结果文件**（崩溃的后端无从判定，由存活后端判 PASS）。
     */
    private fun simulateCrash() {
        logger.warning("[E2E][CRASH-TAKEOVER] 收到崩溃触发标记，模拟本后端宕机（halt $CRASH_EXIT_CODE），端口随之关闭")
        Runtime.getRuntime().halt(CRASH_EXIT_CODE)
    }

    /** 本后端声明名（基类场景环境读取；集群 / 压测下各服不同）。 */
    private fun harnessBackendName(): String = McTestkitEnv.envOrNull(McTestkitEnv.BACKEND_NAME) ?: ""

    private companion object {
        /** 每秒 tick 数（Bukkit 调度器换算）。 */
        const val TICKS_PER_SECOND = 20L

        /** onEnable 后到 bootstrap 的延迟，给被测插件留启动时间。 */
        const val BOOTSTRAP_DELAY_TICKS = 40L

        /** 单场景多 bot settle 窗口（秒，单场景多 bot）：首个 bot 加入后等这么久收集其余 bot 再聚合判定。 */
        const val MULTI_BOT_SETTLE_SECONDS = 15L

        /** 示例场景无条件 PASS 的延时（仅演示，真实场景应删除）。 */
        const val EXAMPLE_PASS_DELAY_TICKS = 40L

        /** 示例权限节点（消费方按被测插件真实节点替换）。 */
        const val EXAMPLE_PERMISSION = "mctestkit.e2e.example"

        /** 跨服 / 崩溃接管：机器人到达目标 / 存活后端后发的「到达确认」标记（聊天）；桩收到即判 PASS（template 约定）。 */
        const val CLUSTER_ARRIVED_MARKER = "E2E_CLUSTER_ARRIVED"

        /** 崩溃接管：机器人发给默认后端的「立即崩溃」触发标记（聊天）；桩收到即 halt 模拟宕机（template 约定，非冻结契约）。 */
        const val TRIGGER_CRASH_MARKER = "E2E_TRIGGER_CRASH"

        /** bot 命令通道自检通过标记（聊天）；桩收到即判 PASS（template 约定，非冻结契约）。 */
        const val BOT_COMMAND_PASS_MARKER = "E2E_BOT_COMMAND_PASS:"

        /** bot 命令通道自检失败标记（聊天）；桩收到即判 FAIL 并带原因。 */
        const val BOT_COMMAND_FAIL_MARKER = "E2E_BOT_COMMAND_FAIL:"

        /** 模拟崩溃的 JVM 退出码（`Runtime.halt`）。 */
        const val CRASH_EXIT_CODE = 70

        /**
         * 受控重连场景的离场窗口下界（毫秒，template 约定，非冻结契约）：
         * 与 bot 侧 `quitReconnect.js` 的 `ABSENCE_WINDOW_MS` 是**同一个场景约定的两端**——
         * bot 按它向内核要离场窗口，桩按它断言窗口真的撑出来了；改一边必须同步另一边。
         * 30s 对齐「离场间隔 ≥30s」的验收口径（离场租约 TTL / 会话清场类业务的常见量级）。
         */
        const val QUIT_RECONNECT_ABSENCE_MS = 30_000L

        /** 受控重连：bot 重进后回传的「重进确认」标记（聊天）；桩收到即落最终判定（template 约定，非冻结契约）。 */
        const val QUIT_RECONNECT_REJOINED_MARKER = "E2E_QUIT_RECONNECT_REJOINED"
    }

    /** 受控重连场景的首进身份样本：quit 瞬间 / 重进后两态都与它比对同身份。 */
    private data class QuitReconnectJoinSample(
        val name: String,
        val uuid: UUID,
        val atMs: Long,
    )
}
