# 变更日志

本项目所有重要变更记录于此。

格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## [未发布]

- 新增只读盘点和按策略回收任务，按跨工程引用保护共享对象，支持保留成功与失败记录及手工标记。详见[保留策略](docs/OPERATIONS.md#retention)。

## [0.36.0] - 2027-01-02

- 选择原生机器人时默认使用 [mcbot v0.38.1](https://github.com/wcpe/mcbot/releases/tag/v0.38.1)（mcproto v0.17.2）。显式固定旧版仍有效，直连与代理的后端版本范围不变。

- Kotlin 原生机器人新增[切换后交互恢复](docs/specs/fr-37-world-recovery.md)。重生、重连与切服按新世界快照恢复，旧动作、等待和引用失效。支持核对活动容器、按测试频道指定实体交互及等待方块变化。

- 默认后端在写入 Paperclip 私有启动包及 Loom 原版包时同步计算摘要，省去重复读取。仍以实际落入启动目录的字节绑定运行库身份，且不把可写副本与源文件硬链接。

- 默认后端在解析启动包后按实际输入恢复运行库，隔离中断残留，拒绝用缺文件的快照替换完整清单。
- Paperclip 新工程可按启动包声明复用经过校验的全局基础种子。模板中旧的 TabooLib 二进制扫描结果不进入默认运行目录。详见[缓存管理](docs/OPERATIONS.md#runtime-cache)。

## [0.35.0] - 2027-01-02

### 新增

- 共享 mcbot 进程的多角色场景可为指定角色启用故障隔离。默认仍要求全员成功，取消或超时时统一收尾。详见[角色故障策略](docs/specs/fr-37-parallel-barriers.md#角色故障策略)。

### 修复

- 修复共享进程内位置校正遥测未送达订阅的问题。等待按角色、连接代次及订阅标识匹配，收到带出生轮次的事件时会额外核对轮次。校正与状态快照均支持整数和小数形式的坐标。

## [0.34.0] - 2027-01-02

### 新增

- 独立网络取证示例通过 Kotlin IPC 或 Mineflayer 驱动两次连接，由观察插件核对消息顺序、频道、长度和完整 SHA-256。提供缺采集、丢帧、错频道及摘要错误反例。

## [0.33.0] - 2027-01-02

### 新增

- 双后端 BungeeCord 场景可用 `expectBackendExit` 指定默认服的预期退出码。mcbot 和 Mineflayer 共用存活服的身份、命令与槽位判定，支持代理直接回退和断开后重连。

### 变更

- 更新 `crash-takeover` 示例时需同步替换模板脚本与测试桩，旧聊天标记不再触发退出或判定成功。其他集群仍沿用原有判据。

## [0.32.0] - 2027-01-01

### 新增

- Kotlin 控制的 mcbot 支持直连 Paper 1.20.2、1.20.4、1.20.6、1.21.5 和 1.21.8。新增逐版协议预检和动作栏、系统回执、槽位及离场验收。代理版本范围保持不变。

## [0.31.0] - 2027-01-01

### 新增

- 跨服模板改为两个驱动共用两次往返和逐服断言。启用 `requireAllBackends` 后逐服清除旧结果和就绪标记，待所有桩就绪后才接入，独立校验每轮访问和离场。
- 原生机器人支持 BungeeCord 单服代理和双后端切服，重新核对世界、业务就绪和订阅，保留 Mineflayer 回退。
- 直连场景支持同身份受控离场和有限重连。新代次重新等待出生与业务就绪，并在离场后释放旧订阅。
- 原生机器人固定 mcbot v0.37.0，新增按角色查询和等待背包槽位、光标及选中槽的 Kotlin 接口。

### 变更

- 使用新版模板时，跨服场景需同时更新驱动与服务端桩，按服读取结果。重连示例以 `sameIdentity` 表示身份核对结果，移除明文 `uuid` 字段。

### 修复

- 背包等待保留不足一毫秒的剩余时间，避免超时退订前重复查询。未收到增量时仍按间隔补查快照。

## [0.30.0] - 2027-01-01

### 新增

- 原生机器人默认使用 mcbot v0.36.1，模板固定插件 0.29.0。启动后端前预检所需动作和订阅，旧版仍可显式运行基础场景。
- 支持同角色多频道、早到二进制响应和取消唤醒。控制台命令支持输出匹配并隐藏原文。新增二进制、批量控制台命令与双角色权限的双运行时消费示例。
- 桩库 0.5.1 纳入 Folia 的控制台分派兼容修复。

### 变更

- 默认后端的运行库改为按内容跨项目共享。项目和版本各有独立清单，运行中的文件可独立修改。停服后释放已校验入库的运行库文件及其配套元数据，并移除 Paperclip 启动副本。升级后旧缓存不会自动迁移，首次运行可能需要联网。
- Paper 和 Folia 可从 WCPE Loom 缓存只读复用原版服务端包。仅复用通过本次 Paperclip 校验的副本，兼容 `fabric.loom.cache.dir`。
- 新增 `e2eRuntimeCacheInfo` 和 `pruneE2eRuntimeCache`。`purgeE2eRuntimeCache` 只清理本子项目的新清单。详见[缓存管理](docs/OPERATIONS.md#runtime-cache)。

## [0.29.0] - 2026-12-31

### 新增

- Kotlin mcbot 场景增加插件频道注册、注销、原始字节发送和按频道等待，并在登录前及出生后检查 payload 能力。
- Kotlin mcbot 场景增加 `execCommand` 和 `execCommands`，复用带鉴权的 E2E_CMD 通道，并用服务端世界状态完成命令示例验收。
- `bot-command` 示例不再接受客户端聊天 PASS 标记，改为由服务端独立核对 console 命令造成的世界状态变化和玩家权限结果。

## [0.28.0] - 2026-12-31

### 新增

- 提供可独立复制的 Gradle Kotlin 消费模板，固定插件 0.27.0 和 mcbot v0.35.0，附单人、多人、离线运行、能力诊断与 Mineflayer 回退步骤。
- `multi-bot` 模板支持 mcbot 和 Mineflayer 对照。Harness 按身份检查实际快捷栏槽位、共同在线 15 秒和逐人离场，保留独立的退出记录。升级此示例时需同步更新桩和驱动。

## [0.27.0] - 2026-12-31

### 新增

- 提供 `example-bot` 的 Kotlin 接入示例和双运行时真服对照，检查就绪、聊天和离场。
- 直连 mcbot 场景支持多角色和同质副本共用一个 IPC 进程，使用 `barrier` / `awaitBarrier` 分轮汇合。失败时取消同场景的等待并回收连接。

### 修复

- Mineflayer 示例只接受当前场景完整的就绪标记。
- 为 PTY 探测读取和进程退出设置共同的等待上限。全量测试显示长用例进度，直连探针写出结果后可及时退出。

## [0.26.0] - 2026-12-30

### 新增

- 增加 Mineflayer 兼容运行时选择、mcbot 角色收尾和 chat、look、moveTo 基础动作的 Kotlin 接口。
- 增加 Paper/Folia 真服 Harness 对基础动作的服务端判定。


## [0.25.0] - 2026-12-30

### 新增

- 支持显式选择 `mineflayer()`，原有脚本声明保持兼容。Kotlin 原生 Bot 支持通过 `McbotScenario` 和 `include` 复用带参数的步骤，校验失败时按场景、角色和步骤定位。
- mcbot 在登录前和每次连接首次出生后分别按实际动作检查能力，连接预检拒绝时停止执行。角色离场与整个进程退出各自收尾。
- 补充 [Linux 正式制品和离线缓存验收](docs/specs/fr-37-mcbot-distribution.md)。

## [0.24.0] - 2026-12-30

### 新增

- 直连单人场景支持 [Kotlin 通过 IPC 控制 mcbot](docs/specs/fr-37-native-bot.md)，按固定版本校验二进制，支持离线缓存和本地覆盖。默认固定 `v0.35.0`，可订阅消息并按出生轮次等待 `E2E_READY` 和后续业务消息。该路径无需 Node.js，默认 Mineflayer 行为保留。

### 修复

- 父进程退出后继续监管仍持有输出管道的子孙进程，避免并行扫描时漏掉存活进程导致收尾超时。
- Windows 深层目录下，相对启动路径过长时优先使用可安全传递的短绝对路径。
- 模板按本轮实际聊天、多人名单和汇总校验结果，受控重连使用支持延时参数的机器人内核。

## [0.23.2] - 2026-12-10

### 修复

- **velocity 经代理场景的直连入口任务构造上无效却照常注册，跑它只会挂到超时**：声明 `via` 为 Velocity 的场景同时注册直连 `e2e<Key>` 与经代理 `e2e<Key>Via<Proxy>` 两个入口，但直连对本形态结构性无意义——后端按 velocity modern-forwarding 写入后一律拒收直连玩家连接，场景桩又驻在代理侧、后端不会写出结果文件。此前误跑直连任务（包括按 task 名规律想当然地调用）只能等到超时才知道不对，且表象（超时）与真实原因（形态无效）完全脱节。现直连入口执行前 fail-fast，异常信息直接给出应使用的经代理任务名；Waterfall/Bungee 不加守卫——其直连握手仍可用于后端自测调试。回归锚点：`VelocityViaDirectEntryGuardTest`（velocity 直连失败且输出指引、waterfall 直连不受影响）。

### 重构

- **全项目反射清零（禁反射规则核销）**：① harness-core 的 Folia 调度器与 adventure 回执原先走 `getMethod`/`invoke`——目标 API 在 compileOnly 的 folia-api/paper-api 类路径上编译期全部可见，属规则点名的误判；新增 `FoliaRuntimeSupport`/`AdventureRuntimeSupport` 静态门面集中封装，门面参数用 Object 是类加载隔离所需（带类型的参数会进基类常量池，Paper/Spigot 上类验证期即加载失败），宿主版本差异不做反射探测——首次执行的 LinkageError 即探针，负结果按进程缓存。② 复位/重指状态机下沉为 `ScenarioRearmController` 纯 POJO：paper-api 插件构造链双重封锁（无参构造校验类加载器、四参构造依赖服务端加载器设施），纯 JVM 任何路径拿不到插件实例，此前测试只能靠 `Unsafe.allocateInstance` 加反射注入字段；下沉后测试用正常 `new` 直测真代码，`PersistentBatchPluginTest`/`PersistentBatchReinforcementTest` 重写为零反射 POJO 测试并新增「钩子在状态就位后回调」时序用例。③ `AttachCommand` 的 jline 类路径枚举改静态类引用、`PtyAttachConsoleSmokeTest` 依赖可见性探测改类文件资源查找。消费方兼容：protected 字段 `scenarioId`/`resultFile` 保留为只读镜像（状态机变动后基类同步），API 契约不变。回归锚点：harness-core 全部单测与根项目 `./gradlew build` 全绿。

## [0.23.1] - 2026-12-05

### 修复

- **`mavenServer` / `mavenPlugin` 的 `-SNAPSHOT` 坐标会被陈旧镜像与 Gradle changing-module 缓存遮挡（FR-26）**：此前坐标一旦解析出 jar 并镜像进 `<mc-testkit-jars>/maven/...`，后续注册期直接命中镜像、不再查询仓库；即使绕过该镜像，Gradle 默认的 changing-module 缓存也可能继续复用旧快照。仓库发布新快照后，消费方验收因此仍在旧服务端 / 旧依赖插件上运行，结论失真。现快照坐标每次重新创建并解析 detached configuration，同时关闭 changing-module 缓存；解析结果仍原子刷新到同一镜像路径，但该镜像只作为最近一次解析的落盘副本与诊断位置，不再作为后续命中的权威来源。发布版坐标的镜像命中、离线复用与零仓库访问语义不变；设置对应平台 `*_JAR` 覆盖时，被覆盖坐标即使在配置缓存构建下也不参与解析，覆盖有无作为配置缓存输入登记。

## [0.22.0] - 2026-12-02

### 新增

- **常驻批量车道：DSL 由六块演进为七块，`batch("组") { scenarios(...) }` 一次服务端起停连续判定多场景**：逐场景 `e2e<Key>` 串行时每个场景都要付出一次完整的「起服 + 关服」（数十秒），一组同后端场景逐格跑的时间成本大头全是重复起停。批量车道让一组场景**共享一次服务端起停**——桩判定写结果文件后不关服、复位幂等门待命，编排逐场景重起 bot、把桩经 console 命令通道重指（rearm）到下一幕，连续判定整组成员，省掉 (N-1) 次服务端起停。**加法、非破坏**：新增第 7 个顶层块 `batch`，既有六块语义不变，成员场景的原车道任务（`e2e<Key>` 等）照常注册并存。编排层 `e2eBatch<组>` 单任务体内「起服一次 → 逐场景循环（清旧结果 → rearm 沉降 → 起 bot 注入批量三件套 env → 守活等结果 → 收集判定不抛 → 停 bot → 场间清场钩子）→ 停服一次」；正确性红线：结果文件**超时缺席即中止整批**（封堵上一场景迟写污染新结果文件），单成员 FAIL 默认聚合跑完（`continueOnFail`）、末尾统一报错列全部明细；同后端批量与场景、批与批之间经串行边不互踩；配置期校验 V1-V10 拦下悬空引用 / 跨后端 / 无 bot / 含空白名 / driver 等 v1 不支持形态。配套契约：`rearmSettleSeconds`（沉降窗口）、`betweenScenarios(hook)`（场间清场接缝，框架只定义接缝、清什么由消费方决定）、bot 侧批量三件套 env（`MC_TESTKIT_E2E_BATCH_MODE` / `…_BATCH_SCENARIO` / `…_BATCH_RESULT_FILE`）、`ResultReader.readLenient` 非抛出版。契约见 `docs/API.md` §3.8。
  回归锚点：`BatchContractTest`（任务注册 / 串行边 / 三件套注入 / ops 并集）、`BatchValidationFunctionalTest`（V1-V10 配置期中文报错、dry-run 图序）、`BatchConfigurationCacheFunctionalTest`（配置缓存复用）、`ResultReaderTest`（lenient 口径）。
- **`harness-core` 0.5.0：常驻批量复用桩地基——判定后复位不关服、结果文件运行期重指（rearm）**：仅当 env `MC_TESTKIT_E2E_PERSISTENT_BATCH=true` 显式启用时分流，普通车道逐字节保持原样。`finish()` 在常驻批量下写结果文件后不走 `shutdown()`，延迟同款空隙后调 `resetForNextScenario()` 复位幂等门待命——这是「一次起停跑多场景」的核心，复位后下一次判定不被第一次的门挡住；新增 `rearmScenario()` 运行期重指 `scenarioId` / `resultFile`（两字段去 final 化改 volatile），让下一场景结论写到自己的结果文件不串台；rearm 复用 `E2E_CMD` 命令通道（识别 `mc-testkit-rearm` 前缀短路，不真正下发 console、不新增鉴权面，沿用 v2 双闸鉴权）；`rearmScenario` 内联 `resetForNextScenario()`——结构性消除 rearm 与判定的竞态（rearm 到达 ⟹ 上轮 finish 已 CAS，幂等重叠无害）；新增 `protected open fun onScenarioRearmed(requester, newScenarioId)` 钩子作为消费方 per-scenario bootstrap（装备发放 / READY 重发 / 超时 arm）的干净接缝；`isPersistentBatchEnabled()` 收口成 protected 可覆盖接缝便于测试。消费方桩的批量适配义务（自行复位 per-scenario 单次门、场景驱动挂业务动作而非 join 时刻、动态读当前场景）见 `docs/API.md` §3.8。主构件字节码仍 Java 8（major 52），Paper 1.7.10–1.21 加载基线不变。
  回归锚点：`PersistentBatchPluginTest` / `PersistentBatchRearmTest` / `PersistentBatchReinforcementTest`（harness-core 58 例全绿）；真实 Paper 1.20.1 端到端 go/no-go——一次起停不关服连续判定 2 场景、各写独立结果文件，对照组（不开开关）第一个判定后正常关服。

### 新增

- **Maven 坐标支持可选 classifier 四段式**：`mavenServer(...)` / `mavenPlugin(...)` 此前只接受 `group:artifact:version` 三段，同一 artifact 用 classifier 区分变体（如服务端的 `reobf` / `mojmap` 两种映射产物）的场景无法声明。现放宽为三至四段——第四段作为 classifier 参与校验，并由 `JarCache` 按 Maven 制品命名规则（`<artifact>-<version>-<classifier>.jar`）推导镜像路径，同 artifact 的不同 classifier 因此落到不同镜像文件、不会互相覆盖。原有安全口径不变：段数越界、空段、空白、路径分隔符与相对路径段一律拒绝，动态版本与版本区间同样拒绝。

### 新增

- **断线重连延迟可配：「玩家 quit → 离场 ≥N 秒 → 同身份重进」的会话状态机验收可表达（FR-36，`@wcpe/mc-testkit-bot` 升 0.4.0，见 [docs/specs/fr-36-controlled-reconnect.md](docs/specs/fr-36-controlled-reconnect.md)）**：此前内核的断线重连延迟硬编码为 3000ms（`RECONNECT_AFTER_CRASH_DELAY_MS`）——那是崩溃接管「给宕机后端端口关闭留时间」的经验值，对「玩家离场一段时间再重进」类生命周期验收（会话租约 TTL、离场任务清场、重进恢复）是硬缺口：quit 后 3 秒就被自动重连，根本撑不出业务要求的离场窗口。现开成两层配置：进程级契约 env `MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS`（缺省 3000，**向后兼容**——崩溃接管等既有场景零改动，编排不下发缺省、消费方经 `bot { env(...) }` 或 shell env 覆盖）；场景级 `reconnectOnDisconnect({ delayMs })` 逐次覆盖、仅下一次重连生效。取值合法区间为整数毫秒 `[0, 2147483647]`（Node 单个定时器上限；越界 / 非数值 / 小数 / 非整串整数回落——env 越界或误写 `30s` 回落 3000、逐次越界回落 env），否则 Node 会把定时器静默改按 1ms 排程、重连提前而场景一无所知。**语义边界**：该值只保证内核侧**客户端重连等待**（自客户端 `end` 事件起计、到发起下一次连接为止）；经代理时后端判该玩家离线可能晚于客户端 `end`，故「服务端实际离场时长」不由它保证，判定真源在桩侧按 `PlayerQuitEvent` → 重进的精确计时（客户端等待与握手只会推迟下一次连接，不能反推服务端观测窗口必然不小于 delayMs）。同身份天然成立：离线模式 UUID 按 `MD5("OfflinePlayer:<name>")` 派生，同一 bot 进程重连用同一用户名即同 UUID。纯加性变更：`reconnectOnDisconnect()` 无参调用语义不变。模板新增 `quit-reconnect` 端到端样例（桩侧三态观测状态机范式——join 采样 / quit 后 runLater 中段采样 / 重进终采；模板注释与 README 明示中段采样由 tick 排程、低 TPS 下可能晚于重进，消费方改业务断言时须纳入判定并处理该退化），见 `template/bot/src/scenarios/quitReconnect.js` 与 `template/harness` 的 `QUIT_RECONNECT` 分支。
  回归锚点：`bot-core/test/kernel.test.js`（注入假件与受控时钟、不起真服）钉——缺省 3000ms、env 覆盖、逐次 `delayMs` 压过 env 且只生效一次、非法 / 越界 `delayMs` 与越界 env 回落、边界值 `0` 与 `2^31-1` 合法、两次 `createBot` 用户名一致（同身份）、未登记时断线直接收尾不重连；`template/bot/test/quitReconnect.test.js` 钉驱动必带 `delayMs: 30000`、**先登记后 quit 的顺序**（quit 替身内断言登记已发生，变异验证：调换顺序必红）与重进后在新 bot 回确认标记。

### 修复

- **受控重连连带修两处内核缺陷（Devin Review #52 核销）**：① **离场等待挤占连接重试预算**——重连分支曾在 `end` 事件就刷新 `startedAt`，随后数十秒离场等待全被计入 `connectTimeoutMs`：等待耗尽后第一次探测失败时 `elapsed` 已含整段等待，直接判超时退出，一次重试都不发生（「离场 30s + 连接超时 10s」的配置必现）。现预算自**重连定时器触发时**起算（真正发起连接那一刻），离场等待期没有任何连接尝试、不进预算；初次登录的预算语义不变（负控用例钉住）。② **越界重连延迟被 Node 当成 1ms**——重连 env 解析只接受整串整数，负数与超 `2^31-1` 的值都能穿过并被 Node 定时器静默改按 1ms 排程，崩溃接管的 3s 等待会退化成 1ms 抢重连。现两路入口统一走 `sanitizeReconnectDelayMs`（`[0, 2^31-1]`），越界回落缺省 / env 生效值，并在 API 契约注明支持区间。回归锚点：`kernel.test.js` 新增「离场等待不占重试预算」（受控时钟推进 30s + 端口开关，变异验证：把预算刷新退回 `end` 事件该用例必红）、「初始连接预算不受影响」（负控）、「越界 env 回落 3000ms」与「边界值 0 / 2^31-1 合法」四类用例。
- **生命周期任务图序约束错序：场景钩子写入被 prepare/stage 抹掉、共享非首后端的多节点场景可并行踩踏、双入口收尾失配漏收外部进程**：一组任务编排缺陷。① 直连 / 经代理形态的 `before<Key>Scenario` 与 prepare 任务之间此前没有任何序约束，并行或顺序颠倒时钩子写入运行目录的接入配置 / 外部插件 jar 被 prepare 的目录重建抹掉（DSL 契约承诺的「运行目录准备完成后」从未兑现）；经代理 / 压测形态更彻底——钩子挂在任务层、prepare 与代理 stage 却在场景任务体内做，钩子写入**必然**被随后重建抹掉（非竞态，100% 复现，`beaconBroker` 类钩子失效的病灶）。现按形态分治：直连 `before<Key>Scenario` 补 `dependsOn(prepare)`；经代理 / 压测 / 集群统一为体内调用——全部 prepare + 代理 stage 完成后、全部进程未起前执行。② `afterScenario` 同步改为体内 `finally` 配对执行：Gradle 任务一次构建只执行一次，同一场景直连 + 经代理双入口同跑时前置钩子按入口各起一份外部进程、finalizer 触发的收尾任务却被去重成一次——先起进程的 pid 被后起者覆盖后永远漏收；现起几次就收几次。③ 共用后端的串行边此前只把**相邻**场景连成链，而 `mustRunAfter` 不传递——`stressA(s1,s2) → directX(s2) → stressB(s2,s3)` 形态下选择性运行两个压测（跳过中间场景）时链断裂、两压测并行互清运行目录互争端口；现组内改全序对加边，任意子集运行集都保有直接约束。④ 集群 / 压测场景此前只按**首个** `backendRefs` 归组——`backends("s1","s2")` 与 `backends("s2","s3")` 两场景落进不同组、无边、并行，在共享后端 s2 上互清目录互争端口；现按全部 `backendRefs` 归组。⑤ 同一场景的直连入口与经代理入口写同一运行目录、争同一端口，同被请求时此前无任何串行边；现 `e2e<Key>Via<Proxy>` 排在 `e2e<Key>` 之后。⑥ `launch<Key>Driver` / `e2e<Key>WithDriver` 补入运行期任务集，跨场景并行时 driver 不再连上另一场景的服务端。
  回归锚点：`SharedBackendOrderTest`（全序对边、跳过中间场景仍串行、共享非首后端串行、无交集不串行、同场景双入口串行）；`TaskOrchestrationFunctionalTest`（选择性运行两个压测的 dry-run 任务图序）；`ScenarioHookFunctionalTest`（直连钩子在 prepare 后、压测 / 经代理钩子不挂任务层）。
- **子孙进程数溢出误杀 fork 密集型良性进程：`descendant-count` 按「累计见过多少」计而非「当前存活多少」**：bot / 钩子进程的子孙监管表（`RunOutputSupervisor` 的观察树）此前**只增不删**——每 100ms 扫描见到的每个不同 pid 子孙都追加进表，进程退出后也不剔除。于是 fork 密集型但良性的长寿命进程（如反复 fork 短命子进程的守护看守件、driver 车道里循环拉起短命探针的真客户端），即便同一时刻只存活一两个子孙，累计见过的不同 pid 也会越过 1024 上限被判 `RUN_FAIL descendant-count`、连同整棵进程树被杀。现每轮扫描先把**确认已死**的子孙条目剔除，使溢出口径反映**当前并发存活数**而非累计值；pid 复用防护不被破坏——`ProcessHandle` 实例内部绑着启动时刻，`isAlive` / `destroy` 都先核对，复用了同一 pid 的新进程由快照以新句柄重新登记，不会被已剔除的旧句柄误代表、误杀。真正同时 fork 超出上限的并发存活子孙（fork 风暴）仍会被判溢出。另有边界竞态一并修复：快照是过去式，候选进程可能在「剔除死条目」之后、「遍历到它」之前退出——恰好顶在上限时，已退出的旧条目仍占名额、同一进程又被当新候选，即便没有第 1025 个也会误报超限。现去重按完整 `ProcessHandle` 身份（pid 相等）而非「此刻是否存活」、跳过已退出的候选、候选因表满被拦时再剔一遍死条目复核（腾出名额即准入），恰好顶在上限且有进程在剔除后正常退出的高周转守护件不再误报。
  回归锚点：`RunOutputGuardTest` 新增双向用例——「fork 密集型长寿命守护件累计 fork 超上限但并发存活极低时不误判溢出」（并经变异测试实证：禁用剔除即复现误判）与「同时 fork 超上限的并发存活子孙仍被抓」；以及边界用例「恰好顶在上限且高周转的守护件不误报溢出」。三例都先经 `admittedTotalOf` 确认监管累计观察数确曾越过上限（回归条件真触发，非空转）。夹具新增 `churn-descendant`（小批量并发循环 fork 短命孙进程）、`fanout-descendant`（一次性并发 fork 长寿命孙进程）与 `boundary-churn-descendant`（并发恒顶上限、退出即补的高周转）三种模式。

- **穿透包装层的进程追踪：启用附加控制台（`attachConsole = true`）后 serve 启动即崩、且正常停服可能误停同账号另一项目的同名后端**：三个相互关联的进程生命周期缺陷。① 服务端 / 代理的判活与收尾此前按「直接子进程」口径，而 paperclip 引导件与 PTY 分配器都是「包装进程先退、真 JVM re-parent 到系统托管」的形态——直接子进程退出被误判为服务端死亡，且真 JVM 漏杀占着端口。现改为按**真 JVM 进程树**口径追踪（`provision/ServerProcessTracker`）：穿透包装层连子孙一起判活 / 收尾，包装退出后 re-parent 的真 JVM 也会被认回。② pty4j 返回的进程不提供 `toHandle()`（继承的 JDK 方法抛 `UnsupportedOperationException`），追踪器登记时直接抛异常，导致 `attachConsole = true` 的 serve 在接入控制台前失败、且常规收尾拿不到刚起的进程；现改用 `ProcessHandle.of(pid)` 解析句柄，不依赖 `Process.toHandle()`。③ 真 JVM re-parent 后、直接进程又被回收时，Linux 上已读不到它的启动时刻，全机扫描只剩「节点名前缀」这一条认领依据——同账号另一项目仍在运行的同名后端会被误当本轮进程停掉。现启动时往 JVM 命令行注入**本轮唯一的启动令牌**（`-Dmc-testkit.launch-token=<uuid>`，自包含 jar / paperclip / classpath 三种形态都注入），穿透包装层兜底认领只认持有本轮令牌的进程；缺乏归属证据的候选一律跳过，不再仅凭节点名前缀或时间范围认领。收尾完成后会把追踪表条目与令牌登记一并移除，避免复用的 Gradle daemon 长期持有已退出的进程条目。
  回归锚点：`ServerProcessTrackerTest` 覆盖——PTY 真实进程登记 / 判活 / 收尾不抛 `UnsupportedOperationException`；包装退出但子孙真 JVM 存活时不判早夭、穿透收尾能收掉 re-parent 的子孙（负控）；「无本轮令牌的同名后端进程即便命令行相似也不得被并入、更不得被误杀」的跨项目隔离。
- **发布失败后重跑不可能变绿：三个构件的发布与建 Release 都不幂等**：`v0.18.1` 因发布凭据失效在「发布构件」一步 401 失败，凭据修好后重跑，却先后撞上两处「不可覆盖」——根构件已在别处补发成功、`gh release create` 与已存在的 Release 撞名（`Release.tag_name already exists`）。于是**一次实际成功的补发被拖成红色**，回查发布历史会误以为 0.18.1 没发出去。现四处（根插件、`harness-core`、`bot-core`、GitHub Release）统一按「远端已有该版本则跳过」处理：Maven / npm 构件查远端是否已存在该版本，Release 先 `gh release view` 探测。已存在时只打印核对信息、不再报错，因此**修好凭据后重跑即可收敛**，不必删 Release 或改版本号重来。根构件的幂等判断复用 `VERSION`（与 tag 校验同源），路径按真实 `groupId`（`top.wcpe.mc`）拼成 `top/wcpe/mc/mc-testkit/…`——漏掉 `mc` 段会永远查到 404、静默退化成「每次都重复发布」。已存在的 Release **不重写正文**：正文由 GitHub 从 PR 自动生成，重跑时区间内 PR 没有变化，重新生成收益为零，反而会覆盖人工在网页上补的说明。

## [0.20.0] - 2026-11-26

### 新增

- **`fail(message, facts)` 重载：FAIL 结果支持明细键字段，与 `pass(message, facts)` 对齐**：此前桩判 FAIL 只能写一句话，磁盘结果键的明细全挤进 message；现 `ResultWriter` / `HarnessPlugin` / `Outcome` 三处各加 `fail` 的 `Map<String, String>` 重载，明细键与 PASS 同口径写入结果文件（`fail` 键逐个落盘、键名同样做合法性校验）。纯加性变更：旧 `fail(message)` 行为不变，消费方既有场景零改动。

### 安全

- **console 命令通道（`E2E_CMD`）补上鉴权——此前任何入服玩家发一条插件消息即得 console 全权**（offline serve / 手测模式下是真漏洞）：协议升 v2 `E2E_CMD:<token>:<id>:<command>`，双闸校验——①通道令牌：编排每构建用 SecureRandom 生成，经 `MC_TESTKIT_E2E_CMD_TOKEN` 同时下发给后端桩与 bot 进程 env，桩侧未配置或请求令牌不符即拒绝（fail-closed，不设 legacy 旁路）；②发送者名单：`MC_TESTKIT_E2E_CMD_SENDERS`（逗号分隔，编排下发本轮 bot 用户名）不在名单内的发送者同样拒绝，名单为空串时按「无 bot 场景」拒绝一切请求。令牌不进日志、不进回执。bot 侧 `sendCommandPayload` 默认读 `MC_TESTKIT_E2E_CMD_TOKEN`（可显式传第 4 参），缺失时在发送前中文报错而不是等超时。**破坏性**：v1 帧 `E2E_CMD:<id>:<command>` 不再受理——`@wcpe/mc-testkit-bot` 与 `harness-core` 须同版本配套使用（本版配对为 harness-core **0.4.0** + bot **0.3.0**，旧 bot 发 v1 帧一律被拒）。

## [0.20.1] - 2026-11-27

### 修复

- **输出泵读侧 IOException 不再误判构建失败，且豁免范围收窄到 read 本身**：收尾杀进程时 Java 进程流关闭竞态必然抛 Stream closed，此前被外层 catch 当输出故障判败；现 read 处就地豁免视为预期终结。写侧与截断回调抛出的 IOException 不再被同一 catch 掩盖，如实判败。

## [0.19.0] - 2026-11-25

### 新增

- **driver 车道：通用进程驱动 DSL（`scenario { driver { } }`），编排像管 bot 一样管真客户端 / 外部驱动进程**：`DriverSpec` 声明消费方自带的任意可执行命令——`command`（必填）+ `args(...)` + `env(name, value)` + `workDir`（相对工程根）+ `killTimeoutSeconds`（默认 15）。calcite 真客户端、自研压测器、外部探针不再需要消费方自己写 Gradle 任务拉进程并自管生命周期。生命周期语义按 A 方案实证口径定死：场景结束（PASS / FAIL / 中断）必收尾——温和 destroy、限时未退升级强杀，杀不净由进程监管判本次执行不可信；「完成即退出」（真客户端观测端口由开转关后退 0）由 driver 自己兑现，判定权仍在结果文件。新增任务 `launch<Key>Driver`（在服务端就绪门之前拉起，driver 自行重试等端口开放）与聚合 `e2e<Key>WithDriver`；产物同 bot 口径——`driver-<key>.log` / `driver-<key>.pid`（带启动时刻）落结果目录、台账登记 `driver/<key>` 供 `stopE2eProcesses` 跨轮收尾、输出经同一输出预算计限额。契约 env 新增 `…DRIVER_HOST` / `…DRIVER_PORT` / `…DRIVER_SCENARIO` / `…DRIVER_BACKEND_NAME` / `…DRIVER_ROLE` / `…DRIVER_RESULTS_DIR`，业务 env 原样透传。多 driver 用具名 `driver("<角色>") { }`（角色名须唯一），driver 与 bot 可同时声明、独立起名独立收尾。当前只支持直连单后端场景：经代理 / 集群 / 压测声明 driver 在配置期中文报错（另行扩展，不静默忽略）；`command` 空白、`killTimeoutSeconds <= 0`、角色名重复同样配置期中文报错。`argsFromFile(path)` 支持从构建期冻结的启动模板读参数（每行一个参数，读在拉起时刻）；`launchAfterReady = true` 声明分阶段拉起——该 driver 不在就绪前起跑，改由 verify 在后端端口可连后体内拉起（LAN Host→Join 类先等上游信号再放下游的拓扑；应用级就绪回执仍由 driver 脚本自重试）。`recordEvidence = true` 声明录屏 / 截图证据：注入 `…RECORD=1` + `…RECORD_DIR`（默认 `<结果目录>/recordings/`），driver 用自己的捕获能力落证据（calcite 走自身截图、服务端侧走 ffmpeg 屏幕捕获），JVM 套件可读 harness-core 新 `McTestkitRecorder`（`available()`/`screenshot`/`start`+`stop`）；可选降级是硬规则——ffmpeg 缺失、无显示环境或未声明时只告警返回 null，测试照常 PASS、永不改判定，无头环境正确跑。契约见 `docs/API.md` §3.1 / §3.2 / §3.3；校验回归锚点 `DriverValidationTest`、降级锚点 `McTestkitRecorderTest`。

## [0.18.1] - 2026-11-25

### 修复

- **上轮结果文件残留导致假通过（#21）**：判定只看「结果文件是否存在」，而清理上轮结果的时机不足，上一轮的 PASS 会被当成本轮的通过——这类假通过不报错、不告警，只在日志里打一行「通过」。三处缺口：直连 / 经代理的 `runBackendForeground` 全程不清理（清理只在 `prepareE2e<场景>` 里做，而它一次构建只跑一次，两个入口又共用同一个 `<场景>.properties`，故同一条命令里请求两个入口时，第二个入口一进轮询就读到第一个写下的旧文件）；集群路径 `if (exists()) delete()` 丢弃返回值；压测路径 `takeIf { it.exists() }?.delete()` 同样丢弃返回值——文件被句柄占用时 `delete()` 返回 false，随后轮询立刻命中旧文件。现抽出 `deleteStaleResult` 作为统一严格口径（删不掉即抛中文错并说明后果），三处统一到它，直连路径在起服前补一次清理。回归锚点：`StaleResultCleanupTest` 覆盖能删即删、不存在不创建、删不掉必抛、不冒充删除成功，以及两个入口共用结果文件时两次起服前都清掉。
- **pid 文件缺少身份校验，pid 复用时误杀无关进程（#20）**：`stopProcessByPidFile` 读到 pid 后不做任何校验就 `destroy()`，而 pid 文件是跨轮次残留物，OS 会把旧进程的 pid 回收给新进程——陈旧 pid 文件一旦指向无关进程，收尾就会杀掉用户自己的 IDE / 数据库 / 另一个项目。同仓库的进程台账路径早已用「命令行 + 启动时刻」核对，两条路径安全等级不一致。现 pid 文件带启动时刻（`writePidFile`，兼容旧的单行文件），收尾前核对活进程启动时刻，不一致或拿不到即拒杀并清理陈旧记录；四处裸 `writeText(pid)` 全部改走 `writePidFile`。
- **进程生命周期缺口（#23）**：① `startProxyBackground` 只写 pid 文件不登记台账，`e2e<Key>Via<Proxy>` 的代理在 daemon 被强杀后存活，而下一轮 `stageProxyRuntime` 会整删代理运行目录（pid 文件随之消失），代理永久占着端口让之后每轮 `bind failed`；② `recordProcessedPid` 失败时不强杀刚起的进程，而调用方的赋值发生在函数返回之后，该进程成了 finally 收尾列表之外的孤儿；③ `launchBots` 用 `map { launchBotProcess(...) }`，第 N 个失败时前 N-1 个句柄随异常丢失，残留 node 进程继续重连干扰判定（压测同型）；④ 台账读改写无跨进程保护，Gradle 多 worker 时后写者整表覆盖会静默冲掉前者记录，丢记录毫无日志；⑤ `SharedBackendOrder` 只按后端名分组，但代理运行目录全局唯一、`stageProxyRuntime` 每轮整删、端口共用，两个后端不同但同经一个代理的场景会并发踩踏。现分别为：代理改走 `recordProcessedPid`；登记失败先 `destroyForcibly` 再抛；多 bot 先累积本地列表、异常路径先收掉已起的；台账读改写持 `<台账>.lock` 的文件锁（拿不到锁时降级无锁，不让起服因台账失败）；分组维度加上代理名取并集。
- **配置期校验缺口（#22）**：后端名 / 代理名 / serve 名都有完整校验，唯独场景名没有——重名在 `tasks.register` 时抛英文错误、`scenario("a-b")` 与 `scenario("aB")` 折名后撞任务名、空名让任务名与结果文件名退化、含路径分隔符让桩写到不存在的子目录；端口只查冲突不查范围，`port = 70000` 配置期放行、起服 `bind` 失败后却被 `PortGuard` 翻译成「已被占用」；后端 / 代理名精确相等查重，`s1` 与 `S1` 在大小写不敏感文件系统上指向同一运行目录并互相清空；单后端场景的 `via` 不校验路由，bot 被代理以「找不到默认服 / 回退服」反复踢掉直到超时。四项全部补齐为配置期中文报错。
- **模板与桩的不一致（#24）**：① `bot-command` 场景「超时即通过」——bot 已被踢 / 聊天被插件拦截 / 被限流都会表现为「没等到拒绝」，从而被判成 OP 生效；现改为必须有正面证据（以 console 身份读回玩家真实游戏模式），超时不再构成通过理由。② 结论经 `bot.chat` 回传，原版 chat 单包上限 256 字符，超长的包在服务端解码期被丢弃并断开玩家，桩会一直等到 `scenario-timeout-seconds` 才报「场景执行超时」；新增 `sendChatSafely` 截断并标注（`@wcpe/mc-testkit-bot` 随之升 0.2.1——远端 0.2.0 已发布且不可覆盖，不升版本新 API 永远进不了消费方）。③ DSL 的 `scenario("...")` 与桩的 `ScenarioName` 对不上时，异常在调度器 lambda 内被吞、结果文件永不写出，编排干等 600 秒报「桩未写出结果」；现改为启动期解析、失败立即写中文 FAIL 并列出两处可选值。④ `plugin.yml` 的 `folia-supported` 被复制粘贴写了两遍。⑤ `shutdown-delay-ticks` 是假旋钮（只读不用），导致「先写结论、后发回执」顺序失效；基类加可覆盖的 `shutdownDelayTicks()` 并真正延迟关服。⑥ 断言与取证的重名检查是单向的，先登记取证再登记同名断言会让断言永远不被执行；补反向查重。⑦ Folia 没有 `BukkitScheduler`，异步断言在 `runTaskAsynchronously` 处抛异常被区域线程吞进日志，只表现为「断言永远超时」；新增 `runAsync()` 按运行时选路，取不到调度器时退回守护线程，断言体抛 `Error` 也转成明确失败。
- **`bot-command` 在 MC 1.8–1.12 上取证必然失败，把假通过换成了假失败（#24 后续）**：上一轮修「超时即通过」时选了 `data get entity <玩家> playerGameType` 作正面证据，但 `/data` 是 **1.13** 才加入的命令，而框架的 bot 支持下限是 **1.8**（`MinecraftVersionGroup.BOT_SUPPORT_FLOOR`）——1.8–1.12.2 上这条取证必然报「未知或不完整命令」，于是一个本来能通过的场景会被判 FAIL；假失败有人查，但同样是错判。现按服务端版本选路：**1.13+** 仍用 `/data` 读回数值（`1` 即 creative）；**1.8–1.12** 改看 `/gamemode` 的**成功回显**——这些版本成功时会回一句 `Set own game mode to Creative Mode`（1.13+ 反而静默），这句话本身就是「命令确实被执行」的正面证据，比「没等到拒绝」强得多。版本取 `bot.version`（mineflayer 在连接协商完成后按服务端 ping 回填的真实版本，直连与经代理都准），缺失时回落 `config.version`（编排只在经代理时下发，直连传 null）。两条路都拿不到证据时仍判失败，绝不退回「没等到拒绝就算通过」。另加一层兜底：判定为 1.13+ 但 `/data` 执行失败时（如代理下拿到对外版本而实际后端更老）回退尝试回显，两条都失败才判失败，结论里同时给出两条原因，避免只报一条误导排查。
  回归锚点：`template/bot/test/botCommandGameModeProbe.test.js` 用注入的 `waitForMessage` / `execCommand` 替身覆盖 16 项——1.13 / 1.20.1 走 `/data` 且只在读到 `1` 时通过、读到 `0` 判失败；1.8 与 1.12.2 **一次都不发** `/data`、改用回显判定，且无回显时判失败；`/data` 失败时回退回显，两条都失败时结论含两条原因；另覆盖版本来源优先级与缺失 / 非法版本串的选路。

## [0.18.0] - 2026-11-21

### 新增

- **bot 与钩子进程的输出字节预算（FR-34，[ADR-0029](docs/adr/0029-bot-output-budget-and-run-ownership.md)）**：bot 与场景钩子后台进程的输出此前用 `Redirect.appendTo` 交给内核直接写文件，JVM 不经手，既没法计数也没法中断——曾出现 9 个 bot 日志合计 130 GiB、直到磁盘写满才停的事故。现改为管道 + 有界泵按字节计数，分两级：单个日志文件默认 64 MiB，到上限只截断这个日志（末尾写一行 `[OUTPUT_LIMIT] limit=per-sink`，之后的输出读出来丢掉，构建结束时告警），不判失败；整个构建默认 1 GiB，到上限写 `[OUTPUT_LIMIT] limit=run`、结束本次构建监管的全部 bot 与钩子进程并判失败，桩或导演已判 PASS 也一样。两道上限可用系统属性 `mc.testkit.bot.log.limit.bytes` / `mc.testkit.bot.log.runLimit.bytes` 或环境变量 `MC_TESTKIT_E2E_BOT_LOG_LIMIT_BYTES` / `MC_TESTKIT_E2E_BOT_LOG_RUN_LIMIT_BYTES` 调整（上界 16 GiB）；日志个数与受监管进程数不设上限，压测一次起数百个 bot 照常运行。同一监管器还把非零退出、超过监管期限、子孙进程继承输出管道、构建结束时仍未收尾判为失败；钩子拿不到预算时拒绝执行外部命令，不退回无上限写盘；本次构建已判失败后，场景后钩子起的收尾进程照样启动。**破坏性**：整个构建的 bot / 钩子输出合计超过 1 GiB 以前不失败、现在失败；单个日志超过 64 MiB 的部分不再落盘。输出量大的消费方需调高上限。服务端日志不在此列。
  每个结果目录的 `output-run.state` 记录最近一次构建对该目录输出的所有权，构建进行中的记录带上跑这次构建的 JVM（pid + 启动时刻）。下一次构建只在上一次可能仍有进程在写时以 `RUN_FAIL prior-output-owner-not-successful` 拒绝接手并保留原记录：持有记录的构建还在跑、没收尾就结束的构建在进程台账里留下了仍存活的 bot 或钩子进程、收尾无法确认，或记录在案的残留进程仍存活；报错按情形给出恢复办法（跑 `stopE2eProcesses`、等持有者结束，或确认后删记录）。上一次失败但其进程都已确认结束，或没收尾就结束（构建被强杀、断电）但台账里没有它留下的存活进程时，只告警、照常接手；连跑多格时一格失败或被强杀，不再拖垮后面各格。新增固定名任务 `stopE2eProcesses`，不论声明了哪些拓扑都注册，只有直连场景的工程也能收尾：按进程台账与状态记录核对身份后，收掉之前的构建留下的全部后端、代理、bot 与钩子进程（连同子孙进程），不按 pid 文件停，不碰本次构建仍在监管的进程；同一条命令里的场景与 serve 任务排在它之后，`./gradlew stopE2eProcesses e2e<场景>` 就是先收尾再开跑；直连场景端口被占时的报错也指向它。`stop<场景>Cluster` / `stop<场景>Stress` / `stop<名字>Serve` 等停任务与场景后清理任务同样不接手结果目录、不受拒绝影响。bot 与场景钩子进程登记进程台账：停任务先让进程监管停掉本次构建起的 bot，再按台账核对身份后收掉之前的构建留下的进程（连同子孙进程），最后收掉记录里收尾时没停下的进程，之后的构建自动接手；只有旧版本写下的 `RUNNING` 与 `live=unknown` 才需要确认后手工删除。场景与 serve 收尾只停本次构建起的 bot，不再因别的 bot 判失败。契约见 `docs/API.md` §3.7，工作规格见 `docs/specs/fr-34-bot-output-budget.md`。
  回归锚点：真实 TestKit 构建里两次钩子输出合计越过构建上限，断言导演判 PASS 后任务仍失败、落盘字节不超过上限，且第二次构建照常接手、因同样越限再次失败而不是被上一次连坐；伪造旧版本写下的、没有持有者的 `RUNNING` 记录，断言连续两次构建都被拒、记录不被改写，删除后恢复，同样的记录下停任务照常执行；伪造持有者已退出的 `RUNNING` 记录并在台账里登记一个存活的 bot，断言构建被拒、报错指向 `stopE2eProcesses` 并列出该 bot，跑完后 bot 被收掉、下一次构建自己接手并以 `CLOSED_OK` 收尾；持有者仍存活时断言构建被拒并提示等它结束，持有者退出后下一次构建自己接手；伪造上一次构建留下的 bot（登记在台账）与记录里没停下的进程，断言停任务把两者都收掉、台账清空、之后的构建接手并以 `CLOSED_OK` 收尾；只有直连场景的工程里同样伪造残留的后端、bot 与没停下的进程，断言拒绝接手时报错指向 `stopE2eProcesses`，跑完后三者都被收掉、下一次构建自己接手；`stopE2eProcesses` 与场景写在同一条命令里时不论顺序都排在场景之前；单个日志超长时只截断该日志、子进程自己跑完、构建不判失败；数百个日志与数百个受监管进程不触发数量上限；接手规则的各分支（旧格式、`live=unknown`、所列进程仍存活、持有者存活 / 已结束 / 就是当前 JVM、台账里有无存活进程、超长、CRLF）另有纯函数单测。
- **场景级结果等待上限 `resultTimeoutSeconds`（FR-32）**：编排等桩写出结果文件的上限此前写死为 600 秒（`McTestkitTasks` 里的私有常量，直连 / 经代理 / 集群共用，压测在 `durationSeconds` 之外再加它），消费方没有任何办法调整。场景本身就要跑 10 分钟以上时（如长时间性能窗口），任务会在场景跑完前被强制结束，报「桩可能未正常收尾 / 启动失败」，报错与真实原因对不上。现可用 `scenario { resultTimeoutSeconds = N }` 按场景声明，默认仍是 600 秒（`McTestkitDefaults.RESULT_TIMEOUT_SECONDS`），未声明的场景行为不变；配置期校验须 >0。超时报错带出实际上限，并提示场景本身要跑更久时调大该值。压测场景的语义不变：先等 `stress.durationSeconds`，再额外等 `resultTimeoutSeconds`。场景 bot 与场景钩子后台进程的监管期限由同一上限推出（再加 600 秒宽限，压测另加 `stress.durationSeconds`），长场景不会在中途被判 TIMEOUT；serve 人机混场的 bot 不设期限，随 serve 或构建结束收尾。工作规格见 `docs/specs/fr-32-scenario-result-timeout.md`。
  回归锚点：新增 TestKit 用例用一个只占端口、不写结果的探针后端跑直连 `e2e<Key>`，场景声明 3 秒上限，断言任务很快失败且报出「在 3s 内未写出结果文件」——编排若仍按 600 秒等，该用例会因耗时断言与超时而失败；另有配置期校验用例覆盖单后端 / 集群 / 压测三类场景的非正数拒绝。
- **后端持久运行目录 `runDirectory`（FR-33）**：后端此前只能在 `<buildDir>/mc-testkit/run-<后端名>` 里起服，每轮除运行库缓存外全部清空，上一轮的世界和插件数据没法留给后面的测试。现可用 `backend("s1") { runDirectory = "run/s1" }` 声明持久目录（相对工程目录或绝对路径），该后端就在那里起服且不再每轮清空；未声明的后端行为不变。每轮仍会铺模板、重写端口 / eula / 离线模式等权威配置、合并 bot 的 `ops.json`、注入本轮插件；上一轮由框架注入的 jar（记在目录内 `.mc-testkit-injected-plugins` 清单里）会先移除，依赖升版后不会新旧并存，消费方自己放的 jar 不受影响；`server-libraries/` 与残留 `*.pid` 照常清掉；上一轮经代理留下的 bungeecord / velocity 转发开关会先复位，避免直连场景被拒。注册期拒绝工程目录本身或其上级、与 `<buildDir>/mc-testkit` 重叠、多个后端共用或嵌套的目录。`backendRunDirectory()` 访问器与钩子的 `backendRunDir()` 同步返回该目录。工作规格见 `docs/specs/fr-33-backend-run-directory.md`。

### 修复

- **直连场景（`e2e<场景>` 与 `e2e<场景>Via<代理>`）的前台服务端不登记进程台账，任务被取消也不收掉**：前台起的后端只由 `ServerLauncher` 写了 pid 文件，没有登记进程台账；等结果时任务被取消（线程被中断）也不杀进程。Gradle 被强杀或 Ctrl+C 后，服务端会一直跑到场景结束（性能场景长达数十分钟），占着端口、还可能往结果目录写结果文件，停任务也找不到它。现在后端起来后按 `backend/<名字>` 登记进程台账（与集群、serve 同一套）；等结果时正常结束、超时、出错或任务被取消，都连同子进程收掉后端并删掉 pid 文件。构建被强杀留下的服务端由 `stopE2eProcesses` 按台账核对身份后收掉。
  回归锚点：新增 TestKit 用例用探针服务端跑完直连场景，断言台账里有这条记录、运行目录里的 pid 文件已删。

## [0.17.2] - 2026-11-08

### 修复

- **开启 Isolated Projects 的消费工程在配置期就崩：`mcTestkit.botDir` 用 `project.findProperty(…)` 取属性，会沿项目层级上溯到父项目，报 `cannot dynamically look up a property in the parent project`**：`findProperty` 会在当前 Project 找不到时继续向父项目查，而 Isolated Projects 禁止这种跨项目访问。改为 `project.providers.gradleProperty(…)`：它只读本构建的 Gradle 属性（含 `-P` 与 `gradle.properties`），对 `mcTestkit.botDir` 这种命令行开关**语义等价**，且对配置缓存友好（与 `ci.yml` 已在跑的配置缓存校验不冲突）。
  **同类缺陷有两处、都在 `apply` 的配置期执行**：`executionContextOf` 与 `registerFixedTasks` 里的 npm-install 任务注册。两处只要剩一处用 `findProperty`，IP 下照样报错——只改一处等于没修。现两处统一：后者直接复用前者已解析好的 `ctx.botDir`，顺带消除了重复解析（原先同一属性在配置期被解析两次）。
  回归锚点：新增 TestKit 用例以消费者身份用 `-PmcTestkit.botDir=<目录>` 驱动 `help`，断言配置期成功且不出现父项目属性上溯报错——两处中任一回落成 `findProperty`，该断言与构建都会失败。

### 变更

- **PR 门禁按变更性质分级，发版与纯文档更新不再强制走 PR（[ADR-0028](docs/adr/0028-pr-gating-by-change-nature.md)，取代 ADR-0018 决策 1）**：此前「一切改动（功能、修复、重构、文档、发版）都必须经 PR」属实过严——发版提交只改根 `VERSION` 与 `CHANGELOG` 的段落定稿（零代码），却要先开分支、开 PR、等一轮 `构建与测试（插件）`（约 5.5 分钟）+ `Windows PTY 构建与测试`（约 6 分钟），而**打 tag 后的 `release.yml` 本来就会再跑一遍 `./gradlew build`**，那一轮 CI 对发版而言几乎完全重复；纯文档改动（错别字、措辞、链接失效）天然不可能让构建变红，同样在收 6 分钟的流程税。现改为分级：**发版提交**（`chore(release): 发布 X.Y.Z`）与**纯文档更新**（只改 Markdown、不碰代码 / 构建脚本 / CI / 配置）可直接推 `master`；**其余一切代码改动**——`feat` / `fix` / `refactor` / `perf` / `test` / `build` / `ci`，以及任何触碰 `src/**`、`*.gradle.kts`、`.github/workflows/**`、`bot-core/**`、`harness-core/**`、`template/**` 的提交——**仍必须走 PR** 且必需检查全绿。**一个提交里只要含代码文件就不算纯文档**（「顺手带一点代码」不豁免）。squash、`required_linear_history`、禁止本地 `publish` / 手建 Release 等约束全部不变；`ci.yml` 仍监听 `push: master`，直推后照跑但降为**事后告警**。
  **须知晓的代价**：① 要落地此规则必须把分支保护的 `enforce_admins` 关掉（否则管理员也推不上去），这意味着**分级靠纪律而非服务器强制**——判断标准只有一条：这个提交是否触碰了代码 / 构建 / CI；② `--generate-notes` 只汇总该 tag 区间内的 PR，故直推的发版提交与文档提交**不会出现在 Release 正文里**（判定可接受：发版提交是元数据不是变更内容，此前出现在列表里反而是噪声；真正的代码变更照旧走 PR、照旧被汇总）。

## [0.17.1] - 2026-11-08

### 修复

- **`@wcpe/mc-testkit-bot` 的新增能力从未发布到 npm 源，照模板接过的人一跑就报模块找不到（FR-09 / FR-30 / FR-31）**：远端 npm 源长期停在 `0.1.0`，其 tarball 里**不含** `src/lib/commands.js` 与 `src/lib/exec.js`——而 `template/bot` 的 `execCommandDemo` 已经 `import` 了 `lib/exec`，依赖却写 `^0.1.0`。也就是说模板是"拷走即可用"的说法在这一点上不成立。原因不是漏执行，而是**整条发布链路缺失**：`.github/workflows/` 里没有任何 npm 发布步骤，`docs/` 也没记录发布方式，只能靠手工 `npm publish`，且当时本机凭据已失效。现发布 `0.2.0`（纯新增 API，按 SemVer 升 minor，与 `harness-core` 对齐），并把发布纳入 `release.yml`：打 tag 时自动发布，用 `-p`/`npm publish` 各自独立版本，配「远端已有该版本则跳过」的幂等判断（npm 版本不可覆盖）。幂等判断刻意用 HTTP 读 registry 元数据而非 `npm view`，因为后者会被运行器上残留的 npmrc 配置干扰而非零退出，把「已发布」误判成「未发布」并触发重复发布。
- **`template/README.md` 声称「本机 npmrc 已配 `@wcpe:registry`」，实际没有任何地方配过**：不声明作用域源时 `npm install` 会去公共 registry 找 `@wcpe/*` 并报 404。现改为给出可直接粘贴的一行配置，并点明该包**匿名可读**（公开源不需要凭据，只有 `npm publish` 才需要），以及本机若残留过期 `_authToken` 反而会让安装报 401。

## [0.17.0] - 2026-11-03

### 新增

- **插件消息 console 命令通道（`E2E_CMD` 协议，FR-30，[ADR-0027](docs/adr/0027-bot-command-channels.md)）**：新增一条 bot ↔ 桩的结构化命令通道，走 Minecraft 自定义 payload（插件消息）而**不走聊天**——不污染其他玩家聊天记录、无 256 字符硬上限（长命令此前会被**静默截断**）、测试控制流对玩家不可见。机器人发 `E2E_CMD:<id>:<command>`，桩侧以**服务端 console 身份**执行并回 `E2E_CMD_DONE:<id>:<PASS|FAIL>:<output>`，解决「mineflayer 拿不到 console 身份」与「靠聊天文本解析命令结果既脆弱又不完整（`/save-all` 这类根本不写聊天）」两个缺口，与 FR-29 的 OP 通道互补——OP 走玩家权限路径，本通道走服务端权限。协议常量与拼接 / 解析辅助新增在 `McTestkitProtocol`（`COMMAND_PREFIX` / `COMMAND_DONE_PREFIX` / `COMMAND_CHANNEL` / `commandRequest` / `commandDone` 等）。**回执按「最多切 4 段」解析**：`<output>` 是最后一段、可含冒号（如 `minecraft:stone`），按无上限切分会把它截断且看起来「有输出」——属静默失真，解析规则已写进 KDoc 与 `docs/API.md` §3.4.1。
  桩基类 `McTestkitHarnessPlugin` 在 `onEnable` **自动**接入入站 + 出站通道，消费方零接线；收到请求后**投主线程**执行 `dispatchCommand`（与既有服务端断言的线程约定一致——命令读写世界对象，Folia 跨线程会抛线程检查异常、Paper 的 `AsyncCatcher` 也会拦）。`<output>` 是**命令的真实业务输出**：桩优先用 Paper 的 `Server#createCommandSender(Consumer<Component>)` 取 sender——它返回的 `FeedbackForwardingSender` 会把命令写的每一行转给消费者，而 `VanillaCommandWrapper.getListener` 对该类型有专门分支（走 `asVanilla()`），命令照常执行（反编译 1.20.1 服务端确认，非推测）。该 API 自 Paper 1.16 起提供，纯 Spigot / 更早 Paper 上不存在，此时**降级**为真实 console 发送者、`output` 退化为执行结果说明（命令照常执行，只是拿不到业务输出）；用反射调用是为了不在缺该方法的服务端上抛 `NoSuchMethodError`，把降级变成崩溃。通道名 `mc-testkit:cmd` 对 1.13+ 的 `namespace:path` 与 1.12- 的裸字符串两种格式都合法，无需按版本分支。
  机器人侧新增 `@wcpe/mc-testkit-bot/lib/commands` 通信原语 `sendCommandPayload` / `waitForCommandResult`。它在首次发送前用 mineflayer 的 `registerChannel(…, custom=true)` 声明通道——**这一步不能省**：服务端把回执发给某个玩家前会检查该玩家是否声明过接收该通道（已核对 Paper 1.20.1 / 1.20.4 的 `CraftPlayer.sendPluginMessage`；旧版未逐一核对，但声明通道是协议标准动作），未声明则**静默丢弃**，机器人侧只会看到超时。「发命令 → 拿到结构化结果」的高层封装 `execCommand` 属 FR-31，本层不做。
- **bot 原版 OP 提权（`bot { op = true }`，FR-29，[ADR-0027](docs/adr/0027-bot-command-channels.md)）**：`BotSpec` 新增显式开关 `op`（默认 `false`）。开启后框架在**起服前**按该 bot 的实际用户名写后端运行目录的 `ops.json`（`level` 4、绕过人数上限，`uuid` 按离线模式 `MD5("OfflinePlayer:<name>")` 派生），机器人因此能以普通玩家身份执行 `/gamemode`、`/give`、`/tp`、`/execute` 等需要权限的命令，并完整走一遍服务端的玩家权限检查路径。解决的是「机器人发命令永远只收到『你没有权限』」这一结构性缺口——此前框架一处也不写 `ops.json`，消费方只能自己在模板里塞一份，而 `uuid` 算错会被服务端**静默忽略**（不报错、不告警，命令就是不生效），是典型的「踩了才知道」的坑。
  覆盖直连 / 经代理 / 集群 / 压测的**每个后端**（N 个后端各一份）；`count > 1` 的同质复制展开成 N 个用户名一并提权，压测按 `<基名>_s<服序号>_<bot序号>` 派生。用户名一律复用 `BotProcessPlanner` 的派生规则，保证写进 `ops.json` 的名字与真正起进程用的名字完全一致（对不上人等于没提权）。消费方模板自带 `ops.json` 时**合并而非覆盖**：保留其全部原条目、只追加缺失的 bot，覆盖会静默剥夺已有的 OP；已有文件顶层不是 JSON 数组时起服前中文报错，不静默覆盖。1.7.10 本身不支持 bot，静默跳过（不写文件、不打日志）。权限是显式开关而非默认全开——默认提权会静默放大权限并掩盖「这个场景其实不该需要 OP」这一信息。
- **机器人命令执行 API（`execCommand` / `execCommands`，FR-31，[ADR-0027](docs/adr/0027-bot-command-channels.md)）**：新增 `@wcpe/mc-testkit-bot/lib/exec`，把上一版的命令通道通信原语包成「发一条命令 → 拿到结构化结果」的一行调用——场景代码不再需要手写 `E2E_CMD:` 前缀、自己生成请求 id、处理超时、解析回执格式（这三件事此前每个消费方都会各自写错一遍）。`execCommand(bot, command, { timeoutMs })` 返回 `{ ok, output }`，`execCommands(bot, commands, { timeoutMs })` 按序执行并在任一条失败时停下、返回该条，`commands` 元素可以是字符串或 `{ command, label }`（带 `label` 时失败说明能说清「第几步是哪件事」）。
  **两个函数都不 reject**：超时、空命令、`bot` 未连接、发包失败都不是「异常」而是场景要写进日志并据此判失败的**正常结果**，做成 reject 会逼每个调用方各写一遍 `try/catch`，漏掉的那条要等场景超时才暴露。
  **失败说明说真话**：超时时 `output` 带命令原文、超时毫秒与最可能的原因，并点明「可能是桩未装载该通道」——旧桩（`harness-core` 版本过旧）收不到请求与命令真的没执行，在机器人侧看起来**完全一样**（都是超时），不点明就会往错的方向排查。空命令 / 非字符串命令 / `bot._client.ended`（未连上或已断开）/ socket 已关闭一律**提前拦下、不发包**——断线时 `minecraft-protocol` 的 `write` 会静默丢弃（序列化流不可写即 return），不预检就只能干等一个注定不来的回执。请求 id 由 API 内部生成（时间戳 base36 + 单调递增序号，不含冒号），同一 bot 上并发调用时互不相同，回执不串台。
  **`output` 是命令的真实业务输出**（Paper 1.16+，见 FR-30 条）：`ok: true` 表示「命令被服务端接受并执行」，`output` 里是命令实际打印的内容；旧服务端上退化为执行结果说明。它仍**不**表示「世界状态已符合预期」——那要由服务端断言或桩自行检查世界状态来回答。`template/bot/src/scenarios/execCommandDemo.js` 提供照抄用示范（action `exec-command-demo`），并说明这条通道不要求 bot 有 OP、而 `bot.chat('/cmd')` 那条要求。两个导入路径都可用：`lib/exec` 是本体，`lib/commands` 另给了惰性别名（ADR-0027 第三部分的示例写的是后者，已接受的 ADR 正文不改，故两条路都通、是同一份实现，不构成加载期循环依赖）。
- **`harness-core` 0.2.0：服务端断言登记表，并把取证（probe）与断言（assertion）分成两条通道**：此前桩只能把"想看一眼"的取证明成断言，而断言一旦返回 `pass` 就写结果文件并关服——机器人随后上报的真实 `FAIL` 打在已关闭的服务端上根本到不了，**真实失败被自己的取证结论洗成通过**（真机出现过：恒 PASS 的名字解析探针掩盖了"状态挂不上"的失败，多次"全绿"含假绿）。现新增 `McTestkitServerAssertions` 承载断言登记，基类补 `registerServerAssertion`（判定，写结果文件并关服，语义不变）与 `registerProbe`（只经 `E2E_PROBE_RESULT:<name>:<text>` 回显给触发者，**不写结果文件、不关服**，判定权留在机器人/编排侧）。二者共用触发前缀与命名空间，重名在**登记期**（onEnable）即中文报错——若放任同名，取证会永久遮蔽断言、该断言次次不执行而表现为"永远超时"。纯新增：既有 `pass` / `fail` / `onHarnessEnabled` 等 API 与「继承基类自行判定」的路径完全不变（SemVer minor）。

### 已知限制

- **不支持在工程评估完成后才应用本插件（晚挂载）**：`McTestkitPlugin.apply` 依赖 `project.afterEvaluate` 等待 `mcTestkit { }` 求值完毕再装配任务；若工程已评估完成才 apply（消费方在 `gradle.projectsEvaluated` / 其它工程的 `afterEvaluate` 里 apply，或基座构建晚挂载），Gradle 会直接抛 `Cannot run Project.afterEvaluate(Action) when the project is already evaluated.`，构建在配置期失败。**这是刻意的**：插件契约要求「先 `apply` 再配置」——`mcTestkit { }` 扩展由 `apply` 创建，晚挂载时消费方的声明必然发生在装配之后，即便把崩溃改成静默继续，声明也会被丢弃，反而把「配置没生效」伪装成「配置好了」。故此处保持显式失败，不做兼容。请改用 `plugins { id("top.wcpe.mc-testkit") }` 正常应用。

### 说明

- **`acceptance-driver` 的 `compileTestKotlin` 任务图里出现 `:ui:ui-server:test` 与本插件无关**：该边来自消费方脚本自身的 `:platform:bukkit:plugin` 里 `tasks.named<Jar>("jar") { dependsOn(":ui:ui-server:test") }`（「打 Bukkit 包前先跑内置 UI/HUD 编译回归」），而 `acceptance-driver` 以 `compileOnly(project(":platform:bukkit:plugin"))` 引用主插件模块，于是 `compileTestKotlin → compileKotlin → plugin:jar → plugin:taboolibMainTask → ui:ui-server:test` 被连带拉入。本插件源码对 `testClasses` / `sourceSets` / `runtimeClasspath` **零引用**，且实测把 `id("top.wcpe.mc-testkit")` 从 `acceptance-driver` 与 `plugin` 两处都注释掉后该任务**仍在图中**（1 → 1），而单注释消费方那行 `dependsOn` 后立刻消失（1 → 0）——**归因确定在消费方脚本，不在本框架**。详见本次任务报告的证据链。

### 修复

- **老 paperclip 服务端无法从深层缓存路径启动（FR-02 / FR-21）**：Paper 1.12.2 的 paperclip（`io.papermc.paperclip.Paperclip`）**读不到位于 `~/.gradle/caches/mc-testkit-jars/...` 的自身 jar**，绝对路径与相对路径都报 `Error: Unable to access jarfile`；同一文件拷到浅层目录即正常，原因在 paperclip 自己的路径处理，不在编排器。现对 paperclip 引导件（按包前缀 `io.papermc.paperclip.` 识别）**先把 jar 拷进运行目录**为 `.mc-testkit-<key>-server.jar`，再用相对路径 `java -jar` 启动。拷贝按「长度 + 修改时间」判断、一致即跳过，故换构建才真正付一次拷贝开销；先写 `.tmp` 再原子改名，避免上一轮被强杀留下半截 jar 被下一轮接着用；副本名带 key，多后端不互相覆盖。自包含 jar 与 thin jar 不受影响，不走这条路。
- **机器人依赖安装联网失败会打断整条 e2e 链（FR-04 / FR-06）**：每个场景都会跑一次 `npm install`，而 npm 即使依赖已完整也会向 registry 请求核对 dist-tags——依赖就绪时白等数秒，网络一抖就直接失败（实测两次 `SSLHandshakeException: Remote host terminated the handshake`，与本次要跑的测试毫无关系）。现加 `--prefer-offline`：优先用本地缓存、**只在缺包时联网**，保留首次运行可安装的能力。不用 `--offline`，那会让首次运行直接失败。

## [0.16.0] - 2026-10-17

### 新增

- **依赖插件产物来源 `plugin(from = …)`（ADR-0026）**：`DependenciesSpec.plugin` 新增 `from` 形式，接受 `project.files(…)` 可接受的任意输入（推荐传 `TaskProvider`），框架据此自动把产物任务接到 `prepareE2e<Key>` 上，消费方无需手写任何 `dependsOn`。解决「依赖插件由独立子工程 / 其它任务产出」的场景——此前只能写死路径，必须先人工构建，否则注入旧 jar 或不存在路径。与路径形式 `plugin("…")` **并列而非互斥**（依赖插件可有多个，来源形式各自独立），语义同 ADR-0025 的 `pluginUnderTest(from = …)`。

### 修复

- **共用同一后端的多个场景在同一条命令请求时互相踩踏（FR-04）**：一个后端名对应唯一的运行目录（`run-<backendName>`）与端口，此前框架只在 `versionMatrix` 展开的场景里挂了串行链，手写 `scenario()` 时完全没有保护。于是 `./gradlew e2eSmoke e2eMobSpawnWithBot e2eCommandCastWithBot`（三个场景共用同一后端）会稳定失败：多个 `prepareE2e<Key>` 并发往同一目录复制服务端运行库报 `FileAlreadyExistsException`，或两个场景同时起服抢同一端口。这与 `org.gradle.parallel` 开关无关——Gradle 本就会并行调度无依赖关系的任务。
  现按「场景 → 所属后端」归组（显式 `backend` > 经代理路由的第一个后端 > 首个后端），**组内**只挂一条规则：后声明场景的**全部运行期任务**（`prepareE2e<Key>` / `launch<Key>Bot` / `e2e<Key>` / `e2e<Key>WithBot` / `e2e<Key>Cluster` / `e2e<Key>Stress` / `e2e<Key>Via<Proxy>`）排在前一个场景的**全部运行期任务**之后。取全组合而非只牵 `prepare`：否则 `./gradlew e2eA prepareE2eB` 里 B 的 prepare 仍会在 A 的服务端运行期间清空同一运行目录（`cleanRunDirPreservingRuntimeCaches`）。**组间不加约束**——不同后端有独立目录与端口，仍可安全并行。顺序边的计算抽成纯函数 `sharedBackendOrderEdges`，便于穷举测试（`mustRunAfter` 是只写 API、`--dry-run` 输出也不反映它，无法用 TestKit 间接断言）。

## [0.15.1] - 2026-10-14

### 变更

- **后端名 `proxy` 列为保留字，配置期拒绝（FR-04）**：后端运行目录是 `run-<后端名>`，而代理运行目录恒为 `run-proxy`——于是 `backend("proxy")` 的运行目录**就是**代理运行目录，两者是同一物理目录，后果不只是某个功能失效：
  - **代理整删后端已备好的内容**：代理铺运行目录按「每轮全量重建」整目录 `deleteRecursively`（代理不需要保留子目录），把后端刚铺好的模板 / 权威配置 / 注入插件一并删掉；随后后端又在这个已被改成代理形态的目录里启动。
  - **持久缓存静默失效**：`backendRunDirsByName` 须排除 `run-proxy`（否则代理会被误当后端、凭空造出 `server-base/proxy/` 把代理的运行库混进后端缓存），而该后端会被这条排除一并吃掉——既不回写也不恢复，且全程无声。
  现配置期中文报错。判定**忽略大小写与首尾空白**（`McTestkitRunDirectories.isReservedBackendName`）：撞名与否由**文件系统**决定而非字符串——Windows / macOS 的文件系统大小写不敏感，`run-Proxy` 与 `run-proxy` 是同一目录；Windows 落盘还会去掉尾随空格，使 `backend("proxy ")` 也建成 `run-proxy`。只比字面量会漏掉这两种变体。枚举侧**复用同一判定**，与配置期校验互为配套（排除保证代理不被误当后端，保留字保证不会有真名叫 `proxy` 的后端被静默吃掉；改一处须同步另一处）。**代理名不受此约束**：代理运行目录恒为固定值、与代理名无关，故 `proxy("proxy")` 照常可用。

### 移除

- **`RunLayout.runDir`（历史共享运行目录 getter）**：它返回 `build/mc-testkit/run`，但运行目录早已按后端隔离为 `run-<backendName>`（多版本矩阵必须隔离 `libraries`/`cache`，否则新 Paper 的 Java 16+ 依赖被旧版 Java 8 服务端复用即抛 `UnsupportedClassVersionError`），该 getter 已无任何调用方，且指向一个框架永不铺筑、也不参与持久缓存回写的目录——留着只会让人误以为存在「共享运行目录」这一形态。删除属内部清理（`RunLayout` 在 `task/` 实现包，非对外契约；对外契约是 `contract/McTestkitRunDirectories`）。

### 修复

- **持久运行缓存「只写不读」、未按后端隔离、回写任务从不执行（FR-04，NFR 幂等可重跑）**：`syncE2eRuntimeCache` 与持久缓存目录此前都是**摆设**——三处缺陷叠加，让「缓存复用」在整条链路上静默失效：
  - **回写任务从不执行**：`syncE2eRuntimeCache` 只被注册、**没有任何任务依赖它**，于是它永远不出现在任务图里，持久缓存从未被填充过。现在它由各终态任务（`e2e<Key>` / `e2e<Key>Via<Proxy>` / `e2e<Key>Cluster` / `e2e<Key>Stress` / `serve<Key>`）以 `finalizedBy` 自动收尾挂载——用 `finalizedBy` 而非 `dependsOn`，因为回写是收尾动作，不能因它失败而让场景判定失败（缓存是优化、判定才是目的），且失败 / 中断路径同样执行，故一次失败运行拉到的运行库也能沉淀。
  - **只有写入、没有恢复**：运行目录每轮由 `cleanRunDirPreservingRuntimeCaches` 重建，却从无「把持久缓存搬回运行目录」的一步，冷启动照样重新下载（Paper 的 paperclip 会把原版服务端 jar 下到 `cache/`，约 50MB，每轮重来）。现新增 `restoreBackendRuntimeCache` 并在 `stageBackendRuntime` 里**先清理、后恢复**（顺序反了会被清理覆盖，等于没恢复）；恢复语义是**只补缺失、不覆盖已有**——运行目录里已有的内容是本轮真实产物、比缓存新，用旧缓存覆盖它可能造成版本回退。
  - **多后端共用一份缓存**：所有后端原先都写进同一个 `server-base/`，多版本矩阵下是后写的覆盖先写的，恢复时拿到的可能是**错版本**的运行库——正是 `run-<backend>` 那段注释要防的 `UnsupportedClassVersionError`（新 Paper 拉到的 Java 16+ 依赖被旧版 Java 8 服务端复用）。现按后端隔离为 `server-base/<backendName>/`，与 `run-<backendName>` 一一对应，回写与恢复按同一下标对齐。

  配套把「识别后端运行目录」做成 `backendRunDirsByName`（枚举 `run-<name>`，**显式排除 `run-proxy`**——代理目录同样以 `run-` 开头，否则会被当成本名叫 `proxy` 的后端、凭空造出一个 `server-base/proxy/` 把代理的库混进后端缓存），`run-` 前缀固化为 `McTestkitRunDirectories.BACKEND_RUN_DIR_PREFIX`，避免回写侧与目录命名侧各拼一遍字符串而漂移。

  另把恢复汇报改成**说真话**：`restoreBackendRuntimeCache` 返回实际补上的文件数，`0` 时不再打印「已从持久缓存恢复」——首次运行（缓存还没被回写过）恢复量本就是 0，那时打这句话会让读日志的人以为缓存生效了，而这一轮其实仍在全量下载；回写侧同样在无可回写内容时如实说明。

## [0.15.0] - 2026-10-05

### 新增
- **`dependencies { pluginUnderTest(from = …) }`：待测插件产物来源可配置（FR-04 加法扩展，[ADR-0025](docs/adr/0025-plugin-under-test-artifact-source.md)）**：待测插件此前只有「环境变量名或路径」与「不声明 → 自测模式取本模块 `jar` 产物」两种表达，**用 shadow 插件产 fat jar 的消费方无法声明产物实际来自 `shadowJar`**——真实消费者 某个真实消费方 的 e2e-harness 只能打补丁：`jar { enabled = false }` 关掉普通 jar（免得自测模式选到错的那个产物）+ `afterEvaluate { tasks.matching { it.name.startsWith("prepareE2e") }.configureEach { dependsOn(shadowJar) } }`（靠字符串匹配任务名接线，失效是静默的，还得先知道自测模式的存在才写得对）。现在直接声明来源即可：`pluginUnderTest(from = tasks.named<ShadowJar>("shadowJar"))` 接受 `project.files(…)` 可接受的任意输入（推荐传 `TaskProvider`——只有携带任务信息的形式才能自动建立依赖），框架从中解析出**恰好一个** jar 作为待测插件，并**自动把产物任务接到需要待测产物的全部任务形态上**（prepare / e2e / 经代理 / 集群 / 压测 / serve），消费方**不再手写任何 `dependsOn`**，也不必再关掉 `jar`。**互斥**：与 `pluginUnderTest = "…"` 同时声明时配置期中文报错，不静默取其一（两种形式的解析时机与语义不同）；来源解析不出恰好一个 jar 同样配置期中文报错。**优先级不变**：执行期 `MC_TESTKIT_E2E_PLUGIN_UNDER_TEST_JAR` 仍最高（可覆盖声明，CI / `GradleRunner` 注入用）；未声明任何形式时仍走自测模式。**纯加法**：`pluginUnderTest` 的字符串形式 / `plugin(...)` 的语义与优先级、任务命名、env 前缀均不变；v1 仍不做 `pluginUnderTest` 的坐标形式——那是「制品从哪个仓库取」，与本次「产物由哪个任务产出」正交。**实机结论（本机自举真机）**：以 `pluginUnderTest(from = …)` 形态声明产物来源的消费者工程已真机跑通 Paper **1.13.2（build 657）** 与 **1.14.4（build 245）** 双版本烟雾——`:jar` 产物任务由框架自动接线（消费方零 `dependsOn`），结果文件 `build/mc-testkit/results/smoke.properties` 两版本均 `status=PASS`。
- **serve 附加控制台（PTY）：跨平台接管原版控制台（FR-25，[ADR-0023](docs/adr/0023-windows-pty4j-console.md)）**：行级补全能补命令名，但**补不了参数、也没法做行内编辑**——因为 Gradle 的终端归客户端进程，构建只拿到整行（ADR-0021 实测），服务端自己在管道 stdin 下也没有终端。这一版把缺的另一半补上：`serve("dev") { attachConsole = true }` 后，框架用**固定版本 pty4j** 把服务端放进伪终端启动——Windows 优先 ConPTY、必要时 WinPty fallback，Linux/macOS 使用 Unix PTY；服务端的 JLine 因此启用（实测：管道下必现的 `Advanced terminal features are not available in this environment` 消失、出现 JLine 绘制），并在就绪时打印一条**可直接粘贴**的命令；在**另一个终端**运行它，那个终端就成为服务端**自己的**控制台：Tab 补全（含参数，命令树来自服务端）、↑↓ 历史、←→ 行编辑、Home/End、颜色、Ctrl+C 停服，全是原版行为。客户端（随插件 jar 发布，框架自己按类源拼类路径）改用 JLine Terminal 管理 Linux/macOS/Windows 当前终端的 raw 模式、尺寸与恢复，只做字节双向搬运；`Ctrl+]` 断开附加（服务端继续运行）。端点只绑 `127.0.0.1`、随机端口 + 随机令牌、同一时刻只服务一个会话，attach 时调用 pty4j 的 `WinSize` 同步尺寸。**默认关闭**：不声明则行为与本功能引入前完全一致；pty4j native backend 不可用时按增强能力处理，中文说明并退回「本终端行级补全」，绝不阻断 serve。开启后 `<key>.log` 记的是服务端**终端流**（含 JLine 转义与提示符重绘，已去 ANSI / `\r` 并应用退格），控制台视图会再去掉提示符残留；收尾在 PTY 模式下多一步「先收尾后代进程」（服务端是 pty4j 进程的子进程）。实现过程中另修一处自愈：命令表抓取的「隐藏窗口」（不让几十行 help 刷进控制台）原先只靠「等日志静默」判断结束，负载高时 dump 断续写入会漏几行进控制台——现在静默点之后若又冒出命令表形态的行，窗口会继续往后吃（有界轮次），实测退化路径不再漏表。Windows CI 另加一层 PTY 冒烟（桩 JLine 控制台进真 PTY + 端点桥接）：子进程必须拿到真终端（ConPTY 未生效会退化成 dumb，直接判失败），命令往返回显、`Tab` 原样送达；真实 Paper 的端到端仍是手动 E2E。

### 变更
- **服务端 / 代理 JVM 钉住 `-Dfile.encoding=UTF-8`**：此前不钉，默认字符集随平台 locale 变（Windows GBK 等），中文日志与配置读写随之漂移，而框架自己按 UTF-8 读日志——两边对齐才稳定。与「关 ANSI」同类，属框架固定的节点 JVM 参数（消费者节点参数仍在其后追加）。
- **serve 控制台支持 Tab 补全与 ↑/↓ 历史（FR-17，[ADR-0021](docs/adr/0021-serve-console-line-completion.md)）**：上一版接通了「终端输入 → 服务端控制台」之后，控制台仍是**盲敲**——按 Tab 什么都不发生，命令名、参数、历史都得靠记忆，而原版服务端控制台（JLine）本来是有补全与历史的。先要判断能修到什么程度：实测（伪终端 + 真实 Paper 1.20.1）确认 Gradle 的终端由**客户端**持有、构建跑在守护进程里（`System.console()` 为 null），我们只拿到用户回车后的**整行**（终端自己回显、自己处理退格，连退格都不会送达）；服务端自己那套补全在管道 stdin 下同样不可用（Paper 会打印 `Advanced terminal features are not available in this environment`）。于是补全改为**框架侧行级实现**：用户按下的 Tab 会作为 `\t` 落进整行，框架据此把它当补全请求——候选 = **服务端命令表**（就绪时往控制台发一条 `help` 抓取，Paper 1.20.1 实测一次给全 91 条含别名；输出落运行目录日志但**不回放控制台**，故不刷屏）+ **本控制台历史**（跨轮次落结果目录，与进程台账同处）。命中唯一即补全并把结果下发（等价 shell 里「Tab 补全 + 回车」）；多候选只列候选、不下发（用户正是在问"有哪些"）；无候选且 Tab 在行尾时按 shell 语义照常下发你敲的内容。`↑`/`↓` 调出历史并下发（本终端无法把历史塞回编辑缓冲，故取「↑ + 回车 = 重跑上一条」的 shell 语义，并打印调出的条目）。`←`/`→`/Home/End/Delete 的行内编辑与光标移动**不提供**：Gradle 控制台不做行内编辑，这些键只会变成转义字节，故框架不下发并中文说明，而不是把它们当命令发给服务端。**BungeeCord 26.1 / Velocity 3.4.0 的控制台没有 `help` 命令**（实测回 `Command not found` / `此命令不存在。`），此时候选只用历史命令，就绪日志如实说明、不伪造候选；被否的备选（PTY、`inheritIO`、RCON 取命令表、静态命令表、框架侧模拟行内编辑）连同理由记在 ADR-0021。

### 修复
- **Paper 1.13 / 1.14 起不了服务端：`nogui` 参数形式随版本而变（FR-02）**：`ServerLauncher` 此前对所有版本一律追加 `--nogui`，而这两个版本的 Paper **只认无横线写法**——带横线时服务端打印 `nogui is not a recognized option` 并打印 help 退出，于是桩插件从未被加载、结果文件永不写出，场景只报「未写出结果文件」，看不出是启动参数写错（归因成本高）。现按版本选形式：**1.12 及更早**不传（不识别任何 `nogui` 形式）、**1.13–1.14** 传 `nogui`、**1.15+ 与 26.x 新版号方案**（无 `1.` 前缀）传 `--nogui`。受灾区间此前在 `e2e.yml` 版本矩阵里**零覆盖**（矩阵不含 1.13 / 1.14），缺陷长期没被实机暴露——本次一并把 `1.13.2` / `1.14.4` 纳入矩阵，并按版本段注入 `MC_TESTKIT_JAVA_HOME_1_13` / `_1_14`（同属 legacy、须 Java 8；缺了会以 `Unsupported Java detected` 立即退出）。本机自举实测：两版本均真机拉起并通过烟雾，接管到的服务端启动命令行为 `java … -jar <build>.jar nogui`，结果文件 `build/mc-testkit/results/smoke.properties` 均 `status=PASS`。
- **Windows 上 attach 客户端拿不到真终端（FR-25，[ADR-0024](docs/adr/0024-attach-console-jline-native-provider.md)）**：Windows CI 新增的 PTY 冒烟测试当场暴露——PTY 里的子进程 JLine 打印 `Unable to create a system terminal, creating a dumb terminal`。根因是 JLine 3.30 运行期只按 `META-INF/jline/providers/{name}` 按名加载 provider，而 `jline-terminal-jna` 只带了旧路径的注册文件，于是 Windows 上「jna 加载不到 + exec 需要 `stty`（Windows 没有）」只剩 dumb 终端——而 attach 客户端明确拒绝 dumb 终端，Windows 用户会直接 attach 不上。现换用已按该约定注册的 `jline-terminal-jni`（原生库随 `jline-native` 提供，Windows x86_64/aarch64 DLL 在其中），并把冒烟测试的桩服务端改用**客户端同款类路径**，让「这台机器上客户端能否拿到真终端」在 CI 上直接可验。
- **中文 / 空格运行目录下 Windows 拉不起服务端（FR-02）**：`ServerLauncher` 把 jar 的**绝对路径**交给子进程的 `-jar` / `-cp`，而 Windows 下 Java 向子进程传参会把**非 ASCII 字符换成 `?`**（实测：子进程收到 `-D<键>=空格 中文` 变成 `?? ??`，于是带中文的绝对 `-cp` 直接找不到主类、报「找不到主类」）——项目目录、用户目录带中文在国内是常态，「服务端能不能起来」不该取决于装在哪。现改为**相对运行目录**给出两条路径的 jar（子进程 cwd 就是运行目录，语义等价）：jar 与运行目录同源时相对形式天然不含中文，跨盘符等无法相对化时才退回绝对路径；清单 `Class-Path` 的跨盘符回退项同时由 `toURI()` 改为 `toURI().toASCIIString()`，保证条目一律是 ASCII 百分号编码。平台限制（用户自带的中文 `jvmArgs` / `serverArgs`）如实记在 fr-02 §6，不假装消除。
- **serve 终端按 Tab 会把制表符混进命令，服务端报未知命令**：此前 Tab 作为普通字符随整行原样下发，实测 `hel<Tab>lo` 会让服务端收到 `hel\tlo` 并回 `Unknown command`——用户以为"补全坏了"，实际是命令被污染。现在 Tab 一律作为**补全请求**处理：能补全就补全后下发，多候选只列候选不下发，补不到时按 shell 语义下发去掉 Tab 的原文；任何情况下都不会再把制表符当命令内容送进服务端。

## [0.14.0] - 2026-09-26

### 新增
- **场景生命周期钩子（ADR-0020）**：`scenario` 新增 `beforeScenario` / `readyScenario` / `afterScenario` 三个时序点的钩子，供消费方插入时序敏感动作，而不必自建整套编排（ADR-0017 的重路线）。**为什么要三个点而不是一个**：被测系统依赖外部控制面时，天然有「起进程 → 服务端注册 → 审批」三段时序——压缩成一段会导致要么审批在服务端起来前做（失败），要么控制面在服务端起来后才起（agent 注册失败且拖慢）。三点分别落在：运行目录就绪后 / 服务端启动前（起外部依赖）、全部节点端口就绪后 / bot 启动前（依赖服务端的初始化）、场景判定之后（收尾）。配套五个内置实现：`ExecHook`（起后台进程，支持 TCP / 日志双就绪门）、`StopPidHook`（按 pid 收尾，进程已退出静默跳过）、`HttpHook`（调 admin API，用 `HttpURLConnection` 以不抬高最低运行 JDK）、`SleepHook`、`HookChain`（多步串联，任一步失败即中断）。**失败路径保障**：收尾钩子挂 `finalizedBy` 并与既有 `stop*` 同层，正常 / 失败 / 中断三路径都执行；且收尾钩子抛异常只记 warn 不阻断其余清理、不掩盖场景判定失败——与 ADR-0004「收尾不残留」红线一致。前置钩子则失败即抛出（初始化没成功，后续跑下去只会得到误导性结果）。`readyScenario` 仅在集群场景提供（直连 / 经代理的后端是前台自停进程，不存在「全部节点已就绪」的时刻），其他形态声明会在配置期报中文错误——不静默忽略。钩子实现为具名类而非 lambda：配置缓存要求动作捕获图可序列化，而 Kotlin 的 SAM 转换产物不是 `Serializable`。

### 修复
- **残留进程收尾不掉、且起服失败时归因误导（FR-04 / FR-17 / FR-18，NFR「收尾干净」）**：`stop<Key>Serve` 等停任务此前只按 pid 文件收尾，而 **pid 文件是「当前一轮」的凭证**——`ServerLauncher.launch` 每次起服都会先删旧 pid 再写新的，运行目录清理还会整片删掉它（保留清单只有 `libraries/cache/assets/versions`）。于是上一轮构建被强杀（关终端 / 杀 daemon，shutdown hook 与 `finally` 都没跑到）留下的进程，其 pid 记录已随下一轮消失：`stopProcessByPidFile` 遇到「pid 文件不存在」一律按「本就没起来」静默 no-op，**残留进程永远收尾不掉**，且持续占着端口让后续每一轮起服都失败。更糟的是同一场景下 `awaitPortOpen` 以「端口可连」为就绪信号，残留进程同样让端口可连，于是新进程被**误判为已就绪**（日志先打「✅ 已就绪」，随后新服务端真正 bind 时以 `bind(..) failed: 地址已在使用` 崩溃）——用户看到「起服成功又立刻失败」，归因成本极高。本次三处一起修：
  - **起服前端口占用预检**（`task/PortGuard.kt`）：单后端 / 经代理 / 集群 / 压测 / serve（单 + 集群）全部起服路径在起服前检查目标端口，被占即**中文失败**，报错含被占端口、用途标签、按端口排查的命令（Windows / Linux 各给对应命令）与收尾任务建议；不再出现上述误导形态。判定用「可绑定 **且** 不可连接」双信号：单看试绑会在 Windows 上误判（`SO_REUSEADDR` 语义与 Unix 相反，允许两个活着的 socket 绑同一端口），单看连接则会把 `TIME_WAIT` 状态误报为占用。
  - **进程台账**（`task/ProcessLedger.kt`）：起服时除 pid 文件外，另把进程登记到 `<buildDir>/mc-testkit/results/process-ledger.properties`——该目录**无任何清理点**（随 `build/` 走），故记录能跨轮次存活。登记时**就地抓取**该进程的命令行与启动时刻（而非让调用方传 jar 路径猜）：启动命令行随形态而变（自包含 jar 含 jar 路径，thin jar 只含 classpath 启动器路径），就地抓取才对得上。停任务先按 pid 文件（快路径）、再按台账兜底（跨轮次路径），收尾后自动注销记录。**安全边界**：台账路径在杀之前核对「命令行相同 **且** 启动时刻相同」——前者挡住 pid 被回收成别的程序，后者挡住「同 pid 上又起了个命令行一模一样的进程」（如用户在同一 jar 上另开了服务端）；任一项对不上即**拒绝杀**并清理该陈旧记录，绝不误伤用户自己起的服务端。
  - **收尾反馈说真话**（`task/ProcessStopper.kt` + `bot/ProcessReaper.kt`）：收尾器不再返回 `Unit` 而是区分「已收尾 / pid 文件缺失 / 进程已退出 / 文件内容非法」，停任务据此打印收尾摘要（含台账兜底数）、对「本次收回了上一轮残留」明确提示「前一次构建应是被强制中断」，并在**收尾后复验端口**——仍被占用时告警并给出手工清理命令。收尾仍不因此判失败：端口可能是用户自己起的服务端，任务无权替用户下结论。

### 变更
- **Release 正文改为「GitHub 从 PR 自动生成」（ADR-0019）**：发布流程（ADR-0018）原先取 `CHANGELOG` 该版本段作为 Release 正文——同一份改动说明有两处表述，会随手工编辑逐渐漂移；且 `CHANGELOG` 缺该段时**直接失败**，而 tag 一旦推送就不能「改完重推」（Maven 构件不可覆盖），为一个文档段落阻断发布不成比例。现改为 `gh release create --generate-notes`：GitHub 按 tag 区间汇总该区间内合并的 PR 与贡献者、并自动识别上一个 tag 作比较基准；同时删除随之废弃的 `CHANGELOG` 抽取脚本，并把「`CHANGELOG` 缺该版本段」由失败降为**告警**（定稿仍属发版流程要求，把关位置移到发版 PR 的模板勾选与评审）。`CHANGELOG.md` 继续作为仓库内手写的活文档（写明「为什么改」），与 Release 正文分工不重叠。
- **合并方式限定为 squash（禁止 merge 与 rebase 合并）**：`master` 此前允许 merge 提交，导致一个 PR 落成两条同标题记录——「分支上的提交 + GitHub 的合并提交」（实测 PR #2 即 `f730c35` 与 `1c12420` 两条同标题）。现仓库关闭 `allow_merge_commit` / `allow_rebase_merge`（PR 上只留 squash），并开启分支保护的 **required linear history**，两道锁叠加保证 `master` 线性、一个 PR 恰好一条提交。squash 的提交标题即 Release 正文条目（ADR-0019 的自动汇总按标题罗列），故合并时标题须写清改动并带 PR 编号。代价是丢掉分支内的分提交历史——其价值在 PR 评审阶段（diff 与逐条 commit view）已兑现。

## [0.13.0] - 2026-09-26

### 修复
- **serve 挂住后可直接在终端敲服务端控制台命令（FR-17）**：此前 `serve<Key>` 只把后端日志流到 Gradle 控制台，**从不接收终端输入**——挂住后敲 `stop`、`say` 毫无反应，只能另开终端跑 `stop<Key>Serve` 或 Ctrl+C 收尾。根因是框架从未把 stdin 接到子进程（`ServerLauncher` 只重定向 stdout/stderr 到日志文件、serve 任务体只 `waitFor()` 加 tail 日志），而 `docs/API.md` §5 早已承诺「stdin 保持打开，可向控制台注入命令」——属文档承诺未兑现。现新增逐行转发的 stdin 通道：**直连单后端转发到后端**、**经代理 / 集群 serve 转发到代理**（serve 阻塞在代理上，真人入口也是代理）。命令即服务端控制台语义（`stop` / `say` / `op`；代理侧 `end` / `glist` / `send`），框架不解析、不拦截、不代答。结束路径一律安静（无终端读到 EOF、目标已退出的写入失败、线程被中断都不报错；仅「目标仍存活却写不进去」才中文告警）。**只 `serve<Key>` 接线**：`e2e*` 自动化任务**不接收**终端输入，保持结果确定性与可复现。就绪提示补了一句「可直接在本终端输入控制台命令」，让能力可发现。见 `docs/API.md` §3.2.1。
- **发布的插件构件字节码钉到 Java 17，修复 JDK 17 消费方无法解析**：已发布的 0.12.0 构件是 **Java 21 字节码**（class major 65）、Gradle module metadata 标 `org.gradle.jvm.version=21`，JDK 17 的消费方解析直接失败（`only compatible with JVM runtime version 21 or newer`）。根因是 `jvmTarget` 跟随**构建机的 JDK**：用 JDK 21 构建产出 Java 21、用 JDK 17 构建产出 Java 17，同一份源码在不同机器产出互不兼容的构件——既破坏可复现，也与「Kotlin 语言/API 锁 1.9 以兼容 Gradle 8.x/9.x 消费方」（ADR-0005）的同款兼容意图相悖。现显式钉 `jvmTarget` / `source` / `target` 为 17（不取 8：实现用到 `ProcessHandle` / `Process.pid()` 等 Java 9+ API；17 是 CI 与 Gradle 8.9/9.x 的共同基线）。

### 变更
- **发布流程改为「分支保护 + PR 门禁 + 打 tag 触发 CI 发布」（ADR-0018）**：此前发布全靠手工——`master` 可直推、CI 里没有任何发布步骤、发版 = 本地 `./gradlew publish` + 本地打 tag + 手工建 Release 并手抄 CHANGELOG 正文，导致门禁可绕过（曾出现发布提交本身在 ktlint 上失败、版本处于门禁红状态）、步骤靠人记、发布凭据散在各人本机。现在：**`master` 禁止直接推送**，一切改动（含发版）经 **PR** 合入，合并前必需检查（`构建与测试（插件）`、`静态检查（模板 bot）`）必须全绿；发版在 PR 里 bump 根 `VERSION` 并把 CHANGELOG 未发布段定稿为 `## [X.Y.Z] - YYYY-MM-DD`，合入后**打 `vX.Y.Z` tag**，由新增的 `release.yml` 自动**校验 tag 与 `VERSION` 一致、且 CHANGELOG 有该段** → **重跑一遍验证门**（兜底防 tag 打在门禁未过的提交上）→ 用 `release` environment 的 secrets 发布构件到 **maven.wcpe.top** → 取 CHANGELOG 该段作正文建 **GitHub Release**。**不做「合并即自动发版」**：GitHub 的 `GITHUB_TOKEN` 创建的 tag 不触发其它 workflow（防递归），要全自动就得引入长期 PAT——这里选择零额外凭据的形态，人只决定「何时发、发哪个版本」。发布凭据只存 GitHub environment secret，不再作为本地正式发布路径。详见 `docs/CONTRIBUTING.md` §8、`docs/OPERATIONS.md` §1.2。

## [0.12.0] - 2026-09-25

### 新增
- **下载/运行基建开放为公开编程 API（ADR-0017）**：此前只能整体消费编排（声明拓扑与场景，框架全包下载→起服→跑 bot→判定→收尾），有一类消费方用不上它——例如驱动真实游戏客户端的验收编排、或需长期持有进程的 `BuildService` 形态自有编排。这类消费方的**下载与起服**层与框架高度重复却够不着：`PaperDownloadsApi` / `Downloader` / `WaterfallModuleProvisioner` / `File.sha256()` 此前是 Kotlin `internal`（跨构建不可访问；它们在字节码层其实已是 `public`，仅元数据标记挡住了消费方）。现开放这四个，连同已公开的 `ServerJarProvisioner` / `ServerLauncher` / `JavaRuntimeSelector`，消费方可**只复用底层、自建编排**而不必接受整体编排模型。仍留内部：`ProvisionPlatform`（源码已注明不对外暴露，DSL 侧有 `dsl/Platforms` 作对外平台枚举）、`JarProvisionService` / `JarCache`（签名依赖 `ProvisionPlatform`，而对外能力已由 `ServerJarProvisioner` 以 `String` 平台完整覆盖）。公开面即契约（签名变更按 SemVer 升 major）。
- **`ExternalArtifactSource` + `ExternalArtifactProvisioner`：声明式外部制品源（ADR-0017）**：内置下载只覆盖六个平台，而验收常需注入平台枚举之外的第三方插件——此前只能各自手写「查 API → 解析地址 → 下载 → 缓存」，且没有 sha256 校验与来源溯源。现支持两种形态：`FixedUrl`（地址已知且稳定，如 Hangar 的固定版本下载端点）与 `ApiResolved`（地址须先查 API，如返回 URL 内嵌内容哈希、随再上传而变）；配套 `ArtifactUrlResolver`（响应文本 → 下载地址的纯函数，便利实现 `lastUrlMatch` 取末项，对应「版本数组按升序、末项即最新」的常见约定）。缓存落 `<cacheRoot>/external/<id>/<fileName>`（与 `<platform>/`、`maven/` 并列，运维可辨识、可清理），**命中缓存不发网络**——这条对 API 型来源尤其关键，否则离线 / 弱网复验会被外网波动阻塞；落盘走同目录临时文件 + `ATOMIC_MOVE`，并发读者只见「无文件」或「完整文件」。**刻意不做**（守 ADR-0001「保持精简」）：不实现市场 API / 搜索 / 版本列表 / 鉴权管理，不做依赖传递解析。可序列化是硬约束（消费方会捕获进任务动作，配置缓存拒不可序列化者），故 `lastUrlMatch` 用具名类而非 lambda 实现——Kotlin SAM 转换产出的 lambda 不是 `Serializable`，用它会静默埋雷：自己工程内单测正常，一旦被消费方捕获进 `BuildService` 参数或任务动作，配置缓存存储即失败（消费方多启用严格模式 `problems=fail`，表现为构建直接失败且归因困难）。

### 变更
- **内置下载支持 HTTP 代理**：此前 `Downloader` 用裸 `URL.openConnection()`，**完全不读代理配置**——用户在 `gradle.properties` 里配的 `systemProp.http.proxyHost` 对下载毫无作用，弱网 / 需代理的环境下只能干等超时。现自动读取 `http.proxyHost` / `https.proxyHost`（按目标地址 scheme 分组，即 Gradle `systemProp.*` 施加到守护进程的系统属性），未配置该组时回退环境变量 `HTTP_PROXY` / `HTTPS_PROXY`（两种大小写都认——JVM 原生不读它，而容器 / CI 常只提供这个）。两份绕过清单按**各自真实语义**判定（两者不同，曾因此写错）：`http.nonProxyHosts` 依 Java 语义（`|` 分隔，子域须显式写 `*.`），`NO_PROXY` 依 curl 语义（`,` 分隔，**裸域名同时命中其子域**、支持 `*`、容忍前导点与可选 `:port`）。未配置任何代理时行为与引入前完全一致（直连）。**不接管代理认证**——带 userinfo 的地址只取 host:port，需要认证请走系统属性形式交由 JVM 的 `Authenticator`。
- **内置下载回报进度**：`Downloader.download` 新增第四参 `progress: DownloadProgress`（默认不回报，加法、非破坏）。此前十几 MB 的服务端 jar 下载期间**完全无输出**，用户无法判断是在下载还是卡死——原实现刻意不耦合 Gradle 的 `ProgressLogger`（内部 API），代价就是没有任何反馈。现以不依赖 Gradle 的回调补齐，并附便于直接使用的节流实现 `DownloadProgress.logging(logger, label, percentStep)`（64 KiB 一块意味着 15 MB 要回调约 240 次，不节流会刷屏；总长未知时退化为按 MB 节流）。**框架自身的下载路径默认已开启该日志**（`ServerJarProvisioner` 起服任务、Waterfall 模块预置、外部制品源），消费方无需接线。`DownloadProgress.logging` 刻意**不实现 `Serializable`**——它持有日志 lambda，而 Kotlin lambda 不可序列化，声称可序列化会埋下「配置缓存存储期才失败」的雷（同 `ArtifactUrlResolver` 记录的坑）；其用法天然不跨序列化边界（下载发生在任务执行期，对象随用随弃）。

## [0.11.0] - 2026-09-23

### 新增
- **`dependencies { mavenPlugin("group:artifact:version") }`：依赖插件按 Maven 坐标注入（加法、非破坏）**：消费方可直接写坐标，框架自动解析到本地 jar 并落后端运行目录 `plugins/<制品名>.jar`（如 `foo-plugin-1.2.0.jar`）——此前值只支持「环境变量名或路径」，制品不随公开仓库分发的场景只能本机放文件 + 设环境变量，CI 里没有那个文件就跑不了。解析**交给 Gradle 原生依赖解析**（不自己解析 POM、不做传递依赖、不管仓库与鉴权，见 ADR-0015），仓库用消费方当前生效的仓库；`isTransitive = false` 只拉声明的那个制品（插件运行期依赖应进服务端库目录而非 `plugins/`）。坐标配置期校验三段非空并拒绝动态版本与版本区间（`+` / `latest.*` / `[1.0,2.0)`），`-SNAPSHOT` 放行（不可复现）。坐标解析不到时 `prepareE2e*` 抛中文错误并归因（坐标拼写 / 该坐标的仓库未在本构建声明 / 拉取凭据缺失），不留半铺运行目录。配置缓存兼容：坐标只被真正需要注入依赖的任务捕获，`stop<Key>Serve` / `syncE2eRuntimeCache` / `npmInstallBot` 等永不解析坐标、永不访问仓库；`pluginUnderTest` / `plugin(...)` 语义与优先级不变。
- **`backend/proxy { mavenServer("group:artifact:version") }`：服务端 / 代理 jar 也支持按 Maven 坐标解析（加法、非破坏，见 ADR-0016）**：此前服务端 jar 只能内置下载或经 env `*_JAR` 本机放文件——制品不随公开仓库分发（或需固定 / 自建构建，如从私有仓库取 `io.papermc.paper:paper:1.12.2`）时 CI 跑不了。现可直接写坐标，解析**交给 Gradle 原生依赖解析**（`isTransitive = false`，不自己解析 POM / 不做传递依赖 / 不管仓库与鉴权）。解析优先级 **env `*_JAR` 覆盖 > `mavenServer(坐标)` > 内置下载**；`*_JAR` 覆盖时**不会求值坐标**（仍零网络），`version` 字段仍单独驱动配置生成与 Java 运行时选择。坐标解析出的 jar 会**镜像**进 `<gradleUserHome>/caches/mc-testkit-jars/maven/<group 路径>/<artifact>/<version>/…`（原子落盘），**注册期先查镜像**：命中即不创建任何解析配置、该任务被调度时零仓库访问且可离线（配置缓存照常存储 / 重用）；镜像被删时执行期抛中文错误提示重跑，绝不静默用错文件。CI 为该镜像子树在 `e2e.yml` 增加独立 `actions/cache` 条目。

### 修复
- **后端依赖插件的目标文件名冲突改为预检期中文报错（兑现 API.md §1 既有契约）**：§1 早已声明「依赖 jar / 节点模板 / 代理插件任一缺失、类型错误或**目标文件名冲突**时，在清理首个运行目录或启动首个节点前中文失败」，但只有代理插件实现了该冲突校验，后端依赖插件是**直接覆盖**——多份声明落到同一 `plugins/<文件名>` 时后者静默顶掉前者，消费方无从察觉哪份生效（多来源混用、尤其新增的 Maven 坐标与路径声明同名时更易命中）。现后端按同口径校验：冲突即列出冲突声明并中文失败，且发生在铺运行目录之前。

## [0.10.0] - 2026-09-20

### 新增
- **`backend { }` 支持显式 `javaVersion`（与 proxy 对称）**：声明后走强制解析路径——必须由 `MC_TESTKIT_JAVA_HOME_<主版本>` 精确提供该 JRE，不回退 `JAVA_HOME` 或当前 JVM；用于低版本服务端（如 1.16.5 patcher 拒绝 Java 17+）在插件运行于新 JVM 时锁定旧 JRE。未声明时维持既有「按 MC 版本段选运行时」解析链。校验与代理同规则（须为正整数）。
- **MC 26.x 纪元版本支持确认**：`MinecraftVersionGroup` 数字比较下 26.x 自动落入 PaperConfig 段（写 `paper-global.yml`）、`javaVersionSegment("26.2") → "26_2"`，补 26.1/26.2/26.3 穷举单测；Paper Fill v3 已收录 26.1/26.2/26.3（26.2 要求 Java 25+）。
- **`versionMatrix("name") { }` 第 6 个顶层块（多版本矩阵）**：声明多个 MC 版本后自动展开为 `backend("v<key>")` + `scenario("full-<key>"|"smoke-<key>")`，并注册串行聚合任务 `e2eMatrix<Key>` / `e2eMatrix<Key>SmokeOnly`（`mustRunAfter` 链，兼容 `org.gradle.parallel=true`）。key 默认由版本号压数字推导（`1.20.1`→`1201`）。
- **公开运行目录访问器 `mcTestkit.backendRunDirectory("<后端名>")`**（返回 `Provider<Directory>`，`<buildDir>/mc-testkit/run-<后端名>`）：消费方注入配置 / 验收桩文件的**唯一落点**，不必再自己拼目录路径。

### 修复
- **消费方注入运行库的目录与 paperclip 自有的 `libraries/` 解耦**：启动器改为只扫描 `server-libraries/`。此前它扫描 `libraries/`，而该目录是 paperclip 运行期的下载目标、又在 clean 的保留集合内，导致同一后端**第二次**运行时上一轮下载的服务端库被强行接进 classpath、顶掉该版本自带库——实测 Paper 1.16.5 / 1.8.8 在已跑过一轮的运行目录上重跑，启动即抛 `NoSuchMethodError: org.yaml.snakeyaml.representer.Representer: method <init>()V not found`（1.16.5 落在 `Main.loadConfigFile`、1.8.8 落在 `CraftServer.<init>`），清空 `libraries/` 后立即恢复 PASS。
- **paperclip 引导入口按包前缀 `io.papermc.paperclip.` 识别**：此前只匹配 `io.papermc.paperclip.Main`，而 1.8.8–1.17.1 的入口是 `io.papermc.paperclip.Paperclip`，这些版本没被「paperclip 必须自己引导」保护住，正是上一条缺陷的命中区间（1.18.2+ 为 `Main`，不受影响）。
- **单后端运行目录按 backend 隔离（`run-<backendName>`）**：多版本矩阵不再共用 `run/libraries`，避免新 Paper 的 Java 16+ 依赖污染旧版（Java 8）导致 `UnsupportedClassVersionError`。`syncE2eRuntimeCache` 会汇总全部 `run*` 目录回写。

### 变更
- **运行目录布局收敛为单点真源**：新增 `contract/McTestkitRunDirectories`（工作根 / `run-<后端名>` / `run-proxy`），`RunLayout` 的路径推导与上述访问器同源。此前消费方按旧布局（共享 `run/`）自行拼路径注入配置与桩 jar，而单后端运行目录已隔离为 `run-<后端名>`——注入文件落在无人使用的目录，服务端以默认配置启动（MCP 端点未开），场景静默失败且只在结果文件里表现为超时或连接被拒。
- **注入运行库目录不进 clean 保留集合**：`server-libraries/` 每轮由消费方 prepare 重建，避免陈旧注入跨轮泄漏；`libraries/` 仍保留（省重复下载）。既有 thin jar 平台（部分 Folia / Forge 系）需把运行库放到新目录。
- **README 改为公开仓库风格**：压缩特性列表、补充环境要求与 GitHub Releases 链接，弱化内部 FR/ADR 噪音，突出快速开始。

## [0.9.3] - 2026-09-13

### 变更
- **harness-core 0.1.1 / template harness 降至 Java 8，plugin.yml 不写 api-version**：同一桩 jar 可在 Paper 1.7.10–1.21 代表版本加载（FR-21 多版本烟雾）。此前 `api-version: 1.20` + Java 17 字节码导致旧服务端拒载；改成 `1.8` 又被 Paper 1.20+ 拒绝。现不声明 api-version（1.13+ 按 legacy 加载），E2E 先 `publishToMavenLocal` harness-core 再编模板桩。
- **GitHub Actions 升至 v5**：`checkout` / `setup-java` / `setup-node` / `cache` / `upload-artifact` / `setup-gradle` 从 v4 升到 v5，消除 Node.js 20 与 setup-java v4 弃用告警。
- **实机 E2E 仅手动触发 + 并行矩阵 + jar 缓存**：`e2e.yml` 去掉 `v*` tag 自动触发，仅 `workflow_dispatch`；拆为矩阵并行——Paper 8 代表版本各跑 `e2eSmoke`，另有 Waterfall 全场景 / BungeeCord 集群 / Velocity 代理 / Folia 烟雾；各 job 用 `actions/cache` 复用 `~/.gradle/caches/mc-testkit-jars`。

## [0.9.2] - 2026-09-13

### 变更
- **Gradle 双缓存兼容契约（构建缓存 + 配置缓存）**：注册原语统一为全部本插件任务声明 `outputs.upToDateWhen { false }`，消费方开启 `--build-cache` 时 prepare / e2e / serve / stop 等副作用任务仍真实执行，不得 `FROM-CACHE` / `UP_TO_DATE` 假跳过。新增 TestKit 回归：本地 Build Cache 下 `stopDevServe` 须 `SUCCESS`；`--build-cache` 与 `--configuration-cache` 同时开启时配置缓存可存储 + 重用且副作用任务不被构建缓存跳过。任务本身仍非 `@CacheableTask`（起服副作用不可入缓存）。

## [0.9.1] - 2026-09-12

### 修复
- **自测模式自动接线补齐 serve 任务**：0.9.0 的自测模式只把 `prepareE2e<Key>` / `e2e<Key>` 自动依赖到本模块 `jar` 任务，遗漏了 `serve<Key>`（持久手测）——serve 自行预检并注入插件，jar 未产出时同样会在预检期失败。现自测模式下 serve 任务同样自动依赖 `jar`（真实消费者 消费方 的 `serve("dev")` 手测形态即命中此缺口）。

## [0.9.0] - 2026-09-12

### 新增
- **自测模式（self-jar）默认接线**：消费方 `mcTestkit { }` **未声明 `pluginUnderTest`** 且本工程有 `jar` 任务时，框架按契约 §3.1「默认取工作区构建产物」自动注入本模块 `jar` 任务产物（`build/libs/<name>-<version>.jar`），并把 `prepareE2e<Key>` / `e2e<Key>` **自动依赖**到 `jar` 任务上——消费方无需再手写 `pluginUnderTest = env ?: 路径` 双轨样板与 `dependsOn` 接线（此前该样板是首用 CI 失败的头号来源：只挂 `taboolibMainTask` 不会带上 `jar`，全新检出下 prepare 前置校验必挂）。运行期仍可用 `MC_TESTKIT_E2E_PLUGIN_UNDER_TEST_JAR` 覆盖（CI / GradleRunner 注入优先于 jar 产物路径）。显式声明过 `pluginUnderTest` 则完全尊重声明，0.8.x 消费方行为不变；本工程没有 `jar` 任务（未应用 java 插件，如纯代理拓扑）时告警并跳过，不抛错。
- **`scenario(name)` 无配置重载**：Groovy 消费方可直接写 `scenario('smoke')`，不再被迫写显式空闭包 `scenario('smoke') { }`（Kotlin 默认参数对 Groovy 不可见）。
- **自测模式缺 jar 的指路型中文报错**：提示先执行 `gradlew jar` 或显式声明 `pluginUnderTest`，替代此前泛化的「缺少必需的依赖注入」。

## [0.8.1] - 2026-09-10

### 修复
- **任务动作兼容 Gradle 配置缓存**：此前各任务（prepare / e2e / 经代理 / 集群 / 压测 / serve / stop 及缓存回写等）的 `doLast` 动作闭包捕获了 `Project`（典型如 serve 任务的 `McTestkitTasks$registerSingleServeTasks$2$2` 与 stop 任务的匿名 lambda），Gradle 9.x 配置缓存**存储阶段**报 `cannot serialize DefaultProject`、构建退出码非零（任务执行本身正常）。现注册期一次性把动作执行所需值（日志器 / 运行目录布局 / 工程目录 / 机器人目录 / 依赖声明）提取为可序列化的执行上下文快照，动作闭包只捕获快照与拓扑数据（相关数据类补 `Serializable`）；执行期环境变量读取改为 `System.getenv`（与原 `providers.environmentVariable` 取值等价），捕获图不再含任何 Gradle 工程对象。
- **prepare 与经代理任务不再共享预检结果**：原实现经跨任务可变变量把 prepare 的资源预检结果传给 `e2e<Key>Via<Proxy>`，该共享可变状态不兼容配置缓存；现经代理任务自足预检（代理资源缺失仍在该任务执行期得到同样的中文报错）。单独跑 `prepare<Key>` 时不再预检代理资源（代理资源校验随经代理任务执行）。

### 变更
- 消费方在 Gradle 8.x / 9.x 下均可正常启用 `--configuration-cache` 运行 serve / stop 等任务（新增全注册点拓扑的配置缓存存储 + 重用集成测试与动作捕获图反射锚单测）。

## [0.8.0] - 2026-09-02

### 新增
- **非自包含（thin jar）服务端拉起**（`provision/`）：`ServerLauncher` 识别运行目录下的 `libraries/`，对这类构件改用「只含清单的启动器 jar」传完整 classpath（同时规避 Windows 命令行长度限制）；`Class-Path` 条目按 UTF-8 百分号编码，路径含空格 / 中文时不再被 JVM 截断。自包含 jar 与 paperclip 引导件仍走 `java -jar`，启动前清理上一轮残留的启动器 jar。
- **共享协议胶水构件（FR-09，ADR-0014 取代 ADR-0002 的「暂不发布」条款）**：桩侧 `harness-core`（`top.wcpe.mc:harness-core:0.1.0`，Maven——契约 env 读取 / 结果文件原子写出 / serve 空闲 / 桩基类 `McTestkitHarnessPlugin`，**纯 Java 零 Kotlin 依赖**）+ 机器人侧 `@wcpe/mc-testkit-bot@0.1.0`（npm——`runBot({ scenarios })` 端口探测 / 重连 / action 分发内核）。`template/harness` 与 `template/bot` 改为依赖构件；真实消费者 消费方（某个真实消费方）已迁移并实机跑通离线存款 → relay → 事件投递 E2E。

## [0.7.0] - 2026-08-29

### 新增
- **Minecraft 26.x 新版号支持**（`provision/`）：`backendServerArgs` / Waterfall 版本归一识别 `26.2` 等无 `1.` 前缀的版本；Fill v3 路径与单测覆盖 26.2。
- **FR-22 多版本代理与诊断型 JVM 编排**：`proxy` 可声明独立 `version`、`javaVersion`、`jvmArg(...)` 与 `javaAgent(...)`；`backend` 可声明 `jvmArg(...)` 与 `javaAgent(...)`。普通/代理/集群/压测/serve 全部节点启动路径统一传入参数，显式 Java 主版本经 `MC_TESTKIT_JAVA_HOME_<主版本>` 严格选择。

### 变更
- **Velocity 默认版本**：缺省版本更新为官方当前可下载的受控最新 3.x `3.5.1`；兼容矩阵以可下载的 `3.1.1` 覆盖 3.0 代际、`3.5.1` 覆盖最新 3.x、`4.1.0` 覆盖 Java 25 代际。

### 修复
- **`backendServerArgs("26.2")` 误判为旧服**：原先按第二段 `<=12` 判定 1.12 及更早，会把 `26.2` 当成 legacy 而不带 `--nogui`；现按 major≥26 走现代参数。
- **Velocity 直接 provision 的默认版本**：此前未显式请求版本时错误回退为 Minecraft 版本；现在按平台代理选择 Velocity 自身默认版本。

### 移除
_（暂无）_

## [0.6.0] - 2026-07-31

### 新增
- **FR-21 多版本服务端拉起适配**：8 代表版本（1.7.10 / 1.8.8 / 1.12.2 / 1.16.5 / 1.17.1 / 1.19.4 / 1.20.1 / 1.21.1）Paper jar 下载 + 拉起 + 版本感知配置适配。
  - `MinecraftVersionGroup`：8 代表版本常量 + 版本段分组查询（`isLegacy` / `needsPaperYml` / `needsPaperGlobal` / `isBotSupported` / `javaVersionSegment`）。
  - `ServerProperties.versionAwareOverrides`：按 MC 版本过滤不支持的键（1.7–1.13 移除 `simulation-distance`、1.7–1.18 移除 `enforce-secure-profile`），`level-type` 按版本转换（1.7–1.12 → `FLAT`，1.13+ → `minecraft:flat`）。
  - `PaperConfigAdapter`：按版本生成 paper 配置（1.7–1.12 跳过、1.13–1.18 写 `paper.yml`、1.19+ 写 `paper-global.yml`）。
  - `JavaRuntimeSelector`：按 MC 版本选择 Java 运行时（`MC_TESTKIT_JAVA_HOME_<版本段>` 覆盖 > `JAVA_HOME` 回退 > 当前 JVM）。
  - bot 版本范围校验：1.7.10 跳过 bot 启动 + 日志告警（仅验服务端拉起），1.8.8+ 正常启动 bot。
  - `BackendBungeeCordConfig` / `BackendVelocityConfig` 按版本适配 paper 配置 + server.properties 过滤。
  - `ServerLauncher.launch` 新增 `javaPath` 参数支持多版本 Java。

## [0.5.1] - 2026-07-19

### 变更
- **测试命名规范**：全部 Kotlin 测试方法改为英文 lowerCamelCase，并以中文 `@DisplayName` 描述被测行为和预期；新增测试源集命名与展示规范，避免再引入中文反引号方法名。

### 修复
- **PaperMC Fill v3 最新构建端点**（`provision/`）：最新构建号改由 `builds/latest` 响应的顶层 `id` 读取，不再依赖构建列表顺序和频道筛选；相关下载、缓存与 Waterfall 模块预置路径测试同步更新。

## [0.5.0] - 2026-07-18

### 新增
- **节点运行时注入（FR-20）**：`BackendSpec` 新增 `env(name, value)` / `templateDirectory(envOrPath)`，`ProxySpec` 新增 `plugin(envOrPath)` / `env(name, value)` / `templateDirectory(envOrPath)`；代理专属插件只进入对应代理，`dependencies { }` 继续只注入后端。节点环境禁止声明大小写任意形式的 `MC_TESTKIT_E2E_` 保留前缀。

### 变更
- **统一节点资源预检、运行目录 staging 与环境合并**：普通直连/经代理、集群、压测、单 serve、集群 serve 全部启动路径在清理目录或启动进程前解析参与节点资源；后端节点模板优先并兼容旧 `MC_TESTKIT_E2E_SERVER_TEMPLATE_DIR`，代理按“清理 → 模板 → 框架权威配置 → 平台准备 → 专属插件”重建运行目录；子进程环境优先级固定为“宿主 < 节点 < 框架”，启动日志不输出环境值。

### 修复
- **恢复旧全局模板 env 的相对路径兼容**：`MC_TESTKIT_E2E_SERVER_TEMPLATE_DIR` 继续沿用 v0.4.2 的 `File(raw)` / JVM·Gradle 当前工作目录语义；仅新增 backend / proxy 节点 `envOrPath` 的相对路径按应用项目 `Project.projectDir` 解析，避免多工程子项目接入时旧 CI 路径失效。

## [0.4.2] - 2026-07-04

### 修复
- **Waterfall 模块预下载（`provision/`）**：Waterfall 启动时会把 `/server` 等代理命令作为模块加载，旧模块源仍会请求已 sunset 的 PaperMC v2 API。现在启动 Waterfall 代理前经 Fill v3 预置 `module:*` 产物到运行目录 `modules/`，避免 `cmd_server` 缺失导致集群跨服场景中的 `/server` 被后端当成未知命令。

## [0.4.1] - 2026-07-04

### 修复
- **PaperMC 下载服务迁移（`provision/`）**：将 Paper / Folia / Velocity / Waterfall 的下载解析从已 sunset 的 `api.papermc.io/v2` 迁移到 PaperMC Fill v3（`fill.papermc.io` / `fill-data.papermc.io`），改为读取 `server:default` 对象存储下载 URL 与 sha256，并补齐符合新服务要求的 User-Agent。修复旧端点在 2026-07-01 sunset 后返回 HTTP 410 导致内置 jar 下载不可用的问题；已实机下载校验 Paper、Folia、Velocity、Waterfall 与 BungeeCord jar。

## [0.4.0] - 2026-06-29

> 持久手测模式 serve（第三期·完善）：在自动化 E2E 之外新增一种**并存**的生命周期——复用 `mcTestkit { }` 声明的真实「（可选代理 +）后端 + 被测/依赖插件 + 固化环境契约」拓扑，**起起来挂住**供真人客户端连入手动测试（单后端 / 集群 `/server` 切服 / 可选并起 bot 人机混场），手动停时 Ctrl+C/finally/`stop<Key>Serve` 三重收尾、端口不漏。经**新增第 5 个顶层块** `serve { }` 引入（DSL 4→5 块、加法非破坏，ADR-0006 冻结项 env 前缀/任务命名/协议/结果文件全不动），向后兼容 0.3.0。本机真机覆盖全部 serve 路径（单后端直连/经代理、集群经代理、bot 人机混场、mineflayer 模拟真人客户端连入走动聊天）。见 [ADR-0011](docs/adr/0011-persistent-serve-mode.md)。

### 新增
- **持久手测模式 serve（FR-17，ADR-0011）**：在自动化 E2E 之外新增一种**并存**的生命周期——复用 `mcTestkit { }` 声明的真实拓扑，把「后端（+ 可选经代理）+ 被测/依赖插件 + 固化环境契约」拉起并**挂住**，供真人 MC 客户端连入**手动测试**，而非 bot 驱动 + 结果文件判定 + 自动收尾。经**新增第 5 个顶层块** `serve("name") { backend = …; via = … }` 声明（DSL 由四块演进为五块，加法非破坏、SemVer minor，不改既有块语义）；生成 `serve<Key>`（前台起服、注入插件、就绪后打印连接信息并把后端日志流到控制台、**前台阻塞挂住**到手动停）与 `stop<Key>Serve`（按 pid 兜底收尾）。Ctrl+C 触发 JVM shutdown hook、任务体 `finally`、`stop<Key>Serve` **三重兜底**收尾后端 + 代理（端口不漏、跨平台 pid 收尾）。serve **不判 PASS/FAIL**（不绕过结果文件自判，架构不变量 §3）。**桩空闲机制**：起后端时下发保留哨兵场景 id `__mc_testkit_serve__`（契约常量 `McTestkitContract.SERVE_SCENARIO_ID`）告诉桩进入空闲——`template/harness` 加 `ScenarioName.SERVE` 空闲分支（不驱动 / 不挂超时 / 不写结果 / 不关服、不动真人玩家）；未同步新模板的老桩遇此未知 id 在 `onEnable` 抛错被禁用、服务端照常挂起（对任何桩都安全）。**不做**（FR-17 范围）：世界跨次启动持久化、stdin 控制台转发、在线鉴权（维持 `online-mode=false`）。
- **持久手测·集群拓扑（FR-18，ADR-0011）**：`serve { backends("s1","s2"); via = "wf" }` 把 N 后端 + 代理整套挂起，真人经代理 `/server` 在后端间切换手测、人眼复现跨服 / 崩溃接管类问题。复用 FR-10 集群编排（N 后端全后台 + 单 listener 代理 + 各桩哨兵空闲）+ FR-17 serve 挂起；阻塞等代理进程（某后端宕仍挂着便于看 fallback），`stop<Key>Serve` / Ctrl+C(shutdown hook) / finally 三重收尾全部后端 + 代理。配置期校验集群 serve 须 via、via 路由覆盖全部后端、与单后端 `backend` 互斥（中文报错）。本机真机跑通——2 后端 + Waterfall 代理整套挂起、两桩均哨兵空闲不自停、挂住后 stopDevServe 按 pid 收尾全部、3 端口释放无残留。
- **持久手测·可选并起 bot 人机混场（FR-19，ADR-0011）**：`serve { bot { } }` 可选起场景 bot 把环境驱到某状态（造数据 / 模拟其他玩家），但**不据结果文件判定 / 收尾**——挂住让真人同时连入「人机混场」同测。`ServeSpec` 加 `bot()` / `bot("角色")`（复用 `BotSpec`，多 bot 规则同 FR-16）；起服就绪后起 bot（单后端直连 / 经代理固定协议版本；集群下发 `CLUSTER_BACKENDS` 可 `/server` 切），`stop<Key>Serve` / Ctrl+C / finally 三重收尾含 bot；起 bot 时 `serve<Key>` `dependsOn npmInstallE2eBot`。`launchBots` / `stopBots` 抽出供场景与 serve 共用（`launchScenarioBots` 委托之，行为不变）。配置期校验 serve bot count>=1 / 多 bot 唯一 role / 展开 key 唯一（中文报错）。**注意**：serve 桩空闲不发 `E2E_READY`，serve 的 bot 应用「自驱」action（勿复用等桩 ready 的场景 action）。本机真机跑通——serve 起 bot `Filler` 入服、服务端挂住、stopDevServe 按 pid 收尾后端 + bot、端口释放无残留。

## [0.3.0] - 2026-06-26

> 第三期推进：把自举实机 E2E 从「单服 / 集群 / 压测」三条扩成**全矩阵**——单服(±bot) / 经代理（Waterfall·BungeeCord·**Velocity**）/ 集群 / 压测 / 单场景多 bot（FR-16）/ 崩溃接管（FR-15）/ **Folia 后端**，平台经 `-P` 参数化跑遍「代理 × 后端」；并**实装 Velocity modern forwarding**（补齐 ADR-0003 三代理平台，消除「声明支持却跑不通」的漂移）。集群/压测起 bot 前加端口就绪门，让慢 CI（2 vCPU runner）也稳。全矩阵已本地实机 + CI 实机跑通。向后兼容 0.2.3（任务名 / env / DSL 均加法、无破坏）。

### 新增
- **`template/` 通用薄 `multi-bot` 示例场景（FR-16 自举覆盖）**：桩骨架新增 `ScenarioName.MULTI_BOT` + 多 bot 入服聚合分支——多个各唯一 username 的 bot 直连入服，桩按入服玩家名收集、settle 窗口（15s）末聚合写 PASS（details 含 `count` / `joinedBots`），不含业务玩法，与既有 `cross-server` / `continuous-stress` 薄示例同族；bot 内核加 `multi-bot` action 分发（`scenarios/multiBot.js`）。配合 `e2e.yml` 新增 `e2eMultiBotWithBot` 自举路径 + CI 唯一 username（P1/P2/P3）断言，真机验证 FR-16「多进程唯一身份注入 + 全回收」链路。补充 v0.2.2「不预置多 bot 示例到 template」决策：业务形态多 bot 仍由消费方自加，仅预置此通用薄示例供自举（见 docs/specs/fr-16）。
- **`template/` 桩骨架 Folia 调度兼容（Folia 后端自举覆盖）**：Folia（区域化线程）不支持 Bukkit 全局调度器（`server.scheduler.runTask*` 抛 `UnsupportedOperationException`）。桩改为运行期**反射探测** Folia（存在 `io.papermc.paper.threadedregions.RegionizedServer` 即 Folia）——是则经 `GlobalRegionScheduler.run/runDelayed` 调度，否则走原 Bukkit 调度器；编译期不依赖 Folia 专有 API（反射），对各版本 `paper-api` 均可编译，**Paper 行为不变**。并在 `plugin.yml` 声明 `folia-supported: true`——否则 Folia 直接拒绝加载本插件（`not marked as supporting Folia`），桩根本不会启动。使同一份桩可直接用于 Paper 或 Folia 后端（FR-02/03 支持的后端平台）。配合 `e2e.yml` 新增 `e2eSmoke -Pe2e.backend=folia` 自举路径（Folia 1.20.1，已本地实机跑通）。
- **`template/` 崩溃接管 `crash-takeover` 示例场景（FR-15 自举覆盖）**：桩骨架新增 `ScenarioName.CRASH_TAKEOVER`——默认后端收到 bot 发的 `E2E_TRIGGER_CRASH`（template 约定标记）即 `Runtime.halt` 模拟宕机（不写结果）；bot 内核加「场景级断线重连」（`reconnectOnDisconnect`，默认行为不变），断线后经代理 fallback 重连到存活后端，发 `E2E_CLUSTER_ARRIVED`，存活桩判 PASS；新增 `scenarios/crashTakeover.js`。验证 FR-15「默认后端宕机 → bot 经代理回退到存活后端」的**框架层** fallback 路由（业务层租约 TTL 接管仍由消费方桩在存活后端查共享 DB 改判）。配合 `e2e.yml` 新增 `e2eCrashTakeoverCluster` 自举路径（复用现成集群编排，插件零改）。
- **实现 Velocity 代理 modern forwarding（补齐三代理平台，ADR-0010）**：此前编排对 Velocity 仅 `project.logger.warn` 不生成配置（「声明支持却跑不通」，与 ADR-0003 平台承诺漂移）。现新增 `config/VelocityProxyConfig`（生成 `velocity.toml`：modern forwarding + `forwarding.secret` 文件 + `force-key-authentication=false`（放行无签名 key 的离线机器人，否则 1.19+ 离线 bot 入服/切服被踢）+ 显式空 `[forced-hosts]`（否则 Velocity 用默认示例 forced-hosts 引用不存在 server 拒绝启动）+ N 具名 server + `try` 落地/fallback 顺序）与 `config/BackendVelocityConfig`（后端 `paper-global proxies.velocity.{enabled,online-mode,secret}` 两件套 + 离线 `server.properties`，**不写** spigot.yml bungeecord），编排单后端经代理 / 集群两处接 Velocity；Velocity 用自有版本号（`McTestkitDefaults.VELOCITY_VERSION` 缺省 `3.3.0-SNAPSHOT`，env `…VELOCITY_VERSION` 可覆盖）。**支持**单后端经代理、集群 `/server` 切换与崩溃接管 fallback；**不支持压测钉服**——Velocity 单端口无法「一端口对一后端」，`stress + via=velocity` 配置期中文报错。YAML 深合并 helper 抽到 `config/YamlEditing.kt` 供 BungeeCord/Velocity 共用（去重）。配合 `e2e.yml` 经 `-Pe2e.proxy=velocity` 跑 `e2eExampleBotViaPx` / `e2eCrossServerCluster` 自举。

### 变更
- **集群/压测起 bot 前加端口就绪门（编排稳定性）**：起 bot 前先轮询等全部后端 + 代理端口可 TCP 连接再放 bot（Paper 启动末尾才绑监听端口≈服务端就绪、桩已起），**确定性**等进程就位再连——取代「bot 盲目重试去赛进程启动」的时序竞态。慢 CI（2 vCPU runner 上多服顺序起服、CPU 紧张、后端世界生成慢）上不再间歇性「等待玩家加入超时」；快环境几秒就绪、不受影响。端口迟迟不开（启动失败）则到就绪门上限（300s）报清晰中文错误，而非含糊的「等待玩家超时」。同时放宽 `wait-for-player` / bot `connectTimeout` / workflow `timeout-minutes` 作失败兜底。
- **自举实机 E2E 矩阵扩展（CI）**：`e2e.yml` 一次性消费者工程改为按 `-Pe2e.proxy`（waterfall/bungeecord/velocity）与 `-Pe2e.backend`（paper/folia）+ `-Pe2e.backendVersion` **参数化平台**，同一套场景/任务名跑遍「代理 × 后端」矩阵，避免为每个平台另起消费者工程。新增三条自举路径：单服 + bot 直连（`e2eExampleBotWithBot`）、经 Waterfall 代理单后端 + bot（`e2eExampleBotViaPx`，补 FR-08 金标准路径的自举覆盖）、经 BungeeCord 代理集群跨服（`e2eCrossServerCluster -Pe2e.proxy=bungeecord`）。Velocity 维度因单端口不支持压测钉服，消费者按 `-Pe2e.proxy` 自动跳过压测场景。纯 CI / 自举测试增强，不改插件与 `template/`。

## [0.2.3] - 2026-06-23

> 收口首批代码 review 发现的修复：FR-16 多 bot 配置期 key/username 唯一性校验、FR-02 下载缓存原子化与下载器加固、FR-06 结果文件原子落盘契约，以及若干健壮性 / 注释收口。均为对已交付能力的正确性 / 健壮性硬化，纯修复、无新功能、无破坏性变更，向后兼容 0.2.2。

### 修复
- **多 bot 展开 key / username 唯一性校验**（FR-16，修 review J1）：配置期此前只校验 `role` 唯一，但 `role` 不同的两个 bot 展开后仍可能撞 pid/log key——如 `bot("w"){count=2}`（派生 `w-1`/`w-2`）与 `bot("w-1"){}`（派生 `w-1`）——撞车会让 `bot-w-1.pid` 互相覆盖、收尾按 key 杀时漏掉一个进程而**残留占端口**（违反「多 bot 全回收」）。新增 `BotProcessPlanner.firstConflict` 以**展开真源**查 key/username 重复，配置期中文报错；补穷举与配置期复现测试。
- **下载缓存原子化，杜绝并发读到半成品 jar**（FR-02，修 review J2）：临时文件改在缓存目标**同目录**创建（与目标同卷），移入缓存用 `Files.move(ATOMIC_MOVE)` 原子替换——并发解析同一 jar 时读者只会看到「无文件」或「完整文件」，消除旧实现「系统 temp 跨卷 → 退化为非原子 `copyTo` → 覆盖期间被读到半成品」的缓存损坏；并修 `moveIntoCache` 旧 `check(...)` 吞掉 `copyTo` 失败的死代码（移动失败现抛中文错误）。
- **进程 pid 落盘失败即强杀，不留无法收尾的孤儿**（FR-02）：`ServerLauncher` 起进程后写 pid 文件失败时强制结束刚启动的进程并抛中文错误（避免「进程在跑但无 pid 可收尾」残留占端口）。
- **下载器加固**（FR-02）：`Downloader` 拒绝 `https → http` 的不安全重定向降级、`fetchText` 加 16 MiB 响应上限（挡异常/被劫持的超大响应吃满内存）、连接/读取超时提为具名常量；`JsonLite` 畸形数字字面量（如 `1.2.3`）改抛中文错误而非英文 `NumberFormatException`，`\f` 转义分支用 `''` 字面量替代源码中的裸控制字符。
- **结果文件须原子落盘**（FR-06，修 review J3）：`docs/API.md §3.5` 明确约定桩写结果文件须原子完成（写同目录临时文件 + 原子 rename），避免编排 verify 读到「写了一半」的结果而误判（集群/压测轮询结果文件、消费方桩异步写时存在并发窗口）；`template/harness` 的 `ScenarioResultWriter` 改为原子写出作示范。同时澄清 `ServerProperties` 的「保留」仅就**键值**而言——底层 `Properties.store` 不保留注释/键序、且带时间戳，写回非逐字节幂等（对 E2E 用途无影响）。

## [0.2.2] - 2026-06-23

> 单场景多 bot（FR-16）：一个 `scenario { }` 可驱动多个 bot——异质具名角色（如管理 GUI 的 `admin` + `target`）+ 同质批量复制（`bot { count = N }`，各唯一 username、经 `BOT_INDEX` 区分），用于集群多 bot 各自经代理切服、单后端多 bot 直连分角色。复用既有 env / 任务名、零新增，与压测「同质钉服」划清边界。纯增量，向后兼容 0.2.1；交付以解锁下游 某个真实消费方「N 玩家切服不回档」与「管理 GUI 双角色」两个 E2E（实机由下游接 g16 / gui-edit 闭环验收）。

### 新增
- **单场景多 bot**（FR-16）：一个 `scenario { }` 可驱动多个 bot——**异质**（多个具名 `bot("角色") { }`，各自 `username` / `action` / `env`，如管理 GUI 的 `admin` + `target` 双角色）与**同质批量**（`bot { count = N }` 复制 N 份，各唯一 `username`、经 `BOT_INDEX`（1..N）区分，如集群 N 个并发切服玩家）。用于集群（多 bot 各自经代理 `/server` 切）与单后端（多 bot 直连，可分角色）。**零新增 env / 任务名**：复用 `BOT_USERNAME`（多进程强制唯一）/ `BOT_ACTION` / `BOT_INDEX` / `CLUSTER_BACKENDS`，声明多 bot 时既有 `launch<Key>Bot` / `e2e<Key>` / `e2e<Key>WithBot` / `e2e<Key>Cluster` **起多个 bot 进程**并随场景结束按 pid 全部收尾（集群多 bot 收尾并入 `stop<Key>Cluster`）。与压测 FR-11「同质钉服」划清边界（压测场景禁用 `count` / 多 bot）。结果仍由桩按 username/index 聚合（结果文件唯一权威）。新增纯函数 `BotProcessPlanner`（`expand` 场景 bot 列表 → 每进程身份；`extraEnvironments` → 每进程追加 env：唯一名/序号/共享 `CLUSTER_BACKENDS`，均穷举单测）与配置期校验（`count>=1`、多 bot 须各有唯一 `role`、压测禁 `count`/多 bot，中文报错）。下游 某个真实消费方 据此迁移「N 玩家切服不回档」与「管理 GUI admin/target 双角色」两个 E2E。见 docs/specs/fr-16-multi-bot-per-scenario.md、ADR-0009。向后兼容：现有单 `bot { }` 行为不变。

## [0.2.1] - 2026-06-23

> 集群代理崩溃接管 fallback（FR-15）：listener `priorities` 含全部后端，默认后端宕机时 bot 重连经代理回退到存活后端，支撑「崩溃接管」类 E2E（某真实消费方 G15 实机 PASS）。纯增量，向后兼容 0.2.0。

### 新增
- **集群代理 listener `priorities` 改为全部后端有序列表**（FR-15，首个仍为默认服 + 其余作 fallback）：默认后端宕机时 bot 重连经代理**回退到下一个存活后端**，支撑「崩溃接管」类 E2E（某后端崩溃 → bot 落到存活后端、由其在归属租约 TTL 过期后接管上线）。正常 `/server` fast-transfer 切换与 `force_default_server` 落默认服行为不受影响。消费方据此迁移 G15 崩溃接管 E2E（实机 PASS）。`ClusterProxyConfigTest` 增 priorities 含全部后端的断言。

### 修复
- CI / 构建：`gradlew` 与 `template/harness/gradlew` 之前以非可执行（100644）入库（Windows 提交丢失 Unix 可执行位），导致 Linux runner / Unix 环境 `./gradlew` 报 `Permission denied`、CI 构建失败；改为可执行（100755）入库，修复 CI 与「消费方照抄 `template/` 后在 Unix 上直接跑 `./gradlew`」。

## [0.2.0] - 2026-06-23

> 面向下游跨服一致性 E2E 接入的增量版本：编排为每个后端下发声明名，使消费方能给同组各服派生不同 `server-id`（跨服归属 / 转服交接所需）；附测试环境默认 peaceful 难度、桩兼容更新版 Kotlin 编译的被测插件 API，以及 CI（GitHub Actions）与 ktlint 风格门禁的工程化。纯增量，向后兼容 0.1.0。

### 新增
- **每后端身份注入**（FR-12）：编排起**每个**后端（集群 / 压测后台、单后端前台三条路径）时下发新 env `MC_TESTKIT_E2E_BACKEND_NAME` = 该后端 DSL 声明名（与下发给 bot 的 `CLUSTER_BACKENDS` 同源、有序对应）；消费方据此 per-backend 派生身份（如同组各服不同 `server-id`，跨服归属 / 转服交接所需）。`template/harness` 演示读取并写入结果明细。编排只「告诉每个后端它是谁」，不规定怎么用。见 docs/specs/fr-12-per-backend-identity.md。
- **测试环境默认 peaceful 难度**（FR-13）：最小 `server.properties` 默认写 `difficulty=peaceful`，保护测试玩家不被怪物 / 环境杀；**仅在消费方服务端模板未设 `difficulty` 时才默认**，模板已设则保留其值。
- **桩兼容更新版 Kotlin 编译的被测插件 API**（FR-14）：`template/harness` 加 `-Xskip-metadata-version-check`，使桩能 `compileOnly` 引用「元数据版本高于本工程编译器可读上限」的被测插件类（仅编译期跳过，运行期字节码仍兼容）。
- CI/CD：新增 GitHub Actions 工作流——`ci.yml`（每次 push / PR 跑插件构建 + 单元/TestKit 测试 + 模板 bot prettier/eslint/audit）、`e2e.yml`（手动或打版本 tag 触发，自举跑通 smoke + 集群跨服 + 持续压测三类实机 E2E）；README 加 CI / E2E 状态徽章。
- 代码风格门禁：接入 ktlint（`org.jlleitschuh.gradle.ktlint`，风格 `intellij_idea`，规则取舍集中在 `.editorconfig`）；`ktlintCheck` 挂到 `check` → `build`，`./gradlew build` 即跑风格检查；既有代码已用 `ktlintFormat` 规整。

## [0.1.0] - 2026-06-22

> 首个正式版本：面向 Minecraft 插件的「全平台 E2E 编排」Gradle 插件 + 配套脚手架模板。内置自实现的服务端/代理下载与运行，声明式拓扑 DSL，覆盖单后端、经代理、多后端集群跨服切换、多后端持续压测；以首个接入项目为消费者实机跑通 smoke、经 Waterfall 代理购买、跨服集群与持续压测。平台范围 = Paper/Folia 后端 + Velocity/Waterfall/BungeeCord 代理（不含 Spigot/Bukkit/Sponge，ADR-0003）。

### 新增
- **Gradle 插件骨架**（`top.wcpe.mc-testkit`）：`java-gradle-plugin` + `kotlin-dsl`，Kotlin 语言/API 版本锁 1.9（同时兼容 K1/K2 消费方），发布到 maven.wcpe.top（凭据走 Gradle 属性 / 同名环境变量，不入库）。
- **内置下载与运行**（`provision/`）：插件自实现下载——Paper/Folia/Velocity/Waterfall 经 PaperMC 下载 API、BungeeCord 经 SpigotMC Jenkins，按 平台/版本/构建号 缓存并 hash 校验复用；`MC_TESTKIT_E2E_*_JAR` 覆盖优先且跳过下载、`*_VERSION` 可覆盖；精简子进程启动助手（`-jar` 起服务端/代理、pid 落盘）。**不外挂第三方下载库**。代理下载版本缺省取后端版本，Waterfall 在 PaperMC 按 major.minor 归一（避免传补丁号版本 404）。
- **声明式拓扑 DSL**（`mcTestkit { }`）：声明后端 / 代理 / 路由 / 场景 / 依赖注入；端口按基数 + 序号推导（显式优先）；配置期校验节点重名、路由目标、端口冲突、场景引用缺失等并报**中文**错误。
- **任务自动编排**（`task/` 整合器）：按声明数据驱动注册 `prepareE2e<Key>` / `e2e<Key>` / `e2e<Key>Via<Proxy>` / `launch<Key>Bot` / `e2e<Key>WithBot` 及固定名 `npmInstallE2eBot` / `syncE2eRuntimeCache` / `purgeE2eRuntimeCache`；前台后端自停 + 后台代理 / 机器人按 pid 在 `finalizedBy` + try/finally 双保险收尾（不残留占端口）；判定**只认结果文件**。机器人目录经 Gradle 属性 `mcTestkit.botDir` 定位，可移植、不写死绝对路径。
- **多后端集群编排**（FR-10）：场景声明 `backends("s1","s2")` 即「集群场景」——N 后端全后台 + 代理「单 listener + N 具名 server」，机器人经代理 `/server <name>` 跨服切换，桩跨服判定；任务 `e2e<Key>Cluster` / `stop<Key>Cluster`；env `MC_TESTKIT_E2E_CLUSTER_BACKENDS`。见 ADR-0008。
- **多后端持续压测编排**（FR-11）：场景声明 `stress { botsPerServer; durationSeconds }` 即「压测场景」——N 服 + 代理「N listener 一端口对一后端」钉服（或直连），每服 M 个 bot 进程钉本服持续随机施压，各服桩收集本服各 bot `E2E_STRESS_RESULT` 聚合写本服结果，框架读全部 per-server 结果聚合判定；业务不变量（不超卖等）由消费方桩查共享 DB 自断言（框架只收集 + 聚合）；任务 `e2e<Key>Stress` / `stop<Key>Stress`；env `BOT_INDEX` / `STRESS_RANDOM_SEED` / `STRESS_DURATION_SECONDS`。见 ADR-0008。
- **固化环境契约**（`config/`，一处固化、消费方默认生效）：`server.properties` 真实读改写回（保留未涉及键）；BungeeCord 后端三件套（`online-mode=false` + `spigot.yml settings.bungeecord` + `paper-global.yml proxies.bungee-cord.online-mode`）与代理 `config.yml`（单后端 / 集群 / 压测三种拓扑）**均用真实 YAML 对象读写 / 深合并**（snakeyaml）生成，不做字符串 / 正则替换；经代理机器人协议版本固定为后端版本；依赖（数据源 / Redis）注入缺失的通用中文报错（不写死具体依赖名）。
- **机器人驱动 + 结果判定**（`bot/` + `verify/`）：mineflayer 机器人后台进程启动、pid 收尾（跨平台）、按 `MC_TESTKIT_E2E_` 名构建连接 / 超时 / 协议环境变量；结果文件读取判 PASS/FAIL（只认结果文件、缺失或失败抛中文错误）。
- **`template/` 脚手架**（纯拷贝物，不入插件构建）：`harness/` Kotlin Bukkit/Paper 桩骨架（独立 Gradle 子工程、paper-api compileOnly、内置 smoke / example-bot / cross-server / continuous-stress 场景、结果写出、控制协议）+ `bot/` mineflayer 机器人内核（端口探测 / 重试、控制消息等待、按 action 分发、示例 / 跨服 / 压测场景、eslint + prettier）+ 复制接线说明。
- **冻结对外契约**：DSL 四个顶层块、任务命名约定、环境变量前缀 `MC_TESTKIT_E2E_`、机器人↔桩控制协议、结果文件约定（见 `docs/API.md`、ADR-0006）。

> 发版时把"未发布版本"段切成 `## [X.Y.Z] - YYYY-MM-DD`，再新建空的"未发布版本"段。
