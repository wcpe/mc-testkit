# 功能规格：受控重连原语（quit → 离场 ≥N 秒 → 同身份重进）

> 状态：开发中　·　关联 PRD：FR-36　·　分支：feat/bot-controlled-reconnect

## 1. 背景与目标

消费方生命周期票要求 matrix 真机复现「玩家 quit → **离场间隔 ≥30s** → 同一身份重进 → 三态观测（quit 瞬间 / 离场期 / 重进后）」。

评估勘明的核心硬缺口：`bot-core/src/kernel.js` 的断线重连延迟硬编码 `RECONNECT_AFTER_CRASH_DELAY_MS = 3000`——那是崩溃接管「给宕机后端端口关闭留时间」的经验值。quit 后约 3s 内核就自动重连，任何要求数十秒离场窗口的会话状态机验收（会话租约 TTL 过期、离场任务清场、重进恢复）都无法表达，也**没有**任何配置项能绕过。

其余能力已齐备、不属框架缺口：`bot.quit()` 受控断开、`reconnectOnDisconnect()` 内核级重连、离线模式同用户名派生同 UUID（`MD5("OfflinePlayer:<name>")`，同用户名即同身份）、桩侧 `registerProbe` / `registerServerAssertion` / `runLater` / `PlayerQuitEvent`·`PlayerJoinEvent` 监听、bot 侧 `sleep` / `waitForMessage`。离场期观测的状态机由**消费方**写（模板给范式，不进框架）。

## 2. 需求（要什么）

- 场景能表达「quit 后等满自定义时长再重连」：延迟可配、且语义上是**严格下界**（实际不短于配置值）。
- **两层配置**：
  - 进程级契约 env `MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS`，缺省 3000（向后兼容——崩溃接管等既有场景零改动）；
  - 场景级 `reconnectOnDisconnect({ delayMs })` 逐次覆盖、**仅下一次重连生效**（用尽复位回 env / 缺省）。
- 取值语义：合法区间 `[0, 2147483647]`（Node 单个定时器上限）且必须为整数毫秒；非法值（负数 / 小数 / 非数值 / 非有限 / 超上限）回落——env 越界或不是整串十进制整数（如误写 `30s`）回落 3000，逐次覆盖越界回落 env 生效值。
- **重试预算独立**：离场等待期没有任何连接尝试，不得挤占连接重试预算。
- 模板给出可照抄的端到端样例：bot 侧受控 quit + 快照参数；桩侧三态观测状态机（首进采样 / quit 瞬间 + 离场期中段采样 / 重进终采）。

范围内：上述两层配置、内核范围校验与预算语义、模板 `quit-reconnect` 样例、契约文档同步。

不做（范围外）：
- 桩侧离场期业务语义（租约是否已清、会话是恢复还是重建）——消费方按三态采样点自行替换；
- 服务端实际离场时长的**保证**——见 §3「语义边界」；
- 把 `quit-reconnect` 接进 `.github/workflows/e2e.yml` 场景矩阵（与 bot-command 先例一致：框架能力样例先进模板 + 单测；且矩阵跑的是源上已发布的 bot 包，须待 0.4.0 发布后另议）；
- 真客户端（非 mineflayer）的离场/重进驱动——driver 车道已能承载，不在本 FR。

## 3. 设计（怎么做）

落点：`bot-core/src/kernel.js`（共享机器人包 `@wcpe/mc-testkit-bot`，随本 FR 升 0.4.0）。

**为什么参数化既有原语、而不是新增「手动触发重连」第二机制**：`reconnectOnDisconnect()` 本身就是框架的重连原语，硬缺口只是延迟不可配；内核在 `end` 事件统一测量延迟、到点才发起端口探测与登录，语义上比「场景自己 `await sleep(30000)` 后再手动触发」更贴框架——

- 测量基点正确：延迟自客户端 `end` 事件起计，场景无须关心 quit 何时真正生效；
- 少一条误用路径：手动触发需要内核新增「等待期」状态与「场景忘了触发」的悬挂形态；参数化没有额外状态；
- 表达能力等价：手动触发能做的，`delayMs` 都能表达。

