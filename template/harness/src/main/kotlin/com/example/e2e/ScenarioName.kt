package com.example.e2e

/**
 * E2E 场景枚举（照抄物，通用骨架仅内置示例场景）。
 *
 * 消费方按真实用例在此追加自己的场景（如 BUY_SUCCESS、QUIT_DURING_PURCHASE 等），
 * 并在桩主体的派发表、机器人侧 action 分发、编排 DSL 三处同步登记同一个 id。
 *
 * ## 机器人侧登记了、本枚举却没有的场景
 *
 * 网络取证使用独立观察端，network-forensics 不由本桩判定。
 *
 * @property id 场景字符串 id，须与机器人 action、编排声明的场景名完全一致（kebab-case）。
 */
enum class ScenarioName(val id: String) {
    /** 烟雾场景：无机器人，仅校验桩自身与被测插件已就绪即 PASS。 */
    SMOKE("smoke"),

    /** 机器人驱动示例场景：桩发就绪信号，核对同一玩家的指定聊天。 */
    EXAMPLE_BOT("example-bot"),

    /** 原始插件消息双向往返示例。 */
    PLUGIN_PAYLOAD("plugin-payload"),

    /** console 命令回执示例，最终由服务端执行记录和余额判定。 */
    EXEC_COMMAND_DEMO("exec-command-demo"),

    /** 跨服集群示例场景（集群编排）：桩对称——入服发就绪信号、收到机器人切换确认标记即 PASS。 */
    CROSS_SERVER("cross-server"),

    /** 持续压测示例场景（压测编排）：核对本服名单与每人的分桶汇总，不推断业务不变量。 */
    CONTINUOUS_STRESS("continuous-stress"),

    /** 按本轮身份核对入服、实际槽位、共同在线窗口与逐人离场。 */
    MULTI_BOT("multi-bot"),

    /** 崩溃接管 fallback 示例场景（崩溃接管）：默认后端收崩溃触发即模拟宕机；bot 经代理回退到存活后端、确认到达即 PASS（薄示例）。 */
    CRASH_TAKEOVER("crash-takeover"),

    /** 同轮使用 OP、非 OP 两名玩家，分别核对控制台账本顺序、权限及离场槽位。 */
    BOT_COMMAND("bot-command"),

    /**
     * 持久手测（serve）空闲场景（持久手测 serve，ADR-0011）：mc-testkit serve 模式经 `MC_TESTKIT_E2E_SCENARIO`
     * 下发此**保留 id**（字面量对齐 `McTestkitContract.SERVE_SCENARIO_ID`，不 import 插件包）。
     * 桩据此**空闲**：不驱动任何场景、不挂超时、不写结果、不关服——把服务端留给真人客户端手测。
     */
    SERVE("__mc_testkit_serve__"),

    /**
     * broker 消息链路 smoke 场景（编排层 `beaconBroker` 钩子配套）：broker 供给、接入、
     * approve 链与 send→poll→ack 自检全由钩子承担，桩只需就绪即 PASS。
     */
    BROKER_MESSAGING("broker-messaging"),

    /**
     * 受控重连示例场景（quit → 离场 ≥N 秒 → 同身份重进）：bot 主动 quit 后按
     * `reconnectOnDisconnect({ delayMs })` 撑出客户端重连等待，再由桩侧实测服务端离场窗口。
     * 桩侧做三态观测（quit 瞬间 / 离场期中段 / 重进后）并判定：重进终采的离场窗口 ≥ 场景约定下界、
     * 重进者 UUID 与首次入服一致（同身份）；中段离线样本写入明细作证据。
     */
    QUIT_RECONNECT("quit-reconnect"),
    ;

    companion object {
        /** 按 id 解析场景；未知 id 直接报中文错误，避免静默跑错场景。 */
        fun from(id: String): ScenarioName =
            entries.firstOrNull { it.id == id }
                ?: error("未知 E2E 场景: $id（可选值: ${entries.joinToString(", ") { it.id }}）")
    }
}
