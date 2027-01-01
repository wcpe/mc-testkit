package com.example.e2e

import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerUnregisterChannelEvent
import org.bukkit.permissions.PermissionAttachment
import org.bukkit.plugin.messaging.PluginMessageListener
import top.wcpe.mc.testkit.harness.McTestkitEnv
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin
import top.wcpe.mc.testkit.harness.McTestkitProtocol
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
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
class McTestkitE2eHarnessPlugin : McTestkitHarnessPlugin(), Listener, PluginMessageListener {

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

    /** 编排按实际启动的机器人下发名单，修订示例时不要改用“已到场人数”推测期望人数。 */
    private val plannedBots by lazy { McTestkitEnv.envOrNull(McTestkitEnv.CMD_SENDERS)?.split(',').orEmpty() }
    private val roster by lazy { BotRoster(plannedBots) }

    /** 单人示例只接受本轮收到就绪信号的玩家发出的指定聊天。 */
    @Volatile private var examplePlayerId: UUID? = null

    /** 压测场景从首个玩家入服起计时。 */
    private val stressClockStarted = AtomicBoolean(false)
    private lateinit var multi: MultiBotWindow
    private lateinit var departures: File
    @Volatile private var payloadPlayerId: UUID? = null
    @Volatile private var payloadRounds = 0
    @Volatile private var payloadUnregistered = false
    private var commandTrial: CommandTrial? = null
    private lateinit var cross: CrossServerTrial
    private lateinit var takeover: TakeoverTrial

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
        if (resolved == ScenarioName.CROSS_SERVER) {
            cross = CrossServerTrial(harnessBackendName())
            server.messenger.registerOutgoingPluginChannel(this, "BungeeCord")
        }
        if (resolved == ScenarioName.CRASH_TAKEOVER) {
            takeover = TakeoverTrial(harnessBackendName(), resultFile, plannedBots)
        }
        if (resolved == ScenarioName.PLUGIN_PAYLOAD) registerPayloadChannel()
        if (resolved == ScenarioName.EXEC_COMMAND_DEMO || resolved == ScenarioName.BOT_COMMAND) {
            commandTrial = CommandTrial(resolved == ScenarioName.BOT_COMMAND)
            server.messenger.registerIncomingPluginChannel(this, McTestkitProtocol.COMMAND_CHANNEL, this)
        }
        if (resolved == ScenarioName.MULTI_BOT) {
            try {
                multi = MultiBotWindow(plannedBots, System.getenv("MULTI_BOT_SLOTS"))
                departures = File(resultFile.parentFile, "${resultFile.nameWithoutExtension}.departures")
                departures.parentFile?.mkdirs()
                departures.writeText("")
            } catch (e: IllegalArgumentException) {
                fail(e.message ?: "多角色配置非法")
                return
            } catch (e: IOException) {
                fail("无法初始化多角色离场记录")
                return
            }
        }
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
        if (scenario == ScenarioName.CROSS_SERVER || scenario == ScenarioName.CRASH_TAKEOVER) {
            try {
                val ready = File(resultFile.parentFile, "${resultFile.nameWithoutExtension}.ready")
                if (!ready.createNewFile()) {
                    fail("跨服就绪标记已存在")
                    return
                }
            } catch (e: IOException) {
                fail("无法创建跨服就绪标记")
                return
            }
        }
        when (scenario) {
            ScenarioName.SMOKE, ScenarioName.BROKER_MESSAGING -> runSmokeScenario()
            ScenarioName.CONTINUOUS_STRESS -> {
                // 压测计时在「首个 bot 加入」时启动（见 onPlayerJoin）；此处只挂「迟迟无 bot」失败兜底
                logger.info("[E2E] 持续压测场景，等待本服计划中的全部机器人入服并上报")
                runLater(harnessConfig.waitForPlayerSeconds * TICKS_PER_SECOND) {
                    if (!stressClockStarted.get() && !isFinished()) {
                        fail("持续压测等待首个 bot 加入超时，场景=${scenario.id}")
                    }
                }
            }
            ScenarioName.MULTI_BOT -> {
                runLater(harnessConfig.waitForPlayerSeconds * TICKS_PER_SECOND) {
                    if (!started.get() && !isFinished()) multiDeadline()
                }
            }
            ScenarioName.PLUGIN_PAYLOAD -> {
                runLater(harnessConfig.waitForPlayerSeconds * TICKS_PER_SECOND) {
                    if (payloadPlayerId == null && !isFinished()) fail("插件消息场景等待玩家加入超时")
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
        if (isFinished()) return
        if (scenario == ScenarioName.CROSS_SERVER) {
            if (started.compareAndSet(false, true)) armScenarioTimeout()
            prepareCrossServerScenario(event.player)
            return
        }
        if (scenario == ScenarioName.MULTI_BOT) {
            val player = event.player
            if (!multi.join(player.name, player.uniqueId)) {
                checkMultiFailure()
                return
            }
            if (started.compareAndSet(false, true)) {
                runLater(40L * TICKS_PER_SECOND) { multiDeadline() }
            }
            prepareTestPlayer(player)
            sendReady(player)
            sendControlMessage(player, "MULTI_READY:${player.name}")
            return
        }
        if (scenario == ScenarioName.CONTINUOUS_STRESS) {
            val player = event.player
            roster.join(player.name, player.uniqueId)?.let { reason ->
                fail(reason)
                return
            }
            prepareTestPlayer(player)
            sendControlMessage(player, McTestkitProtocol.readyMessage(scenario.id))
            if (stressClockStarted.compareAndSet(false, true)) {
                // 桩侧可能没有施压时长环境变量。给晚加入的玩家留出上报时间，收齐后可提前判定。
                val seconds = if (McTestkitEnv.envOrNull(McTestkitEnv.STRESS_DURATION_SECONDS) == null) {
                    maxOf(harnessConfig.stressDurationSeconds, harnessConfig.scenarioTimeoutSeconds)
                } else {
                    harnessConfig.stressDurationSeconds
                }
                runLater((seconds + REPORT_GRACE_SECONDS) * TICKS_PER_SECOND) { finalizeContinuousStress() }
            }
            return
        }
        if (scenario == ScenarioName.PLUGIN_PAYLOAD) {
            if (started.compareAndSet(false, true)) preparePluginPayloadScenario(event.player)
            return
        }
        if (commandTrial != null) {
            if (started.compareAndSet(false, true)) armScenarioTimeout()
            prepareCommandScenario(event.player)
            return
        }
        // 受控重连允许同一身份两次入服，独立按三态观测判定。
        if (scenario == ScenarioName.QUIT_RECONNECT) {
            handleQuitReconnectJoin(event.player)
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
            ScenarioName.PLUGIN_PAYLOAD -> preparePluginPayloadScenario(player)
            ScenarioName.EXEC_COMMAND_DEMO -> prepareCommandScenario(player)
            ScenarioName.CROSS_SERVER -> prepareCrossServerScenario(player)
            ScenarioName.CRASH_TAKEOVER -> prepareCrashTakeoverScenario(player)
            ScenarioName.BOT_COMMAND -> prepareCommandScenario(player)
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

    private fun commandEvidence(action: (CommandTrial) -> Unit) {
        if (isFinished()) return
        val trial = commandTrial ?: return
        try {
            action(trial)
        } catch (invalid: IllegalStateException) {
            fail(invalid.message ?: "命令验收状态异常")
        }
    }

    private fun prepareCommandScenario(player: Player) = commandEvidence { trial ->
        check(player.name in plannedBots) { "本轮未声明该玩家" }
        trial.join(player.name, player.uniqueId, player.isOp)
        player.inventory.heldItemSlot = 0
        sendReady(player)
    }

    private fun crossEvidence(block: () -> Unit) {
        if (isFinished()) return
        try {
            block()
        } catch (invalid: IllegalStateException) {
            fail(invalid.message ?: "跨服状态异常")
        }
    }

    private fun prepareCrossServerScenario(player: Player) = crossEvidence {
        check(player.name == "KitTraveler" && player.name in plannedBots) { "本轮未声明该跨服玩家" }
        val visit = cross.arrive(player.uniqueId)
        player.inventory.heldItemSlot = 0
        sendControlMessage(player, "KIT_VISIT:${cross.node}:$visit")
    }

    private fun crossCommand(player: Player, name: String, args: Array<out String>) = crossEvidence {
        val arg = args.singleOrNull() ?: error("跨服命令参数不足")
        if (name == "kitvisit") {
            val visit = cross.verify(player.uniqueId, arg.toIntOrNull(), player.inventory.heldItemSlot)
            sendControlMessage(player, "KIT_CHECKED:${cross.node}:$visit")
        } else {
            cross.route(player.uniqueId, arg)
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use {
                it.writeUTF("Connect")
                it.writeUTF(arg)
            }
            player.sendPluginMessage(this, "BungeeCord", bytes.toByteArray())
        }
    }

    private fun takeoverEvidence(block: () -> Unit) {
        if (isFinished()) return
        try {
            block()
        } catch (invalid: IllegalStateException) {
            fail(invalid.message ?: "接管状态异常")
        } catch (io: IOException) {
            fail("无法核对接管标记")
        }
    }

    private fun prepareCrashTakeoverScenario(player: Player) = takeoverEvidence {
        takeover.join(player.name, player.uniqueId)
        player.inventory.heldItemSlot = 0
        armScenarioTimeout()
        if (harnessBackendName() == "hub") {
            sendControlMessage(player, "KIT_READY:hub")
        } else {
            when (System.getenv("KIT_RECOVERY_MODE")) {
                "reject" -> fail("存活服拒绝接管", mapOf("backendName" to "game", "reason" to "rejected"))
                "timeout" -> logger.info("[E2E] 存活服保留连接，不发送接管就绪")
                else -> sendControlMessage(player, "KIT_READY:game")
            }
        }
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
            logger.info("[E2E][QUIT-RECONNECT] 首进采样完成：${player.name}，等待其主动离场")
            return
        }
        // 重进终采：同身份（UUID 一致）是硬判据——离线模式同用户名派生同 UUID，
        // 若此处不一致说明重进者根本不是同一人，后续一切会话恢复语义都无从谈起
        if (player.uniqueId != firstJoin.uuid || player.name != firstJoin.name || quitReconnectRejoinMonotonicNs != null) {
            fail("重连身份不符或重复重进")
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
            "[E2E][QUIT-RECONNECT] 重进终采完成：同身份，" +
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
                    "sameIdentity" to "true",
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

    /** 只验证示例统计完整性。真实业务不变量（例如不超卖）应在此查询业务状态后另行断言。 */
    private fun finalizeContinuousStress() {
        if (isFinished()) return
        val online = Bukkit.getOnlinePlayers().mapTo(mutableSetOf()) { it.uniqueId }
        roster.problem(online)?.let { reason ->
            fail(reason)
            return
        }
        val summaries = roster.summaries()
        val details = linkedMapOf(
            "onlinePlayers" to online.size.toString(),
            "reportedBots" to summaries.size.toString(),
            "stressDurationSeconds" to harnessConfig.stressDurationSeconds.toString(),
        )
        summaries.forEach { (name, summary) -> details["bot.$name"] = summary }
        pass("持续压测示例统计校验通过，名单齐全且分桶与错误数一致", details)
    }

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (scenario == ScenarioName.CRASH_TAKEOVER && sender is Player && command.name in setOf("kitfailover", "kitrecover")) {
            takeoverEvidence {
                check(args.isEmpty()) { "接管动作不接受参数" }
                val slot = sender.inventory.heldItemSlot
                if (command.name == "kitfailover") {
                    check(!System.getProperty("mc-testkit.launch-token").isNullOrEmpty()) { "仅允许编排启动的隔离后端" }
                    takeover.trigger(sender.uniqueId, slot, ProcessHandle.current().pid())
                    simulateCrash()
                } else {
                    val facts = takeover.verify(sender.uniqueId, slot)
                    sendControlMessage(sender, "KIT_CHECKED:game")
                    pass("存活服已核实同一身份、命令及实际选中槽", facts)
                }
            }
            return true
        }
        if (scenario == ScenarioName.CROSS_SERVER && sender is Player && command.name in setOf("kitvisit", "kitroute")) {
            crossCommand(sender, command.name, args)
            return true
        }
        if (commandTrial != null && command.name == "kitcontrol") {
            commandEvidence { trial ->
                check(sender !is Player && args.size == 2) { "只允许控制台执行样例操作" }
                val balance = trial.execute(args[0], args[1])
                sender.sendMessage("KIT_BALANCE:$balance")
            }
            return true
        }
        if (commandTrial != null && command.name == "kitpermission" && sender is Player) {
            commandEvidence { trial ->
                val allowed = sender.hasPermission("mc-testkit.demo.apply")
                trial.checkPlayer(sender.name, sender.uniqueId, sender.isOp, allowed)
                if (allowed) sender.inventory.heldItemSlot = 6
                sendControlMessage(sender, "KIT_ALLOWED:$allowed")
            }
            return true
        }
        if (command.name != "kitcheckin" || sender !is Player || scenario != ScenarioName.MULTI_BOT || isFinished()) {
            return false
        }
        val start = multi.checkIn(sender.name, sender.uniqueId, sender.inventory.heldItemSlot)
        if (checkMultiFailure()) return true
        if (start) {
            // 到齐才逐个确认，客户端可以区分本人的入场许可与共同在线阶段。
            Bukkit.getOnlinePlayers().forEach { player ->
                sendControlMessage(player, "MULTI_CHECKED:${player.name}")
            }
            runLater(MultiBotWindow.WINDOW_MS / 50L) { releaseMultiBot() }
        }
        return true
    }

    private fun releaseMultiBot() {
        if (isFinished()) return
        val players = Bukkit.getOnlinePlayers().associateBy { it.uniqueId }
        val released = multi.release(players.keys)
        if (checkMultiFailure()) return
        if (released.isEmpty()) {
            runLater(1L) { releaseMultiBot() }
            return
        }
        released.forEach { (name, id) -> sendControlMessage(players.getValue(id), "MULTI_EXIT:$name") }
    }

    private fun multiDeadline() {
        if (isFinished()) return
        multi.deadline()
        checkMultiFailure()
    }

    private fun checkMultiFailure(): Boolean {
        val reason = multi.failure() ?: return false
        fail(reason, multi.details())
        return true
    }

    /** 同步记录真实离场，最后一人退出后才允许落 PASS。失败后的收尾退出也保留独立记录。 */
    @Synchronized
    private fun onMultiQuit(player: Player) {
        val complete = multi.quit(player.name, player.uniqueId)
        try {
            departures.appendText("${player.name}\n")
        } catch (e: IOException) {
            if (!isFinished()) fail("多角色离场记录写入失败", multi.details())
            return
        }
        if (isFinished() || checkMultiFailure()) return
        if (complete) pass("多角色均完成报到、共同在线和离场", multi.details())
    }

    /** 只发就绪信号和挂失败超时，成功必须由本轮玩家的实际聊天事件触发。 */
    private fun prepareExampleBotScenario(player: Player) {
        if (plannedBots.isNotEmpty() && player.name !in plannedBots) {
            fail("示例玩家不在本轮机器人名单中")
            return
        }
        prepareTestPlayer(player)
        examplePlayerId = player.uniqueId
        sendReadySignal(player)
        armScenarioTimeout()
    }

    @EventHandler
    fun onChannelRemoved(event: PlayerUnregisterChannelEvent) {
        if (scenario != ScenarioName.PLUGIN_PAYLOAD || event.channel != PAYLOAD_CHANNEL || isFinished()) return
        if (event.player.uniqueId != payloadPlayerId || payloadRounds != PAYLOAD_RESPONSES.size) {
            fail("注销频道的身份或请求轮次不符")
            return
        }
        payloadUnregistered = true
        sendControlMessage(event.player, "PAYLOAD_UNREGISTERED")
    }

    private fun preparePluginPayloadScenario(player: Player) {
        if (player.name !in plannedBots) {
            fail("未授权的插件消息发送者")
            return
        }
        prepareTestPlayer(player)
        payloadPlayerId = player.uniqueId
        sendReady(player)
        armScenarioTimeout()
    }

    private fun registerPayloadChannel() {
        server.messenger.registerIncomingPluginChannel(this, PAYLOAD_CHANNEL, this)
        server.messenger.registerOutgoingPluginChannel(this, PAYLOAD_CHANNEL)
    }

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        if (commandTrial != null && channel == McTestkitProtocol.COMMAND_CHANNEL) {
            commandEvidence { trial ->
                val request = message.toString(Charsets.UTF_8)
                val allowed = player.name in plannedBots && McTestkitEnv.envOrNull(McTestkitEnv.CMD_TOKEN).let { expected ->
                    !expected.isNullOrBlank() && McTestkitProtocol.commandRequestToken(request) == expected
                }
                trial.request(
                    player.name, player.uniqueId, McTestkitProtocol.commandRequestId(request),
                    McTestkitProtocol.commandRequestBody(request), allowed,
                )
            }
            return
        }
        if (scenario != ScenarioName.PLUGIN_PAYLOAD || channel != PAYLOAD_CHANNEL || isFinished()) return
        if (player.uniqueId != payloadPlayerId) {
            fail("插件消息来源身份与本轮玩家不符")
            return
        }
        if (payloadRounds >= PAYLOAD_REQUESTS.size || !message.contentEquals(PAYLOAD_REQUESTS[payloadRounds])) {
            fail("插件消息请求字节不符合本轮固定样本")
            return
        }
        player.sendPluginMessage(this, PAYLOAD_CHANNEL, PAYLOAD_RESPONSES[payloadRounds++])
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
        if (scenario == ScenarioName.CROSS_SERVER) {
            crossEvidence {
                if (cross.depart(event.player.uniqueId)) pass("本服所有访问、槽位与离场已核验", cross.facts())
            }
            return
        }
        commandEvidence { trial ->
            val player = event.player
            if (trial.quit(player.name, player.uniqueId, player.inventory.heldItemSlot)) {
                val facts = mutableMapOf("balance" to "3", "executedPerRole" to "3")
                if (scenario == ScenarioName.BOT_COMMAND) {
                    facts["allowed"] = "1"
                    facts["denied"] = "1"
                }
                pass("服务端核对授权、执行次序与最终状态", facts)
            }
        }
        if (scenario == ScenarioName.PLUGIN_PAYLOAD && event.player.uniqueId == payloadPlayerId && !isFinished()) {
            if (payloadRounds == PAYLOAD_RESPONSES.size && payloadUnregistered) {
                pass("服务端确认两轮消息与注销", mapOf("rounds" to payloadRounds.toString(), "unregistered" to "true"))
            } else {
                fail("玩家离场前未完成插件消息往返")
            }
        }
        if (scenario == ScenarioName.MULTI_BOT && ::departures.isInitialized) onMultiQuit(event.player)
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
        if (isFinished()) return
        if (scenario == ScenarioName.EXAMPLE_BOT) {
            val uuid = event.player.uniqueId
            val name = event.player.name
            if (!event.isCancelled && uuid == examplePlayerId && event.message == EXAMPLE_CHAT) {
                runOnMainThread {
                    pass("服务端已收到本轮玩家的指定聊天", mapOf("player" to name, "uuid" to uuid.toString(), "chat" to EXAMPLE_CHAT))
                }
            }
            return
        }
        if (scenario == ScenarioName.CONTINUOUS_STRESS) {
            if (event.message.startsWith(McTestkitProtocol.STRESS_RESULT_PREFIX)) {
                val summary = event.message.removePrefix(McTestkitProtocol.STRESS_RESULT_PREFIX)
                val problem = roster.report(event.player.name, event.player.uniqueId, summary)
                if (problem != null) {
                    runOnMainThread { fail(problem) }
                } else if (roster.allReported()) {
                    // 留出短窗口接收同批次的重复上报，结论仍取决于全部身份与汇总校验。
                    runLater(TICKS_PER_SECOND) { finalizeContinuousStress() }
                }
            }
            return
        }
        val message = event.message.trim()
        // bot 命令场景不接受客户端聊天标记作为结论，最终判定在 PlayerQuitEvent 读取服务端状态。
        if (scenario == ScenarioName.BOT_COMMAND) {
            return
        }
        // 受控重连：重进确认标记到达，三态样本齐备，落最终判定
        if (scenario == ScenarioName.QUIT_RECONNECT && message == QUIT_RECONNECT_REJOINED_MARKER) {
            finalizeQuitReconnect(event.player)
            return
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
        logger.warning("[E2E] 默认服已核对身份和本轮许可，模拟退出")
        Runtime.getRuntime().halt(TakeoverTrial.EXIT_CODE)
    }

    /** 本后端声明名（基类场景环境读取；集群 / 压测下各服不同）。 */
    private fun harnessBackendName(): String = McTestkitEnv.envOrNull(McTestkitEnv.BACKEND_NAME) ?: ""

    private companion object {
        /** 每秒 tick 数（Bukkit 调度器换算）。 */
        const val TICKS_PER_SECOND = 20L

        /** onEnable 后到 bootstrap 的延迟，给被测插件留启动时间。 */
        const val BOOTSTRAP_DELAY_TICKS = 40L

        /** 对齐示例驱动 exampleBot.js 发出的实际聊天动作。 */
        const val EXAMPLE_CHAT = "mc-testkit example bot says hello"

        const val PAYLOAD_CHANNEL = "mc-testkit:payload"
        val PAYLOAD_REQUESTS = listOf(byteArrayOf(0, 1, 2), byteArrayOf(5, 0, -1))
        val PAYLOAD_RESPONSES = listOf(byteArrayOf(3, 4, 5), byteArrayOf(-128, 0, 7))

        /** 压测首个玩家开始计时，给其他玩家登录和最后一轮汇总留出宽限。 */
        const val REPORT_GRACE_SECONDS = 15L

        /** 示例权限节点（消费方按被测插件真实节点替换）。 */
        const val EXAMPLE_PERMISSION = "mctestkit.e2e.example"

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