**实现要点**

1. 配置解析：`reconnectDelayMs` 经 `envStrictInt` + `sanitizeReconnectDelayMs`（`envStrictInt` 只接受整串十进制整数，避免 `30s` 被 `parseInt` 误读成 30；纯函数再由「整数且在 `[0, 2^31-1]`」校验，否则回落缺省 3000）。超上限若不拦，Node 会把定时器静默改按 1ms 排程（重连提前、离场窗口失效）。
2. 逐次覆盖：`reconnectOnDisconnect({ delayMs })` 的取值同样过 `sanitizeReconnectDelayMs`，非法视为未指定（回落 env）；覆盖值在 `end` 事件被消费后复位，保证「仅下一次重连生效」。
3. **重试预算**（`scheduleRetry` 的 `Date.now() - startedAt`）：`startedAt` 的刷新从 `end` 事件移入重连定时器回调、即「真正发起重连」的时刻。离场等待不产生任何连接尝试，计入预算会让「离场 30s + 连接总超时 10s」的配置在等待耗尽后第一次探测失败时直接判超时退出（elapsed 已含 30s），一次重试都不发生。初次登录的预算语义不变。
4. 测试注入接缝：`runBot({ scenarios, deps })` 的 `deps`（**非契约**，仅供单测）可替换 `createConnection` / `createBot` / `setTimeout` / `clearTimeout` / `exitProcess` / `now`——受控时钟 + 端口开关 + 定时器捕获，使「断线 → 等待 → 重连」「等待是否挤占预算」这类时序契约可在毫秒内确定性复现，不起真服、不测墙钟。

**语义边界（重要）**

- `delayMs` 保证的是**内核侧客户端重连等待**——自客户端 `end` 事件、到发起下一次连接为止。
- **服务端实际离场时长不由它保证**：经代理时后端判该玩家离线可能晚于客户端 `end`（代理感知 → 后端 `PlayerQuitEvent` 的传导有先后）。因此「离场 ≥N 秒」的**判定真源在桩侧**：按 `PlayerQuitEvent` 时刻到重进时刻的精确计时断言。模板三态样例即此口径。
- 不能反推「桩侧观测值必然不小于 delayMs」：客户端等待与握手开销只会推迟下一次连接，但服务端 `PlayerQuitEvent` 本身也可能晚于客户端 `end`；两个时钟起点的相对关系受代理传导影响，故精确判定只能以桩侧实测为准。

**模板范式（`quit-reconnect` 场景，三处同 id 登记）**

- bot 侧 `template/bot/src/scenarios/quitReconnect.js`：等 READY → `reconnectOnDisconnect({ delayMs: 30000 })` → `bot.quit` → 内核等待满窗口后重连 → 重进后等第二个 READY → 回 `E2E_QUIT_RECONNECT_REJOINED`。
- 桩侧 `template/harness` 的 `QUIT_RECONNECT` 分支（`handleQuitReconnectJoin` / `handleQuitReconnectQuit` / `finalizeQuitReconnect`）：
  1. 首进采样：记身份（用户名 / UUID / 时刻），装备 + 发 READY，挂场景超时；
  2. quit 瞬间：记 `quitAtMs`（只认首次 quit），挂窗口过半的**中段采样**（`runLater`）；
  3. 中段采样：记「是否仍离线」进明细——**只观测不判定**（低 TPS 下 tick 排程可能晚于重进，此时记 online 不代表提前重连）；
  4. 重进终采：UUID 必须与首进一致（同身份）；`重进时刻 − quitAtMs` 必须 ≥ 约定下界（`QUIT_RECONNECT_ABSENCE_MS`，与 bot 侧 `ABSENCE_WINDOW_MS` 是同一约定两端）；通过后发第二个 READY；
  5. 收 `E2E_QUIT_RECONNECT_REJOINED` 落 PASS，三态样本全写结果明细键。
- 消费方替换点：把 (3) 的读取换成业务插件内部状态（如「离场期租约是否已清」）时，必须把该样本**纳入判定**并处理「采样点晚于重进」的退化情形，否则样例通过 ≠ 离场期状态被验证过。

## 4. 任务拆分

- [x] 内核：延迟解析 + 范围校验 + 逐次覆盖 + 预算修正 + deps 注入接缝
- [x] 契约：`McTestkitEnv.BOT_RECONNECT_DELAY_MS` + `McTestkitContractTest` 冻结契约用例
- [x] 模板：`quit-reconnect` bot 驱动 + 桩三态状态机 + README 范式说明
- [x] 单测：`bot-core/test/kernel.test.js`（缺省 / env / 逐次 / 越界 / 边界 / 预算 / 负控）、`template/bot/test/quitReconnect.test.js`（参数 + 顺序 + 新 bot 回执）
- [x] 文档同步：PRD FR-36、API §3.3/§4、ARCHITECTURE §5、CHANGELOG、本规格
- [ ] 发版：`@wcpe/mc-testkit-bot` 0.4.0 随 tag 发布（release.yml），随后模板钉版同步 chore

## 5. 验收标准

- 缺省行为不变：不配任何 env / 参数时，重连延迟 3000ms（崩溃接管等既有场景零改动）。
- env 覆盖生效；逐次覆盖压过 env 且**只生效一次**（第二次登记回落 env）。
- 合法区间 `[0, 2147483647]` 且为整数毫秒：`0` 按 0ms 排程、`2^31-1` 按原值排程；负数 / 小数 / 非数值 / 超上限回落（env → 3000，逐次 → env 值），env 误写 `30s` 这类带单位串同样回落 3000。
- 离场等待不占重试预算：`delayMs` 大于 `CONNECT_TIMEOUT_MS` 时，等待耗尽后第一次探测失败仍按 `retryDelayMs` 安排重试（变异验证：把预算刷新退回 `end` 事件该用例必红）。
- 初次登录预算语义不变：进服前探测持续失败超过 `CONNECT_TIMEOUT_MS` 仍退出（负控）。
- 同身份：重连前后两次 `createBot` 用户名一致。
- 未登记 `reconnectOnDisconnect` 时断线直接收尾、不重连。
- 顺序契约：驱动必须先登记重连期望、再 `quit`（变异验证：调换顺序该用例必红）。
- 模板：`quit-reconnect` 三处同 id 登记可编译（`template/harness compileKotlin`）并通过 lint。
- **实机维度（需真服，模板样例承载）**：真机上跑 `quit-reconnect` 场景应得 PASS，结果明细含 `absenceMs ≥ 30000`；把 bot 侧 `delayMs` 改回缺省（不传）应得 FAIL 且结论指明「离场窗口不足」。本票 CI 未接该场景（见 §2 范围外），验收以模板 + 单测 + 消费方首钉实机为据。

## 6. 风险 / 待定

- **代理传导时序**：客户端 `end` → 后端 `PlayerQuitEvent` 的延迟随代理平台与网络而异，故 delayMs 不是服务端离场保证（§3 语义边界）；桩侧精确计时是唯一判据。
- **低 TPS 下的中段采样**：`runLater` 按 tick 排程，卡顿时采样点可能晚于重进——模板已在注释与 README 明示，消费方改为业务断言时须处理。
- **超长延迟的实用上界**：`2^31-1` ms 是 Node 定时器能表达的上限（约 24.8 天），也是单次离场等待的硬上限；`reconnectOnDisconnect` 每次登记都会替换上一次未完成的等待与回调，不能靠多次登记累加延长。实际验收窗口远小于此，确有更长生命周期观测需求应拆成多个独立场景阶段，而非放宽校验。
- **与压测 / 崩溃接管的交互**：逐次覆盖只影响下一次重连，压测场景不使用重连原语；崩溃接管仍按 env / 缺省（默认 3000）走，行为不变。
