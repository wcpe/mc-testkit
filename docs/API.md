# 接口契约：mc-testkit

> 对外接口的单一真源。始终原地更新到当前契约。
>
> **现状**：FR-01 已落地，**对外契约的形态与命名已冻结**（插件 id / `mcTestkit { }` DSL 形态 / 任务命名约定 / 环境变量前缀 / 控制协议 / 结果文件），见 ADR-0006。标注「随实现补全」者为 FR-02+ 会扩充的**细节**（如 env 全集、下载/运行细节），但其前缀 / 命名风格不再变。破坏性变更按 §1 升 major。

## 1. 通用约定

- 接口形态有四类：① Gradle DSL `mcTestkit { }`（Kotlin）；② 自动生成的 Gradle 任务；③ 环境变量约定；④ 机器人↔桩控制协议（聊天/插件消息）。
- 版本：随插件 SemVer；破坏性 DSL/任务名/env 前缀/协议/结果键变更按 SemVer 升 major 并在 CHANGELOG 写迁移。
- 编码：配置文件 UTF-8；YAML 字段遵循 `.claude/rules/config-files.md`（kebab-case + 中文注释）。
- 插件 id：`top.wcpe.mc-testkit`；DSL 扩展名：`mcTestkit`；实现类：`top.wcpe.mc.testkit.McTestkitPlugin`。

## 2. 错误约定

- **配置期**（Gradle 配置/校验）：必填项缺失、节点环境变量名非法、路由目标后端不存在 → 抛 Gradle 异常，**中文**说明缺什么、怎么补。
- **启动前资源预检**：任务涉及的依赖 jar、节点模板和代理插件任一缺失、类型错误或目标文件名冲突时，在清理首个运行目录或启动首个节点前中文失败。
- **执行期**（场景运行）：场景失败 → verify 任务抛错使构建失败（CI 非零退出）；失败原因写入结果文件 `message` 字段与对应日志（服务端 `logs/`、机器人 `*-bot-*.log`、代理 `proxy.log`）。

## 3. 接口 / 方法

### 3.1 DSL：`mcTestkit { }`（形态已冻结）

声明测试拓扑、场景与依赖注入。FR-01 冻结四个顶层块的形态；行为（拓扑解析、端口推导、校验、任务编排）由 FR-03/04 实现。平台便捷量（`paper`/`folia`/`spigot`/`velocity`/`waterfall`/`bungeecord`）让消费方无需 import 枚举。

```kotlin
mcTestkit {
    // 后端节点：platform 默认 paper；version 默认 1.20.1（也支持 26.2 等新版号）；port 省略则由拓扑解析按端口基数推导
    backend("s1") {
        platform = paper          // paper | folia | spigot（ADR-0003/0013）
        version = "1.20.1"        // 或 "26.2"（MC 新版号方案，无 1. 前缀）
        port = 25565              // Int?，可省
        env("MYPLUGIN_NODE", "s1")
        templateDirectory("MC_TESTKIT_E2E_S1_TEMPLATE_DIR")
        mavenServer("io.papermc.paper:paper:1.12.2") // 可省；服务端 jar 来自 Maven 坐标（优先级：*_JAR > 本坐标 > 内置下载）
        runDirectory = "run/s1"   // 可省；持久运行目录（相对工程目录），不再每轮清空，世界与插件数据留到下一轮（FR-33）
    }
    backend("s2") { version = "1.20.1" }
    // 代理节点与路由
    proxy("wf") {
        platform = waterfall      // velocity | waterfall | bungeecord
        version = "3.1.1"         // 可省；Velocity 使用自身版本号
        javaVersion = 17          // 可省；按 MC_TESTKIT_JAVA_HOME_17 选择运行时
        port = 25577              // Int?，可省
        routesTo("s1", "s2")      // 转发到的后端名（路由目标存在性配置期校验）
        plugin("MC_TESTKIT_E2E_PROXY_PLUGIN_JAR")
        jvmArg("-Dexample.flag=true")
        javaAgent("SERVERPROBE_AGENT_JAR")
        env("MYPLUGIN_PROXY_NODE", "wf")
        templateDirectory("MC_TESTKIT_E2E_PROXY_TEMPLATE_DIR")
    }
    // 端到端场景
    scenario("smoke") { backend = "s1" } // 无机器人：仅 prepare + verify
    scenario("buySuccess") {
        backend = "s1"            // 运行于哪个后端（null=默认/单后端）
        via = "wf"               // 经哪个代理（null=直连）
        bot {                     // 有机器人驱动
            username = "BuyBot"
            action = "buy-success" // 控制动作 / 场景 id（与桩、机器人侧一致）
            env("MYPLUGIN_SHOP_TITLE", "E2E Shop") // 业务 env 原样透传给机器人（消费方自定名，不进框架契约）
        }
    }
    // 集群场景（FR-10，ADR-0008）：在 scenario 块内加 backends(...) 即多后端，bot 经代理 /server 切换
    // 此处使用消费方自己的脚本与桩。仓库的双服示例见 template/network.gradle.kts。
    scenario("route-probe") {
        backends("s1", "s2")      // 多后端引用（有序）；非空即集群场景，与单后端 backend= 互斥
        via = "wf"               // 集群必经代理（bot 经它在后端间 /server 切换）
        bot { username = "Switcher"; action = "route-probe" }
    }
    // 压测场景（FR-11，ADR-0008）：scenario 块内加 stress {} 即压测，每服 botsPerServer 个 bot 钉服持续施压
    scenario("continuous-stress") {
        backends("s1", "s2")      // N 服（钉服压测；与单后端 backend= 互斥）
        via = "wf"               // 可选：经代理 N-listener 钉服；省略则 bot 直连后端端口
        stress { botsPerServer = 100; durationSeconds = 300 } // botsPerServer/durationSeconds 必填 >0
        bot { username = "Stress"; action = "continuous-stress" }
    }
    // 长时间场景（FR-32）：按场景放宽等桩写出结果文件的上限（秒，默认 600，须 >0）；各类场景通用
    scenario("long-load") {
        backend = "s1"
        resultTimeoutSeconds = 1500 // 要给足「起服 + 场景全程 + 收尾」
        bot { username = "Load"; action = "long-load" }
    }
    // 单场景多 bot（FR-16，ADR-0009）·异质双角色（单后端直连）：多个具名 bot("角色")，各自 username/action/env
    scenario("gui-edit") {
        backend = "s1"
        bot("admin") { username = "Admin"; action = "gui-admin" }   // OP，经 GUI 菜单编辑 target
        bot("target") { username = "Target"; action = "gui-target" } // 被编辑对象
    }
    // 单场景多 bot（FR-16）·同质批量（集群 N 个切服 bot）：count 复制 N 份，各唯一 username、经 BOT_INDEX 区分
    scenario("g16") {
        backends("s1", "s2"); via = "wf"
        bot { username = "P"; action = "g16"; count = 8 }   // 复制 8 份：username P1..P8、BOT_INDEX 1..8，各自经代理 /server 切
    }
    // driver 车道（通用进程驱动）：消费方自带的任意命令（calcite 真客户端 / 外部驱动），
    // 编排像管 bot 一样管它的生命周期——按场景起、场景结束必杀净
    scenario("calcite-pilot") {
        backend = "s1"
        driver {
            command = "node"
            // workDir 已是 calcite：脚本路径相对它写，端口用后端 s1 实际监听的 25565
            args("join.mjs", "127.0.0.1", "25565", "CalcitePilot", "../build/calcite/evidence.json")
            workDir = "calcite"             // 相对工程根；缺省 = 工程根
            env("CALCITE_MC_VERSION", "1.20.1")
            killTimeoutSeconds = 15         // 温和收尾上限，超时升级强杀（默认 15）
        }
        // 多 driver：driver("probe") { command = "java"; args(...) } —— 多 driver 时各自须唯一角色名
    }
    // 持久手测（serve，FR-17，ADR-0011）·**新增第 5 个顶层块**：起拓扑挂住供真人客户端手测，不跑 bot、不判定
    serve("dev") {
        backend = "s1"            // 起哪个后端（null=默认/单后端）
        via = "wf"               // 经哪个代理（null=直连）；设了须 routesTo 该后端
    }
    // 集群 serve（FR-18）：声明 backends(...) 即多后端整套挂起，真人经代理 /server 切服手测
    serve("cluster") {
        backends("s1", "s2")      // 多后端（须配 via 代理，与单后端 backend 互斥）
        via = "wf"
    }
    // 注入到后端运行目录的待测/依赖插件 jar；不注入代理
    dependencies {
        pluginUnderTest = "MC_TESTKIT_E2E_PLUGIN_UNDER_TEST_JAR" // 环境变量名或路径，运行期解析
        // pluginUnderTest(from = tasks.named<ShadowJar>("shadowJar")) // 产物来源，与上一行互斥（二选一），见下「待测插件产物来源」
        plugin("SampleLib")                                     // 环境变量名或路径，运行期解析
        mavenPlugin("com.example:foo-plugin:1.2.0")             // Maven 坐标，按 Gradle 原生依赖解析拉取
    }
    // 多版本矩阵（versionMatrix，第 6 个顶层块）：声明 N 个 MC 版本，自动展开 backend + scenario
    // 并注册串行聚合任务 e2eMatrix<Key> / e2eMatrix<Key>SmokeOnly（mustRunAfter 链）
    versionMatrix("nms") {
        platform = paper          // 默认 paper；也支持 folia / spigot
        portBase = 25600          // 默认 25600；条目端口 = portBase + 序号
        botUsernamePrefix = "Tb"  // bot-full 用户名前缀 → Tb1206
        botAction = "taboolib-full" // bot 场景 action（与机器人分发表一致）
        entry("1.20.1")                 // key 自动推导为 1201，smoke
        entry("1.20.6") { bot = true }  // full-1206 + bot
        entry("26.2", key = "262")      // 显式 key
        // versions("1.21.1", "1.21.5")  // 批量 smoke
    }
}
```

**结果等待上限（`resultTimeoutSeconds`，FR-32）**：编排以「桩写出结果文件」为场景完成信号，等它的上限默认 600 秒（`McTestkitDefaults.RESULT_TIMEOUT_SECONDS`），可按场景声明 `resultTimeoutSeconds` 覆盖，须 >0（否则配置期中文报错）。直连、经代理与集群场景到点仍无结果即强制结束节点并判失败，报错带出实际上限；压测场景先等 `stress.durationSeconds`，再额外等 `resultTimeoutSeconds`。场景自身要跑很久（长时间负载、长观测窗口）时，上限要给足「起服 + 场景全程 + 收尾」，否则未跑完的场景会被当作桩未收尾而截断。同一上限也推出场景 bot 与场景钩子后台进程的监管期限：`resultTimeoutSeconds`（压测再加 `stress.durationSeconds`）+ 600 秒宽限，到期仍未收尾的进程判 TIMEOUT 并结束本 run；serve 人机混场的 bot 不设期限，随 serve 或构建结束收尾。

**版本矩阵展开规则**：每个条目生成
- 后端 `backendNamePrefix + key`（默认 `v` + key，如 `v1201`）
- `bot=false` → 场景 `smoke-<key>`（ACTIVE 即跑，无机器人）
- `bot=true` → 场景 `full-<key>` + bot（`e2eFull<Key>WithBot`）
- 聚合 `e2eMatrix<Key>` dependsOn 全部场景任务，并用 `mustRunAfter` 串行，避免并行起多套 Paper
- 矩阵名/条目 key 与既有 backend/scenario 撞名时配置期中文报错

**节点运行时注入（FR-20/22）**：`BackendSpec` 提供 `env(name, value)`、`templateDirectory(envOrPath)`、`jvmArg(value)`、`javaAgent(envOrPath)` 与 `mavenServer(coordinate)`；`ProxySpec` 额外提供独立 `version`、`javaVersion`、`plugin(envOrPath)`、`env(name, value)`、`templateDirectory(envOrPath)`、`jvmArg(value)`、`javaAgent(envOrPath)` 与 `mavenServer(coordinate)`。`javaAgent` 在执行期优先按环境变量取值，否则按路径解析；同一节点重复声明同名 `env` 时后值覆盖前值，不同节点互不共享。`dependencies { }` 的语义不变，仍只把待测与依赖插件注入后端；代理插件只能经对应代理节点的 `plugin(...)` 声明。`mavenServer` 的非快照坐标命中镜像后可离线复用；`-SNAPSHOT` 坐标每次重新核对仓库并刷新镜像，避免验收被旧快照遮挡。设置对应平台的 `*_JAR` 覆盖时坐标不参与解析，即使在配置缓存构建下也不会被仓库可达性阻断。

新增 `BackendSpec` / `ProxySpec` 的 `envOrPath` 先按环境变量名读取：非空环境值优先且不再回退；未设置或空值时把声明本身作为路径。绝对路径原样使用，相对路径相对应用插件的 `Project.projectDir` 解析；代理插件必须是存在的普通 `.jar` 文件，模板必须是存在的目录，否则在启动任务涉及的任一节点前中文失败。后端未声明节点模板时继续兼容旧全局 `MC_TESTKIT_E2E_SERVER_TEMPLATE_DIR`，声明后只使用节点模板。

旧全局 `MC_TESTKIT_E2E_SERVER_TEMPLATE_DIR` **不改成新增 `envOrPath` 语义**：其非空值保持 v0.4.2 的 `File(raw)` 解析方式，绝对路径原样使用，相对路径按 JVM / Gradle 当前工作目录解析；在多工程中应用插件于子工程时，也不会改按该子工程的 `Project.projectDir`。因此旧 CI 若从根工程 / 既有 Gradle 工作目录提供相对模板路径，无需迁移。

节点 `env(...)` 的名称不能为空、不得含等号或空字符，也不得以 `MC_TESTKIT_E2E_` 开头（大小写不敏感）；该保留前缀限制不影响把同前缀字符串用于 `plugin(...)` / `templateDirectory(...)` 的资源定位。子进程环境优先级固定为**宿主环境 < 节点环境 < 框架权威环境**；后端节点环境只进入对应后端，代理节点环境只进入对应代理，`ServerLauncher` 启动日志不输出环境值。

**机器人运行时选择**。省略实现声明或在 `bot` 内调用 `mineflayer()` 均沿用脚本路径。一个 `bot` 只能显式选择一次运行时。原生和脚本运行时不能在同一场景混用。

**原生机器人（FR-37）**。直连协议由后端的 Minecraft 版本确定，见 [Paper 直连版本及已验动作](specs/mcbot-capabilities.md#paper-直连)。未列出的版本在配置期报错，不会自动切换驱动。在场景的各个 `bot` 内声明 `mcbot { … }` 选择原生路径。固定 `version: String`（默认 `v0.38.1`），可设 `executable: File?` 指向受信任的本地程序，`disconnectAfterMs: Long?` 为最后一个动作后等待离场的毫秒数（0–60000，默认保持在线）。用 `waitSpawn(timeoutMs)` 限定首次出生时限。出生后各角色按声明顺序执行 `waitReady()`、`waitMessage(...)`、`registerChannel(...)`、`unregisterChannel(...)`、`sendPayload(...)`、`waitPayload(...)`、`switchItem(...)`、`command(...)`、`chat(...)`、`look(...)`、`moveTo(...)` 和 `awaitBarrier(...)`。声明消息或插件消息等待时自动订阅与取消，`waitReady` 只接受场景名完全匹配的系统消息。通过 `include(scenario, parameters)` 展开可复用的 `McbotScenario`，参数为字符串映射，片段可读取场景名和角色名。`switchItem`、`command` 和插件消息动作支持可选的 `timeoutMs`。`step` 只分派文本参数动作，二进制插件消息使用类型安全的方法。旧的单参数方法继续可用。

死亡后使用 `respawn(readyMessage, timeoutMs)` 请求重生。新世界的快照、活动容器 `openWindow()`、目标交互 `interactEntityFromPayload` 与方块等待 `waitBlockChange` 见[交互状态恢复](specs/fr-37-world-recovery.md)。同身份离场使用 [reconnect](specs/fr-37-native-bot.md#同身份离场与重连)，代理切服使用 [switchServer](specs/fr-37-native-bot.md#bungeecord-代理)。

集群可选 `requireAllBackends = true`，各服结果保存在 `results/cluster-场景名/后端名.properties`。各服桩完成初始化后在同目录创建 `后端名.ready`，编排等齐本轮标记才启动 Bot。就绪标记不参与判分。仅在所有本轮结果均为 PASS 时成功。见[跨服模板](../template/network.gradle.kts)和[运行方法](../template/README.md#受控离场与跨服)。

**双服故障接管**。场景内调用一次 `expectBackendExit(backend: String, exitCode: Int)`，指定有序 `backends` 中的第一个后端，退出码为 1 至 255。只适用于 BungeeCord、两个不同后端、一个 Bot 的非压测集群。与 `requireAllBackends = true` 互斥。mcbot 必须恰好声明一次切换至第二个后端的 `switchServer`，原生代理的平台和版本限制保持不变。

两服各自生成 `.ready` 后，编排在同一结果目录创建 `<默认服>.armed`，内容为本轮后端进程号和退出码，以冒号分隔。默认服桩确认本机进程号与预期码，将一次性许可文件改名为 `<默认服>.fault`，只模拟当前测试 JVM 退出，不写业务结论。编排观察真实进程并记录 `<默认服>.exit`。若任一后端在授权前已有结论，或存活服在故障触发前写出结果，本轮失败。只有故障证据、退出码和存活服的 `<存活服>.properties` 都通过才能完成。轮次开始前清理旧证据，收尾时撤销剩余许可。应直接启动测试 JVM，不能用不同进程号的包装程序代替它。详见[模板与反例](../template/README.md#故障接管)。

[逐连接取证示例](../template/forensics/README.md)组合频道注册、二进制发送、重连和按来源等待消息。采集结束信号和每帧摘要字段仅供该独立观察插件使用。

玩家背包支持 checkInventory 和 waitInventory。前者核对单份快照，后者等待同一修订上所有条件匹配。语义及示例见[背包和光标](specs/fr-37-native-bot.md#背包和光标)。

控制端在登录前及每次首次出生后执行[动作能力预检](specs/mcbot-capabilities.md)。只声明 `waitSpawn` 时不要求切槽、命令、消息、插件频道或 console 命令能力。仅执行 `disconnectAfterMs` 对应的角色离场不会退出控制进程，进程由本次构建收尾。详见 [Kotlin 原生 Bot](specs/fr-37-native-bot.md) 和[发行程序验收](specs/fr-37-mcbot-distribution.md)。

[独立消费模板](../template/README.md)提供单人和多角色任务。`-Ptarget`、`-Pruntime`、`-Pprofile`、`-PmcbotVersion`、`-PmcbotBin`、`-PserverFiles`、`-PtestPort` 由示例构建脚本读取，仅在这个模板中生效。其他工程可在 `mcbot { }` 中设置 `version` 和 `executable`。

**并行角色与屏障**。直连单后端的 mcbot 场景可并行执行多个角色。场景内用 `barrier("name")` 声明参与者与时限，在每个参与角色的 `mcbot` 块中调用 `awaitBarrier("name")`。参与者使用展开后的标识，如 `worker-1`、`worker-2`、`worker-3`。同名屏障可分轮复用。原生角色的 `failurePolicy` 默认为 `McbotFailurePolicy.FAIL_FAST`。需要同伴在局部故障后继续执行时，可为指定角色显式选择 [`McbotFailurePolicy.ISOLATE`](specs/fr-37-parallel-barriers.md#角色故障策略)。详见[多角色声明、取消及真服验收](specs/fr-37-parallel-barriers.md)。[multi-bot 对照模板](specs/fr-37-multi-bot-comparison.md)另由服务端检查全员在线时长和真实退出，屏障完成本身不能判定成功。

**bot 原版 OP 提权（`bot { op = true }`，FR-29，[ADR-0027](adr/0027-bot-command-channels.md)）**：`BotSpec` 新增显式开关 `op`，默认 `false`。开启后框架在**起服前**按该 bot 的用户名写后端运行目录的 `ops.json`，机器人就能以**普通玩家身份**执行需要权限的命令，且完整走一遍服务端的玩家权限检查路径（`PlayerCommandPreprocessEvent`、权限节点校验、指令拦截都会真的被过一遍）：

```kotlin
scenario("admin-flow") {
    backend = "s1"
    bot("admin") {
        username = "Admin"
        op = true               // 该 bot 以 OP 身份入服
    }
}

// 同质复制同样生效：count = 4 会展开成 4 个用户名，全部提权
scenario("batch-admin") {
    bot { username = "P"; action = "admin-batch"; count = 4 }
}
```

- **写什么**：`{"uuid":"…","name":"<用户名>","level":4,"bypassesPlayerLimit":true}`。`uuid` 按离线模式算法派生（`MD5("OfflinePlayer:<name>")`，带连字符小写、version 3 / IETF variant）。写错会被服务端**静默忽略**——不报错、不告警，只是命令仍然没权限，所以框架替你算。
- **用哪个名字**：与实际起进程用的 `…BOT_USERNAME` **同源**（显式 `username` > 角色名 > action > 场景名；`count > 1` 展开成 `<基名><序号>`），无需自己推导。
- **覆盖范围**：直连 / 经代理 / 集群 / 压测的**每个后端**各写一份（集群 / 压测有 N 个后端就有 N 份 `ops.json`；压测的用户名形如 `<基名>_s<服序号>_<bot序号>`）。
- **合并而非覆盖**：消费方模板自带 `ops.json` 时保留其**全部原有条目**（含字段值），只追加缺失的 bot 条目——覆盖会静默剥夺已有的 OP。若已有文件顶层不是 JSON 数组，起服前以中文错误拦下，不静默覆盖。
- **1.7.10 静默跳过**：该版本本身不支持 bot（`MinecraftVersionGroup.isBotSupported` 为 false），没有 bot 也就没有要提权的对象，不写文件也不打日志。
- **权限是显式开关而非默认全开**：默认提权会静默放大权限、掩盖「这个场景其实不该需要 OP」这一信息；代价是忘了开就会遇到服务端的「你没有权限」——报错来自服务端、指向明确。
- **边界**：`ops.json` 是三端通用格式，本次只保证 Paper / Folia（受测的后端平台）；运行期手工改它会被下一轮 prepare 覆盖回来（运行目录每轮重铺的既有语义）。

> 需要 **console 身份**或**结构化命令结果**时用另一条通道（FR-30/31 的 `E2E_CMD` 协议与 `execCommand`）：OP 走玩家权限路径，console 通道走服务端权限，两者互补、不能互相替代。

> 平台枚举只含后端 Paper/Folia/Spigot、代理 Velocity/Waterfall/BungeeCord，不含 Bukkit/Sponge（不列入计划，见 ADR-0013）。DSL 字段细节可能随 FR-03/04 在 `dsl/` 包内微调，但四个顶层块形态已冻结。集群（FR-10）经 scenario 块**加法新增** `backends(...)` 声明、压测（FR-11）加 `stress {}` 维度，均为加法扩展，不新增顶层块、不改既有字段语义（ADR-0008）。单场景多 bot（FR-16）经 **bot 声明加法扩展**：一个场景可声明多个 bot——具名 `bot("角色") { }`（异质，各自 `username`/`action`/`env`）与 `bot { count = N }`（同质复制 N 份），复用既有 env / 任务名、不新增顶层块；同场景声明 ≥2 个 bot 时每个须有唯一角色名，`count` 须 >0，压测场景禁用 `count`/多 bot（规模用 `botsPerServer`），违反配置期中文报错（ADR-0009）。bot 原版 OP 提权（FR-29）同属 bot 声明**加法扩展**：新增一个默认关闭的 `op` 开关，不改既有字段语义、不新增任务名（ADR-0027）。

> **持久手测 serve（FR-17，ADR-0011）经新增第 5 个顶层块** `serve("name") { backend = …; via = … }` 引入：声明「把后端（+ 可选经代理）拉起并**挂住**供真人客户端手测」。这是 DSL 由「四块」演进为「五块」的**加法、非破坏**变更（既有声明不受影响，按 SemVer minor；不改既有四块语义）。与 `scenario` 区别：serve **不跑 bot、不判 PASS/FAIL**，只起服并阻塞到手动停。`backend` 省略=默认/单后端，`via` 省略=直连（设了 `via` 则该代理须 `routesTo` 目标后端，配置期校验）。声明 `backends(...)`（与 `backend` 互斥、须配 `via`）即**集群 serve**（FR-18）：N 后端 + 代理整套挂起，真人经代理 `/server` 切服手测（复用 FR-10 集群编排）。可选 `bot { }` / `bot("角色") { }`（FR-19，多 bot 规则同 FR-16）：serve 起声明的 bot 把环境驱到某状态、**不判定**，挂住「人机混场」让真人同时连入——bot 应是**自驱** action（serve 桩空闲、不发 `E2E_READY`，勿复用等桩 ready 的场景 action）。

> 经 **Velocity 代理**走 modern forwarding（代理 `velocity.toml` + 后端 `paper-global proxies.velocity`，共享 forwarding secret，见 ADR-0010）：支持单后端经代理 / 集群 `/server` 切换 / 崩溃接管 fallback；**不支持压测钉服**（Velocity 单端口无「一端口对一后端」，`stress + via=velocity` 配置期中文报错）。Velocity 用自有版本号（env `…VELOCITY_VERSION` 缺省 `3.5.1`，即受控的最新 3.x，非后端 MC 版本）；Waterfall/BungeeCord 经代理写 `config.yml`、Velocity 写 `velocity.toml` + `forwarding.secret`。

**driver 车道（通用进程驱动，`scenario { driver { } }`，加法扩展）**：`DriverSpec` 声明消费方自带的任意可执行命令——`command`（必填）+ `args(...)` + `argsFromFile(path)`（每行一个参数，空行与 `#` 注释忽略；读在拉起时刻，供消费方构建期冻结的启动模板）+ `env(name, value)` + `workDir`（相对工程根，缺省工程根）+ `killTimeoutSeconds`（默认 15）+ `launchAfterReady`（默认 false；true 时该 driver 不在 `launch<Key>Driver` 里起，改由 verify 在后端端口就绪后体内拉起，用于 LAN Host→Join 等分阶段拓扑——编排只保证后起于端口开放，应用级就绪回执仍由 driver 脚本自重试）+ `recordEvidence`（默认 false；true 注入 `…RECORD=1` + `…RECORD_DIR`，见「录屏 / 截图证据」）。calcite 真客户端、自研压测器、外部探针都走这条车道，替代消费方自己写 Gradle 任务拉进程（A 方案）。编排像管 bot 一样管它的生命周期：

- **启动**：`launch<Key>Driver` 任务在 prepare 之后、服务端就绪门**之前**拉起（先于 verify 起服——真客户端 / 外部驱动自行重试等端口开放，与 A 方案实证的时序一致）；聚合任务 `e2e<Key>WithDriver` = launch + verify。
- **收尾（不议价）**：场景结束（PASS / FAIL / 中断）必收尾——先温和 `destroy`，`killTimeoutSeconds` 内未退升级 `destroyForcibly`；杀不净由进程监管把本次执行判不可信（即便结果文件写的是 PASS）。中途某个 driver 起失败时，已起的先收掉再抛错，不留残留。
- **「完成即退出」由 driver 自己兑现**：真客户端类驱动观测「端口由开转关」后退 0 即为完成退出（A 方案实证语义，端口语义在 driver 脚本侧，框架不解析协议）；driver 提前退出只记日志，判定权仍在结果文件。
- **产物同 bot 口径**：`driver-<key>.log` / `driver-<key>.pid`（pid 带启动时刻）落结果目录，台账登记 `driver/<key>`，跨轮残留由 `stopE2eProcesses` 按台账核对身份后收尾；输出经同一输出预算计限额。
- **契约 env**（下发给 driver，见 §3.3）：`…DRIVER_HOST` / `…DRIVER_PORT` / `…DRIVER_SCENARIO` / `…DRIVER_BACKEND_NAME` / `…DRIVER_ROLE` / `…DRIVER_RESULTS_DIR`；业务 env 经 `env(name, value)` 原样透传。
- **录屏 / 截图证据（可选降级，永不改判定）**：`driver { recordEvidence = true }` 注入 `…RECORD=1` 与 `…RECORD_DIR`（默认 `<结果目录>/recordings/`）。driver 用自己的捕获能力落证据——calcite 真客户端截图走 calcite 自身能力；JVM 侧套件（harness-core 消费方、外部 JVM 驱动）可调 `McTestkitRecorder`：`available()` 探测、`screenshot(name)` 截一帧、`start(name)`/`Recording.stop()` 录一段 mp4，服务端侧走 ffmpeg 屏幕捕获（Linux x11grab 须 DISPLAY、Windows gdigrab、macOS avfoundation）。**降级硬规则**：ffmpeg 缺失、无显示环境、未声明录制或开录失败时全部只打中文告警并返回 null——测试照常 PASS，只是没有人工验收的截图 / 视频证据，无头环境必须正确跑。
- **范围**：当前只支持**直连单后端**场景；经代理 / 集群 / 压测声明 driver 在配置期中文报错（另行扩展，不静默忽略）。`command` 空白、`killTimeoutSeconds <= 0`、多 driver 角色名重复同样配置期中文报错。
- driver 与 bot 可同时声明（bot 连真服驱动游戏内行为，driver 跑场景外进程），两者独立起名、独立收尾。

**机器人目录定位（Gradle 属性，非 DSL 块）**：消费方照抄 `template/bot` 到其项目；编排经 Gradle 属性 `mcTestkit.botDir` 定位（缺省相对**根工程**的 `e2e-bot`，入口脚本固定 `<botDir>/src/connectAndWait.js`）。目录命名不同的用 `-PmcTestkit.botDir=<目录>` 覆盖（相对路径相对根工程解析，绝对路径直接采用），保证可移植、不写死本机绝对路径。这是 FR-04 唯一新增可配项，刻意走 Gradle 属性而非新增 DSL 顶层块（保持 §3.1 冻结形态不变）。

**运行目录注入点（公开访问器，非 DSL 块）**：`mcTestkit.backendRunDirectory("<后端名>")` 返回该后端节点运行目录的 `Provider<Directory>`（`<buildDir>/mc-testkit/run-<后端名>`；该后端声明了 `runDirectory` 时返回那个持久目录）。目录命名由 `McTestkitRunDirectories` 单点定义、与任务侧路径推导同源，消费方**不要自己拼目录路径**：布局属插件内部实现，自行拼写会在布局调整后静默失配（历史事故：消费方按旧布局写配置，配置落在无人使用的目录，服务端以默认配置启动、场景静默失败）。用法：注入任务以 `dependsOn("prepareE2e<场景>")` 保证顺序，动作内 `provider.get().asFile` 取目录；不要把扩展对象本身捕获进任务动作（配置缓存不友好）。

**持久运行目录（`backend { runDirectory = "run/s1" }`，FR-33，加法扩展）**：默认每个后端在 `<buildDir>/mc-testkit/run-<后端名>` 里起服，每轮只保留 `libraries` / `cache` / `assets` / `versions`，其余清空。声明 `runDirectory`（相对工程目录，或绝对路径）后，该后端改在这个目录起服，且**不再每轮清空**：世界、插件数据、日志都留到下一轮，适合要沿用上一轮状态的手测或长测；要从头来过，删掉这个目录即可。

- 每轮仍会做：铺模板（世界目录与 `logs` 照旧不从模板拷）、重写权威配置（`eula.txt`，`server.properties` 的端口 / 离线模式等）、合并 bot 的 `ops.json`、注入本轮的待测 / 依赖插件 jar。
- 每轮会清掉的框架产物：上一轮由框架注入、记在目录里 `.mc-testkit-injected-plugins` 清单中的插件 jar（依赖升版后文件名变了也不会新旧并存；自己放进 `plugins/` 的 jar 不受影响）、`server-libraries/`、根目录的 `*.pid`。上一轮经代理留下的转发开关（`spigot.yml` 的 `settings.bungeecord`、`config/paper-global.yml` 的 `proxies.velocity.enabled`）会先复位，经代理的场景随后重新打开，直连场景因此不会被残留开关拒之门外。
- 注册期校验（中文报错）：不能是工程目录本身或其上级；不能与 `<buildDir>/mc-testkit` 重叠（那里随 `clean` 清空、代理目录每轮整删）；两个后端不能指向同一目录或互相嵌套。声明为空白在拓扑解析时即被拒。
- `mcTestkit.backendRunDirectory("<后端名>")` 与钩子里的 `HookContext.backendRunDir(...)` 都返回这个目录。持久目录不参与 `server-base` 持久运行库缓存的回写（运行库本来就留在原地）。

**依赖插件按 Maven 坐标解析（`dependencies { mavenPlugin(…) }`，加法扩展）**：`DependenciesSpec` 新增 `mavenPlugin(coordinate)`，声明一个依赖插件注入，坐标为 `group:artifact:version`。它解决的是「制品不随公开仓库分发」的场景——此前只能本机放文件 + 设环境变量，CI 里没有那个文件就跑不了；现在直接写坐标即可。

- **解析交给 Gradle 原生依赖解析**（见 ADR-0015）：框架不自己解析 POM、不做传递依赖、不管仓库与鉴权，用消费方**当前生效**的仓库即可。
- **只拉声明的那个制品**（`isTransitive = false`）：插件运行期依赖该进**服务端的库目录**而非 `plugins/`，自动投放会放错位置；消费方如需运行库仍自行管理。
- **注入位置与命名**：落后端运行目录的 `plugins/<制品名>.jar`（如 `foo-plugin-1.2.0.jar`），与 `plugin(...)` 的路径 / 环境变量来源自然共存；顺序为「被测插件 → `plugin(...)` 声明 → `mavenPlugin(…)` 坐标」，按各自声明顺序。
- **配置期校验**：必须为 `group:artifact:version` 三段，或带 classifier 的 `group:artifact:version:classifier` 四段，各段非空；拒绝动态版本与版本区间（`+` / `latest.*` / `[1.0,2.0)`），因为它们会让同一份声明在不同时刻拉到不同制品。`-SNAPSHOT` 后缀**允许**（测试框架有正当用途），但快照制品不可复现，不适用需要严格重现的回归。
- **缺失报错**：坐标在仓库里找不到时，`prepareE2e*` 抛中文错误并归因（坐标拼写 / 该坐标的仓库未在本构建声明 / 拉取凭据缺失），不会留下半铺的运行目录。
- **目标文件名冲突**：多份声明（含坐标与路径 / 环境变量混用）落到同一 `plugins/<文件名>` 时，在铺运行目录前中文报错并列出冲突声明，不再静默覆盖（§1 的启动前资源预检契约；被测插件的目标名固定为 `plugin-under-test.jar`，故依赖插件不得与它同名）。
- **消费方若用 `RepositoriesMode.PREFER_SETTINGS`**（某些消费方即是）：**项目级** repositories 会被忽略、只有 **settings 级**生效，请把仓库写在 `settings.gradle.kts` 里；框架不会替你在项目级补仓库。
- **配置缓存的边界**（ADR-0015/0016）：Gradle 原生解析无法真正推迟到任务动作内，故本实现**限定捕获范围**——坐标只被真正需要的任务捕获：起服类任务（`e2e*` / `serve*` 等）捕获依赖插件 + 全部服务端/代理坐标（故其调度时会解析全部已声明坐标）；`prepareE2e*` 只注入插件、不起服务端，只捕获依赖插件坐标；`stop<Key>Serve` / `syncE2eRuntimeCache` / `npmInstallBot` 等一概不解析坐标、不访问仓库（`npmInstallBot` 的 `npm install` 带 `--prefer-offline`：依赖就绪时不联网核对 dist-tags，仅缺包时下载）。需要坐标的任务在配置缓存下照常存储 / 重用。

v1 **不做** `pluginUnderTest` 的坐标形式（解析机制可复用，待真实需求再加）；`pluginUnderTest` / `plugin(...)` 的语义与优先级完全不变。下条的**产物来源**形式与之不冲突：产物来源声明「待测 jar 由哪个任务产出」，坐标形式要解决的是「制品从哪个仓库取」，两个维度正交（ADR-0025）。

**待测插件产物来源（`dependencies { pluginUnderTest(from = …) }`，加法扩展）**：`pluginUnderTest` 新增 `from` 形式，直接声明待测插件 jar 的**产物来源**（[ADR-0025](adr/0025-plugin-under-test-artifact-source.md)）。用于待测产物**不在本模块 `jar` 任务、也不便写成路径**的消费方——典型是用 shadow 插件产 fat jar 的项目：此前 DSL 要么写「环境变量名或路径」，要么不声明而由自测模式取本模块 `jar` 产物，这类消费方只能打补丁（`jar { enabled = false }` 关掉普通 jar + 按 `prepareE2e` 任务名匹配并 `dependsOn(shadowJar)`），接线靠字符串猜任务名，失效是静默的。

```kotlin
dependencies {
    // 产物来源：按 project.files(…) 的输入语义接受任意输入；推荐传 TaskProvider —— 只有携带任务信息的形式才能自动建立产物依赖
    pluginUnderTest(from = tasks.named<ShadowJar>("shadowJar"))
    // 也可以写 pluginUnderTest(from = tasks.named("shadowJar"))，不必引入 shadow 插件的类型
}
```

- **语义**：从该 `FileCollection` 解析出**恰好一个** jar 作为待测插件；不是恰好一个时配置期中文报错，不静默取首个（待测插件在契约里就是单个 jar，注入目标名固定 `plugin-under-test.jar`）。
- **无需 `dependsOn`**：框架自动把该来源携带的产物任务接到需要待测产物的任务上（`prepareE2e<Key>` / `e2e<Key>` 及经代理 / 集群 / 压测 / serve 各形态），消费方**不再手写任何任务依赖**，也不必再关掉 `jar`。
- **与 `pluginUnderTest = "…"` 互斥**：两种形式同时声明时**配置期中文报错**，不静默取其一（两种形式的解析时机与语义不同，静默择一会让另一处声明看似生效实则被忽略）。
- **优先级不变**：执行期 `MC_TESTKIT_E2E_PLUGIN_UNDER_TEST_JAR` 仍最高（可覆盖声明，CI / `GradleRunner` 注入用）；未声明任何形式时仍走自测模式（本模块 `jar` 产物 + 自动接线）。声明了产物来源即不再是自测模式。
- **边界**：传普通文件路径（无任务信息）时框架无法建立产物依赖，产物仍须由消费方自行保证先于任务产出；本形式只在**配置期**消费，不进入任务动作捕获图（配置缓存约束同 ADR-0015/0016/0017）。

**依赖插件产物来源（`dependencies { plugin(from = …) }`，加法扩展）**：`plugin` 新增 `from` 形式，声明依赖插件 jar 的**产物来源**（[ADR-0026](adr/0026-plugin-artifact-source-and-shared-backend-serial.md)），与上一条的 `pluginUnderTest(from = …)` 同构。用于依赖插件由**其它任务 / 独立子工程**产出的场景——典型是 E2E 桩插件作为自带 `settings.gradle.kts` 的子工程、由它自己的 `jar` 任务产出：

```kotlin
dependencies {
    pluginUnderTest(from = tasks.named("shadowJar"))
    // 桩插件：传携带任务信息的 TaskProvider，框架自动建立产物依赖
    plugin(from = tasks.named("e2eHarnessJar"))
    // 与路径形式混用：另一个依赖插件仍按路径声明
    plugin("libs/some-other-plugin.jar")
}
```

- **与路径形式并列而非互斥**：依赖插件可以有多个，各自来源形式独立，可混用（这一点与 `pluginUnderTest` 的两种形式互斥不同——那里是**同一个**待测插件的两种表达）。
- **无需 `dependsOn`**：框架自动把该来源携带的产物任务接到 `prepareE2e<Key>` 上，消费方不必再手工构建桩、也不必写任务依赖补丁。
- **优先级**：产物来源在配置期即落成具体文件路径，执行期不再查环境变量；缺失时与路径 / 坐标形式的缺项一起进统一中文报错。

**共用同一后端的场景自动串行（默认行为，无开关）**：一个后端名对应唯一的运行目录（`run-<backendName>`）与端口。若多个场景共用该后端，框架会自动在它们之间挂 `mustRunAfter` 链（[ADR-0026](adr/0026-plugin-artifact-source-and-shared-backend-serial.md)），使它们**串行执行**：

```bash
# 三个场景都跑在同一后端上——这条命令是安全的，它们会依次执行
./gradlew e2eSmoke e2eMobSpawnWithBot e2eCommandCastWithBot
```

- **为什么必要**：不加约束时，多个 `prepareE2e<Key>` 会并发往同一运行目录复制服务端运行库（`FileAlreadyExistsException`），或在对方服务端运行期间清空该目录，或同时起服务端抢同一端口。这与 `org.gradle.parallel` 开关无关——Gradle 本就会并行调度无依赖关系的任务。
- **归组方式**：显式 `backend = "…"` > 经代理（`via`）路由到的第一个后端 > 首个声明的后端。
- **不同后端不加约束**：它们有独立目录与端口，可以安全并行（时间按各自独立收敛）。
- **顺序粒度**：整段串行——后声明场景的**全部运行期任务**（`prepareE2e<Key>` / `launch<Key>Bot` / `e2e<Key>` / `e2e<Key>WithBot` / `e2e<Key>Cluster` / `e2e<Key>Stress`，声明 `via` 时还有 `e2e<Key>Via<Proxy>`）排在前一个场景的**全部运行期任务**之后。取全组合而非只牵 `prepare`：否则 `./gradlew e2eA prepareE2eB` 里 B 的 prepare 仍会在 A 的服务端运行期间清空同一运行目录。各场景形态注册的任务不同，未注册的名字自动跳过。
- **场景钩子不在串行集内**：`before<Key>Scenario` / `after<Key>Scenario` 由上述任务带出，框架不替消费方决定它们跨场景的顺序（例如共用同一个控制面进程时，串行反而是错的）。

**服务端 / 代理 jar 按 Maven 坐标解析（`backend/proxy { mavenServer(…) }`，加法扩展）**：`BackendSpec` 与 `ProxySpec` 各新增 `mavenServer(coordinate)`，声明该节点的服务端 / 代理软件 jar 来自 Maven 坐标 `group:artifact:version`（或带 classifier 的 `group:artifact:version:classifier` 四段）。用于制品不随公开仓库分发、或需要固定 / 自建构建的场景（ADR-0016）。

- **解析优先级**：`①` env `*_JAR` 覆盖（最高，且**不会求值坐标**）→ `②` `mavenServer(坐标)` → `③` 内置下载。镜像命中不改变该顺序：同时设了 `*_JAR` 仍走覆盖。
- **解析交给 Gradle 原生依赖解析**（`isTransitive = false`，只取声明的那个制品）；仓库用你**当前生效**的仓库，凭据由你自己的 Gradle 配置提供。
- **镜像缓存**：解析出的 jar 会被拷贝进 `<gradleUserHome>/caches/mc-testkit-jars/maven/<group 路径>/<artifact>/<version>/<artifact>-<version>.jar`（沿用 Maven 仓库层级，**只由坐标推导，与 `version` 字段无关**）。**注册期先查该镜像**：命中则不创建任何解析配置 → 该任务被调度时不触仓库、可离线；镜像被删时执行期以中文错误拦下（提示重跑），绝不静默用错文件。
- **`version` 字段不受影响**：`version` 仍驱动服务端配置生成与 Java 运行时选择；`mavenServer` 只决定「jar 从哪来」。框架**不校验**两者一致（本就是不同维度）。
- **配置期校验**：与 `mavenPlugin` 同规则（三段式、拒动态版本与区间、放行 `-SNAPSHOT`）。
- **CI**：`~/.gradle/caches/mc-testkit-jars/maven` 在 `e2e.yml` 里有独立 `actions/cache` 条目；同时它也被 Gradle `modules-2` 与父目录条目覆盖，命中任一路径即可复用。

### 3.2 生成的任务（命名约定已冻结）

`<Key>` = 场景名折成的 PascalCase 中缀（`buy-success` / `buySuccess` → `BuySuccess`）；`<Proxy>` = 代理名同折。

| 任务名 | 用途 |
|---|---|
| `prepareE2e<Key>` | 准备某场景运行目录（注入插件、写配置） |
| `e2e<Key>` | 跑某场景（直连后端），读结果判 PASS/FAIL |
| `e2e<Key>Via<Proxy>` | 经对应代理跑某场景 |
| `launch<Key>Bot` | 启动该场景的 mineflayer 机器人 |
| `e2e<Key>WithBot` | 一键「启动机器人 + 验证」 |
| `launch<Key>Driver` | 启动该场景的进程驱动（driver 车道：`scenario { driver { } }` 声明时注册；声明多 driver 时起多个进程） |
| `e2e<Key>WithDriver` | 一键「启动进程驱动 + 验证」（driver 车道） |
| `npmInstallE2eBot` | 安装机器人 mineflayer 依赖（固定名） |
| `syncE2eRuntimeCache` | 自动收尾时把本版本准备过的默认后端运行库回写为共享对象和项目清单，单独调用时保留运行副本 |
| `e2eRuntimeCacheInfo` | 显示共享库的对象数、字节数、基础种子索引数以及本项目的清单引用和缺失数 |
| `previewE2eRetention` | 只读盘点与回收预览，见[保留策略](OPERATIONS.md#retention) |
| `pruneE2eRetention` | 按显式策略清理无引用对象、过期清单与历史资料，保护运行现场 |
| `pruneE2eRuntimeCache` | 按 `-PmcTestkit.cacheMaxAgeDays=N` 或 `-PmcTestkit.cacheMaxMiB=N` 回收共享对象，至少指定一个非负整数 |
| `purgeE2eRuntimeCache` | 清除本子项目所有版本的运行库清单。保留共享对象、旧版目录和其它项目清单。详见[缓存管理](OPERATIONS.md#runtime-cache) |
| `stopE2eProcesses` | 收掉之前的构建留下的全部后端、代理、机器人与钩子进程（固定名，不论声明了哪些拓扑都注册，只有直连场景的工程靠它收尾）：只认进程台账与 `output-run.state` 里身份核对得上的进程，连同子孙进程一起收；不按 pid 文件停（之前的构建留下的 pid 文件可能已指向复用了该 pid 的无关进程），本次构建仍在监管的进程留给监管，不接手结果目录（见 §3.7）。同一条命令里的场景、钩子与 serve 任务都排在它之后：`./gradlew stopE2eProcesses e2e<Key>` 先收尾再开跑。直连场景端口被占、结果目录拒绝接手时的报错都指向它 |
| `stopProxy<Proxy>` | 停止某代理（按 pid 文件与进程台账收尾）；由 `e2e<Key>Via<Proxy>` 经 `finalizedBy` 触发，亦可单独调用 |
| `e2e<Key>Cluster` | 集群跑某场景：N 后端全后台 + 代理（单 listener + N 具名 server）+ bot 经代理 `/server` 切换，读结果判 PASS/FAIL（FR-10） |
| `stop<Key>Cluster` | 停止某集群场景的全部后端、代理与机器人（本次构建起的 bot 交给进程监管停，服务端与代理按 pid 文件收，之前的构建留下的按进程台账核对身份后收，见 §3.7）；由 `e2e<Key>Cluster` 经 `finalizedBy` 触发，亦可单独调用 |
| `e2e<Key>Stress` | 压测跑某场景：N 服 × M bot 钉服持续施压（代理 N-listener 钉服或直连）+ 各服结果聚合判 PASS/FAIL（FR-11） |
| `stop<Key>Stress` | 停止某压测场景的全部后端、代理与机器人（收尾方式同 `stop<Key>Cluster`）；由 `e2e<Key>Stress` 经 `finalizedBy` 触发，亦可单独调用 |
| `serve<Key>` | 持久起服挂住供真人手测（FR-17，ADR-0011）：起后端（声明 `via` 则先起代理）、注入插件、桩空闲不判定，**前台阻塞**到手动停（Ctrl+C / `stop<Key>Serve`）。挂住期间**终端输入即服务端控制台命令**：直连转发到后端、集群 serve 转发到代理（见下条）。声明 `backends(...)` 即集群 serve（N 后端 + 代理整套挂起、`/server` 切服，FR-18）；可选 `bot { }` 起 bot 人机混场（FR-19）。`<Key>` = serve 名折 PascalCase |
| `stop<Key>Serve` | 停止某 serve 的全部后端 + 代理 + 机器人（收尾方式同 `stop<Key>Cluster`）；供「另一终端停」或「Ctrl+C 没清干净」时兜底。**注意**：在 `serve<Key>` 所在终端直接敲 `stop` 即可停后端（见控制台命令），本任务用于另一终端兜底 |
| `e2eMatrix<Key>` | 版本矩阵串行聚合：dependsOn 矩阵全部场景任务 + mustRunAfter 链（versionMatrix） |
| `e2eMatrix<Key>SmokeOnly` | 版本矩阵仅 smoke 子集串行聚合 |

> 集群任务（`e2e<Key>Cluster` / `stop<Key>Cluster`）由场景声明 `backends(...)`、压测任务（`e2e<Key>Stress` / `stop<Key>Stress`）由场景声明 `stress {}` 触发（FR-10/11，ADR-0008）。任务名一旦发布即视为契约，保持稳定。
> **单场景多 bot 不新增任务名**（FR-16，ADR-0009）：场景声明多个 bot 时，既有 `launch<Key>Bot` / `e2e<Key>` / `e2e<Key>WithBot` / `e2e<Key>Cluster` **起多个 bot 进程**（per-bot 唯一 `BOT_USERNAME` / 各自 `BOT_ACTION` / 同质复制下发 `BOT_INDEX`），并随场景结束按 pid 全部收尾（集群多 bot pid 收尾并入 `stop<Key>Cluster`）。
> `<Key>` 缺省后端：场景未写 `backend =` 时取首个声明的后端（单后端无需显式指定）。一个声明了 `via` 的场景同时生成直连 `e2e<Key>` 与经代理 `e2e<Key>Via<Proxy>` 两个任务。
>
> **Gradle 双缓存兼容**：消费方可同时启用 `--configuration-cache` 与 `--build-cache`。任务动作捕获图不含 `Project`（配置缓存可存储 / 复用）；全部本插件任务为副作用生命周期任务，注册时声明永不 UP-TO-DATE，类型非 `@CacheableTask`，开启构建缓存时仍真实执行（不得 `FROM-CACHE` 假跳过）。此处「构建缓存」与 FR-02 的 jar 下载缓存（`JarCache` / 持久运行库）无关。

#### 3.2.1 serve 的服务端控制台命令（FR-17）

`serve<Key>` 挂住期间，**在该终端输入的内容会作为服务端 / 代理的控制台命令逐行下发**（回车即发）：

| serve 形态 | 命令投递目标 | 典型命令 |
|---|---|---|
| 直连单后端 | 后端进程的控制台 | `stop`（停服）、`say <文本>`、`op <玩家>`、`whitelist add <玩家>` |
| 经代理单后端 / 集群 serve | **代理**进程的控制台（serve 阻塞在代理上，真人的入口也是代理） | `end`（停代理）、`glist`、`send <玩家> <服>`；切服在游戏内用 `/server` |

要点：

- **只 `serve<Key>` 接线**：`e2e*` 等自动化任务**不接收**终端输入——自动化跑的结果不应因人工输入而变（保持确定性与可复现）。
- **命令即服务端控制台语义**：写的是服务端自己认的命令（Bukkit/Paper 与各家代理的控制台命令），框架不解析、不拦截、不代答。
- **结束路径安静**：无终端（CI、`< /dev/null`、重定向）时读到 EOF 即停止转发；目标进程退出后不再投递；均不报错、不刷屏。仅当目标仍存活却写不进去时才中文告警。
- 收尾仍以「进程退出」为准（`stop` / `end` 发完生效后任务自然返回），`Ctrl+C` 与 `stop<Key>Serve` 仍是兜底路径。
- 用公开 API 自行编排时，`ServerLauncher.launch` 返回的 `Process` 同样保持 stdin 可写（见 §5），可自行向控制台注入命令。

**Tab 补全与 ↑/↓ 历史（2026-09-27 增补，[ADR-0021](adr/0021-serve-console-line-completion.md)）**：

- **Tab 补全**：候选 = 服务端命令表 + 本控制台历史。
  - 唯一命中 → 补全并把补全结果下发（等价 shell 里「Tab 补全 + 回车」）；
  - 多候选 → **只列候选、不下发**（提示写明"该行未下发"），用户补全后重发；
  - 无候选 → Tab 位于行尾时照常下发你敲的内容（等价 shell 里「Tab 没补到 + 回车」）；Tab 之后还有内容则**不猜也不下发**（不丢已敲的字）。
- **服务端命令表**：serve 就绪后自动往控制台发一条 `help` 取全表（含原版 / Bukkit / 插件命令与别名），其输出**不回放到控制台**（只写运行目录日志，故不刷屏），只用于补全候选。**平台差异**：Paper / Spigot / Folia 的控制台有 `help`；**BungeeCord / Velocity 没有**（实测 26.1 / 3.4.0 回 `Command not found` / `此命令不存在。`），此时候选只用历史命令，就绪日志会如实说明「未取到服务端命令表」。
- **参数位置的候选**：已敲到参数（含空格）时，候选是**你自己用过的整行**——参数补全（玩家名 / 世界名等）依赖服务端自己的命令树，而管道 stdin 下服务端没有终端、它的补全接口不可用，故不提供（理由与备选见 ADR-0021）。
- **↑/↓ 历史**：调出并下发（本终端无法把历史塞回编辑缓冲，故取 shell 语义「↑ + 回车 = 重跑上一条」，并打印调出的条目）；连按 `↑` 更早、`↓` 更晚。历史跨轮次保存在 `<结果目录>/serve-console-history-<serve>.txt`（可安全删除，删掉只失去历史）。
- **本终端做不到**：左右键 / Home / End / Delete 的行内编辑与光标移动（Gradle 控制台按行转发、不做行内编辑）。这些键会作为转义字节落进整行，框架**不下发**并中文说明——避免把转义字节当命令发给服务端报未知命令。改已敲的内容请用退格，或 `Ctrl+U` 清行后重输。

#### 3.2.2 serve 的附加控制台（原版控制台体验，FR-25）

`serve("dev") { attachConsole = true }` 后，`serve<Key>` 把目标进程放进**伪终端（PTY）**启动，并在就绪时打印一条**可直接粘贴**的命令（路径由框架按自身构件推导，消费方不必自己拼）：

```
[mc-testkit] 附加控制台（原版体验）：在**另一个终端**运行下面这条命令，即可把该终端接到服务端自己的控制台上
[mc-testkit] java -cp "<插件 jar>:<kotlin-stdlib jar>" top.wcpe.mc.testkit.console.ServeConsoleAttach --host 127.0.0.1 --port <端口> --token <令牌>
```

在另一个终端运行它之后，**那个终端就是服务端自己的控制台**：

| 能力 | 由谁提供 |
|---|---|
| Tab 补全（命令名 + **参数**，如 `whitelist add <Tab>`） | 服务端 JLine（命令树来自服务端自己） |
| ↑↓ 历史、←→ 行编辑、Home/End、颜色 | 服务端 JLine |
| Ctrl+C 停服 | 服务端（与原版一致） |
| `Ctrl+]` 断开附加 | 客户端（只断开附加，服务端继续运行；退出时恢复终端设置） |

要点：

- **默认关闭**：不声明 `attachConsole` 时，行为与本功能引入前完全一致（管道 stdin + 框架侧行级补全 + 纯文本日志）。
- **平台**：PTY 由 pty4j 统一提供——Windows 优先 ConPTY、必要时 WinPty fallback，Linux/macOS 使用 Unix PTY；pty4j 与 JLine（含按 JLine 运行期约定注册的原生 provider 与原生库） 原生后端加载失败时不阻断 serve，中文说明并退回默认形态（行级补全仍可用）。
- **日志语义（仅开启时）**：运行目录 `<key>.log` 记的是服务端的**终端流**（含 JLine 转义与提示符重绘，已去 ANSI 与 `\r`）——这是「服务端真的拿到终端」的必然结果；Gradle 控制台视图会再去掉提示符残留，保持可读。
- **端点安全与收敛**：只绑 `127.0.0.1`，随机端口 + 随机令牌；同一时刻只服务**一个** attach 会话（两个终端抢同一个 pty 只会互相踩）。attach 时会把 pty 尺寸同步为该终端的真实尺寸（best-effort；之后改窗口大小需重新 attach）。
- **原终端仍可用**：attach 期间，原来那个 Gradle 终端的行级补全 / 历史 / 命令透传照样有效（两处同时输入会交错，通常只用一处）。
- **收尾不变**：Ctrl+C / `stop<Key>Serve` / JVM shutdown hook 三路都收尾目标进程（PTY 模式下先收尾其后代），端口不漏、无残留。
- **集群 serve 同样支持**：attach 的目标是**代理**（集群 serve 的命令落点与真人入口都是代理）。

### 3.3 环境变量约定（前缀已冻结：`MC_TESTKIT_E2E_`）

用于覆盖默认值、提供 jar / 模板路径、调节规模与超时（须可移植、不写死本机绝对路径）。前缀固定 `MC_TESTKIT_E2E_`（ADR-0006，本期不做 DSL 可配）。已冻结的核心名（**全集随 FR-02/04/06 补全，前缀与风格不变**）：

- 服务端/模板：`…MINECRAFT_VERSION`、`…SERVER_TEMPLATE_DIR`、`…PLUGIN_UNDER_TEST_JAR`、`…PAPER_JAR`/`…FOLIA_JAR`/`…SPIGOT_JAR`（后端 jar 覆盖，离线/CI 逃生口）。其中旧全局 `…SERVER_TEMPLATE_DIR` 的相对值按 JVM / Gradle 当前工作目录解析；新增节点 `templateDirectory(envOrPath)` 的相对值才按应用项目 `Project.projectDir` 解析。
- 桩↔编排交接（编排起后端时下发，桩据此判定）：`…SCENARIO`（本次场景 id = **DSL 场景名原样下发**，桩据此选场景；故 DSL 场景名须与桩 `ScenarioName` id、机器人 `action` 用**同一个 kebab-case id**、三处一致，否则桩无法匹配场景而判失败）、`…RESULT_FILE`（结果文件**绝对路径** = verify 读取处，桩写到这里二者对齐）、`…CMD_TOKEN`（console 命令通道令牌，每构建随机生成；桩未配置时通道 fail-closed，见 §3.4.1）、`…CMD_SENDERS`（命令通道许可发送者名单，逗号分隔的 bot 用户名）、`…BACKEND_NAME`（**本后端的声明名**，编排起**每个**后端时下发，与 `…CLUSTER_BACKENDS` 同源、有序对应；集群/压测下各服各不相同，消费方据此 per-backend 派生身份——典型用法是拼不同 `server-id` 后缀。编排只「告诉每个后端它是谁」，不规定怎么用，见 FR-12）。
- **持久手测保留场景 id**（FR-17，ADR-0011）：serve 起后端时经 `…SCENARIO` 下发保留 id `__mc_testkit_serve__`（契约常量 `McTestkitContract.SERVE_SCENARIO_ID`），告诉桩**空闲**（不驱动 / 不判定 / 不关服）；`template/harness` 据此空闲（未同步新模板的老桩遇此未知 id 在 `onEnable` 抛错被禁用、服务端照常挂起，对任何桩都安全）。serve **不下发** `…RESULT_FILE`（不判定）。此 id 用双下划线前后缀与消费方 kebab-case 业务场景名划清边界。
- 代理（jar/版本/端口）：`…WATERFALL_JAR`/`…WATERFALL_VERSION`、`…VELOCITY_JAR`/`…VELOCITY_VERSION`、`…BUNGEECORD_JAR`/`…BUNGEECORD_VERSION`、`…PROXY_PORT`、`…PROXY_BASE_PORT`。
- 节点 Java（FR-22）：`MC_TESTKIT_JAVA_HOME_<主版本>`，如 `MC_TESTKIT_JAVA_HOME_25`。显式声明的 proxy `javaVersion` 缺失时启动前中文失败；backend 继续沿用 MC 版本段选择并可通过 `jvmArg`/`javaAgent` 注入诊断参数。
- 机器人：`…BOT_ACTION`（场景 action / 场景 id，机器人内核据此分发）、`…BOT_HOST`/`…BOT_PORT`/`…BOT_USERNAME`/`…BOT_AUTH`/`…BOT_VERSION`、`…BOT_CONNECT_TIMEOUT_MS`/`…BOT_RETRY_DELAY_MS`/`…BOT_READY_TIMEOUT_MS`、`…BOT_RECONNECT_DELAY_MS`（断线重连延迟毫秒数——「end 事件 → 发起重连」的间隔，崩溃接管缺省 3000，合法区间为整数毫秒 `[0, 2147483647]`（Node 定时器上限），越界 / 非数值 / 非整串整数（如 `30s`）回落缺省；编排**不下发**缺省，内核自带兜底，消费方经 `bot { env(...) }` 或 shell env 覆盖；「玩家 quit → 离场 N 秒 → 同身份重进」类会话状态机验收按场景调大，场景内还可用 `reconnectOnDisconnect({ delayMs })` 逐次覆盖、仅下一次重连生效。**语义边界：该值只保证内核侧的客户端重连等待**——自客户端 `end` 事件起计、到发起下一次连接为止；服务端（尤其经代理时）判该玩家离线可能晚于客户端 `end`，故「服务端实际离场时长」**不由本值保证**，须由桩侧按 `PlayerQuitEvent` → 重进的精确计时判定（模板 `quit-reconnect` 样例即此口径）、`…BOT_RECEIPT_FILE`（机器人**就绪回执文件**的绝对路径，位于结果目录 `bot-<key>.receipt.jsonl`；机器人就绪/超时状态落此文件，供编排判机器人是否入服，属框架 ↔ 机器人契约，消费方一般不需改动）。
- 集群（FR-10）：`…CLUSTER_BACKENDS`（集群场景的**有序后端名**，逗号分隔；编排起 bot 时下发，bot 据此经代理 `/server <name>` 逐个切换到后续后端）。
- driver 车道：`…DRIVER_HOST`/`…DRIVER_PORT`（连接目标，经代理时为代理地址）、`…DRIVER_SCENARIO`（本次场景 id，与桩 / bot 同源）、`…DRIVER_BACKEND_NAME`（所连后端声明名）、`…DRIVER_ROLE`（`driver("<角色>")` 的角色名，匿名 driver 为空串）、`…DRIVER_RESULTS_DIR`（结果目录绝对路径——driver 要落证据文件就写这里，随场景归档）；`driver { env(name, value) }` 声明的业务 env 原样透传（契约项在先，业务项可覆盖同名片段）。`driver { recordEvidence = true }` 额外注入 `…RECORD=1` 与 `…RECORD_DIR`（视觉证据输出目录，默认 `<结果目录>/recordings/`；见 §3.2 driver 车道「录屏 / 截图证据」）。
- 压测（FR-11）：`…STRESS_DURATION_SECONDS`（施压秒数，编排→bot 与桩）、`…BOT_INDEX`（每 bot 进程序号；FR-16 同质批量复制亦复用）、`…STRESS_RANDOM_SEED`（共享随机种子；bot 用 `seed xor botIndex` 播种 RNG 使各 bot 可复现且互异）。规模（服数 / 每服 bot 数）由 DSL `backends(...)` + `stress { botsPerServer }` 表达，不走 env。经代理时机器人协议版本仍由编排固定为后端版本（环境契约，FR-05）。
- 单场景多 bot（FR-16）：**不新增 env**，复用 `…BOT_USERNAME`（多进程时编排强制下发**唯一**名，盖过消费方单值 override）、`…BOT_ACTION`（各 bot 各自的分发动作）、`…BOT_INDEX`（同质 `count = N` 复制时下发 1..N，桩据此按 index 聚合）；集群下每个 bot 仍各自收到 `…CLUSTER_BACKENDS` 以经代理 `/server` 切换。规模（份数 / 角色）由 DSL `bot { count }` + 多个 `bot("角色")` 表达，不走 env（ADR-0009）。
- 机器人协议版本（`…BOT_VERSION`）经代理时由编排自动固定为后端版本（环境契约，FR-05）。
- 输出预算（FR-34）：`…BOT_LOG_LIMIT_BYTES` / `…BOT_LOG_RUN_LIMIT_BYTES`（单个日志文件 / 整个构建的字节上限，由插件自身读取，不属于编排与 bot / 桩之间的契约；对应的系统属性优先，见 §3.7）。
- 代理下载版本缺省取**后端版本**（与 `…BOT_VERSION` 同源）；Waterfall 在 PaperMC 仅按 major.minor 发布，故其缺省与 `…WATERFALL_VERSION` 覆盖均解析为 major.minor（后端 `1.20.1` → Waterfall `1.20`），传完整补丁号版本会 404。

发布由 CI 完成（打 `vX.Y.Z` tag 触发 `release.yml`，见 `docs/CONTRIBUTING.md` §8 / `docs/OPERATIONS.md` §1.2）；发布凭据仅存 GitHub 仓库的 `release` environment secrets，不入库。本地仅在需要手工试验 `./gradlew publish` 时才提供同名的 `WCPE_MAVEN_USERNAME` / `WCPE_MAVEN_PASSWORD`（Gradle 属性或环境变量）。

### 3.4 机器人↔桩控制协议（已冻结）

机器人与桩之间通过聊天/插件消息通道约定消息，载荷走 `:` 后缀：

- `E2E_READY:<scenario>`：桩通知机器人「已装备就绪，可开始驱动」。
- `E2E_STRESS_RESULT:ok=<n>,err=<n>,…`：压测机器人向桩上报汇总。
- `E2E_DISCONNECT_NOW:<…>`：触发机器人在购买中主动断线（中断恢复场景）。
- `E2E_UI_TOKEN:<uuid>`：经插件消息 UI 通道驱动时下发的会话 token。
- `E2E_ASSERT:<name>`：机器人触发一条**服务端断言**（桩据结果自行写 PASS/FAIL 并关服）。
- `E2E_ASSERT_DONE:<name>:<outcome>`：桩回报断言已执行完毕（仅回执用，不替代结果文件）。
- `E2E_PROBE_RESULT:<name>:<text>`：桩回报一条**取证**的只读结果——**不写结果文件、不关服**，判定权留在机器人/编排侧。
- `E2E_CMD:<token>:<id>:<command>` / `E2E_CMD_DONE:<id>:<PASS|FAIL>:<output>`：console 命令通道（FR-30，见 §3.4.1；v2 带鉴权令牌）。

以上 8 条为冻结的框架核心协议。接管示例的 `KIT_READY:hub`、`KIT_READY:game` 和 `KIT_CHECKED:game` 仅在模板内部使用。原有的聊天标记 `E2E_TRIGGER_CRASH` 与 `E2E_CLUSTER_ARRIVED` 已停用。业务判定由消费方桩按真实状态实现。

#### 3.4.1 console 命令通道（`E2E_CMD`，FR-30，[ADR-0027](adr/0027-bot-command-channels.md)）

机器人让**服务端以 console 身份**执行一条命令的双向消息，走 Minecraft 自定义 payload（插件消息）而**不走聊天**。

| 方向 | 消息 | 说明 |
|---|---|---|
| bot → 桩 | `E2E_CMD:<token>:<id>:<command>` | 请求以 console 身份执行 `<command>`；`<token>` 为通道鉴权令牌（见下「鉴权」），`<id>` 由机器人生成，用于配对 |
| 桩 → bot | `E2E_CMD_DONE:<id>:<PASS\|FAIL>:<output>` | 执行结果；`<output>` 为单行化的结果说明 / 失败原因 |

**为什么不用聊天**（三条都是通道本身的属性，没有实现技巧能绕过）：聊天有 256 字符硬上限，长命令（带 NBT 的 `/give`、长 `/execute` 链）会被**静默截断**；控制流量会污染其他玩家的聊天记录；测试控制流不该出现在任何玩家屏幕上。

**鉴权（v2，fail-closed）**：这条通道的命令以 console 身份执行（等价控制台全权），任何能入服的玩家都可发插件消息，因此必须上锁。双闸：①**通道令牌**——编排每构建用 SecureRandom 生成令牌，经 `MC_TESTKIT_E2E_CMD_TOKEN` 同时下发给后端桩与 bot 进程 env；请求令牌不符（或桩侧未配置令牌、或旧版 `E2E_CMD:<id>:<command>` 帧）一律拒绝，不执行；②**发送者名单**——`MC_TESTKIT_E2E_CMD_SENDERS`（逗号分隔，编排下发本轮 bot 用户名）不在名单内的发送者同样拒绝；名单为空串时按「无 bot 场景」拒绝一切请求。拒绝时若有可解析 id 会以 `E2E_CMD_DONE:<id>:FAIL` 回执让发送方早死；令牌**不进日志、不回执**。

**通道名**：`mc-testkit:cmd`。1.13+ 要求 `namespace:path` 形式的 `Identifier`，1.12 及更早是裸字符串（旧版上限 20 字符）——该名对两段格式都合法，故**同一常量覆盖全部支持版本**。桩基类 `McTestkitHarnessPlugin` 在 `onEnable` 自动注册入站 + 出站通道，消费方**无需任何接线**；覆盖 `onDisable()` 时须调用 `super.onDisable()`（否则重载后同一通道堆积多个注册，一条命令被执行多次）。

**解析规则（必须按此实现）**：请求在**前两个**冒号处切出 `<token>` 与 `<id>`，其余全部是 `<command>`；回执**最多切 4 段**——第 1 段前缀、第 2 段 `<id>`、第 3 段判定、第 4 段 `<output>` 全文。`<output>` 是最后一段，**可以含冒号**（如 `已给予 minecraft:stone x1`），按无上限切分会把它截断成 `stone x1`——这是静默失真。`<output>` 中的换行 / 回车由桩侧压成空格（一条回执不该在日志里断成几行）。

**执行语义与线程**：桩收到请求后**投主线程**执行 `server.dispatchCommand(server.getConsoleSender(), command)`（命令会读写世界对象，Folia 上跨线程直接抛线程检查异常、Paper 的 `AsyncCatcher` 也会拦），回执也在主线程发。`<PASS>` 只表示「命令被服务端接受并执行」（`dispatchCommand` 返回 `true`），**不表示**「世界状态已符合预期」——后者是服务端断言要回答的问题。

**`<output>` 是真实业务输出（Paper 1.16+）**：桩优先用 Paper 的 `Server#createCommandSender(Consumer<Component>)` 取一个能回传输出的 sender——它返回 `FeedbackForwardingSender`，命令写的每一行都会转给给定消费者，因此 `<output>` 就是命令真的打印了什么。`VanillaCommandWrapper.getListener` 对该类型有专门分支（走 `asVanilla()`），命令照常执行（已由反编译 1.20.1 服务端确认）。实测输出形如 `There are 1 of a max of 20 players online: CmdBot`、`Set the time to 1000`。

**旧服务端降级**：该 API 自 Paper 1.16 起提供；纯 Spigot / 更早的 Paper 上不存在，此时回退到真实 console 发送者，`<output>` 退化为**执行结果说明**（命令未被接受的原因 / 抛出的异常类型与消息），业务输出只留在服务端控制台日志。回退是降级而非失败：命令照常执行。桩用反射调用它，避免在缺该方法的服务端上抛 `NoSuchMethodError` 把降级变成崩溃。

**机器人侧**：`@wcpe/mc-testkit-bot/lib/commands` 提供通信原语 `sendCommandPayload(bot, id, command)`（令牌默认读 `MC_TESTKIT_E2E_CMD_TOKEN`，也可显式传第 4 参） / `waitForCommandResult(bot, id, timeoutMs)`。它在首次发送前调用 mineflayer 的 `registerChannel(name, parser, custom=true)` 声明通道——**这一步不能省**：服务端把回执发给某个玩家前会检查该玩家是否声明过接收这个通道（已核对 Paper 1.20.1 / 1.20.4 的 `CraftPlayer.sendPluginMessage`；旧版服务端未逐一核对，但声明通道是协议标准动作，对旧版同样必需），未声明则**静默丢弃**，机器人侧只会看到超时。「发命令 → 拿到结构化结果」的高层封装见 §3.4.2，本层不做、也不替调用方重试。

Kotlin 原生路径支持 `execCommand("list", expectedOutput = "DemoBot")` 在内存中匹配输出。无法捕获输出时必须直接核验服务端状态。控制端按连接及请求号校验，拒绝、失效和超时会中止批量执行，日志只显示请求号与输出长度。Kotlin 原生路径使用 `execCommand` / `execCommands`，不把令牌放入场景声明。客户端回执只用于推进步骤和报告诊断，PASS/FAIL 必须由服务端 Harness 根据实际世界状态、玩家权限和真实离场写出。

**版本**：需要桩升级 `harness-core` 才有这条能力（旧桩照常工作，只是没有它）。通道对 1.8–1.21 的协议线形态一致（包名 `custom_payload`、字段 `channel` + `data`），无需按版本分支。

#### 3.4.2 机器人命令执行 API（`execCommand` / `execCommands`，FR-31）

§3.4.1 那对通信原语要求调用方自己拼前缀、生成 id、处理超时、解析回执——这些事每个消费方都会各自写错一遍。`@wcpe/mc-testkit-bot/lib/exec` 把它们包成一行调用（ADR-0027 里写的是从 `lib/commands` 取，两个路径都能用、是同一份实现；新代码建议用 `lib/exec`——通信原语所在的 `lib/commands` 职责更窄）：

```js
const { execCommand, execCommands } = require('@wcpe/mc-testkit-bot/lib/exec')

// 一条命令
const result = await execCommand(bot, 'time set day')
if (!result.ok) {
  log(`命令执行失败: ${result.output}`)
  return
}
log(`命令执行成功: ${result.output}`)

// 多条命令：顺序执行，任一条失败即停并返回那一条
const batch = await execCommands(bot, [
  { command: 'gamerule doDaylightCycle false', label: '关昼夜循环' },
  { command: 'time set day', label: '设为白天' }
])
if (!batch.ok) throw new Error(batch.output)
```

| 函数 | 返回 |
|---|---|
| `execCommand(bot, command, options?)` | `Promise<{ ok: boolean, output: string }>` |
| `execCommands(bot, commands, options?)` | `Promise<{ ok: boolean, output: string, results: Array<{ command, label, ok, output }> }>` |

- `options.timeoutMs`：单条命令的回执等待上限，默认 `10000`（每条命令各自计一次）。缺省或非法值（`NaN` / 负数）回落默认值，不会变成「立即超时」。
- `commands` 元素可以是字符串，也可以是 `{ command, label }`——带 `label` 时失败说明能说清「第几步是哪件事」失败了。
- **顺序而非并发**：命令之间常有因果（先设游戏模式再发物品、先 `setblock` 再 `execute if block`），并发发出后服务端按什么顺序执行不由调用方决定，场景会随机失败。

**`output` 是命令的真实业务输出（Paper 1.16+）**，见 §3.4.1 的「`<output>` 是真实业务输出」：

- `ok: true` 表示「命令被服务端接受并执行」，`output` 里是命令实际打印的内容（如 `Set the time to 1000`）。它**仍不表示**「世界状态已符合预期」——那要由服务端断言或桩在命令后自行检查世界状态来回答。
- 旧服务端（纯 Spigot / Paper < 1.16）上 `output` 退化为执行结果说明，业务输出只留在服务端控制台日志。
- 失败时 `output` 是具体原因：命令未被接受（含常见原因）、或命令执行体抛出的异常类型与消息。

**不 reject**：所有失败都体现在 `ok: false` 与 `output` 里，`await` 之后直接判 `ok` 即可，不必写 `try/catch`。刻意不 reject 的理由是——这些都不是「异常」，而是场景要写进日志、并据此判失败的**正常结果**；做成 reject 会逼每个调用方各写一遍 `try/catch`，漏掉的那条要等到场景超时才暴露。

**必被拦下的失败路径**（都返回 `ok: false`，且**不会发包**）：

| 情形 | `output` 说明 |
|---|---|
| 命令为空字符串 / 全空白 / 非字符串（`null`、数字等） | 直接判失败，不发包，并说明收到的类型 |
| `bot` 未暴露 `bot._client` | 拿到的不是 mineflayer bot |
| `bot._client.ended === true`（未连上或已断开），或 socket 已 `destroyed` | 命令无法送达；**提前拦下**，不让调用方干等一个注定不来的回执 |
| 发包时连接刚断（上面预检之后的窗口） | 如实返回发包失败的原因 |

已发出但等不到回执时（**这是超时路径**）：返回 `ok: false`，`output` 带**命令原文 + 超时毫秒 + 最可能的原因**——桩未装载该通道（消费方桩的 `harness-core` 版本过旧）、通道未注册，或命令卡在主线程未返回。注意「桩没装这条通道」与「命令没执行」在机器人侧**看起来完全一样**（都是超时），所以失败说明里点明这一点，避免往错的方向排查。

**请求 id**：由 API 内部生成（时间戳 base36 + 单调递增序号，不含冒号——它是协议的第一个字段）。同一 bot 上并发调用 `execCommand` 时 id 保证互不相同，因此并发命令的回执不会串台；调用方不必也不能指定 id。

**与 `bot { op = true }`（ADR-0027 第一部分）的分工**：本 API 走**服务端权限**，bot 本身不需要 OP；`bot.chat('/cmd')` 走**玩家权限检查路径**，需要 `op = true` 才有权限，但也正因为如此才会真的过一遍被测插件挂在 `PlayerCommandPreprocessEvent` 上的逻辑与权限节点校验。要验「玩家做这件事时被测插件怎么反应」，用 `bot.chat` + `op = true`；要验「服务端直接改世界 / 执行 console-only 命令之后系统变成什么样」，用 `execCommand`。两条通道互补，理由见 ADR-0027。

**示范**：`template/bot/src/scenarios/execCommandDemo.js`（在 `connectAndWait.js` 里登记为 action `exec-command-demo`）。

### 3.5 场景生命周期钩子（FR-24，ADR-0020）

被测系统依赖**外部控制面**时（被测插件内的 agent 需连上一个独立进程，由它下发配置 / 审批身份），
框架的既有接缝不够用：就绪门只有「TCP 可连」与「结果文件」两种，且消费方无法挂载自己的收尾。
`scenario` 提供三个时序点的钩子来插入这类动作：

```kotlin
scenario("full") {
    backends("paper1", "paper2"); via = "wf"
    // ① 服务端启动前：起外部控制面并等它就绪（否则服务端内 agent 注册失败）
    beforeScenario(
        ExecHook(
            command = listOf("/opt/beacon/beacon"),
            env = mapOf("BEACON_DB_DRIVER" to "sqlite"),
            readyPort = 8848,
            readyLogPattern = "控制面启动中",
        ),
    )
    // ② 全部节点就绪后、bot 启动前：依赖服务端的初始化（审批身份 / 造数 / 下发配置）
    readyScenario(
        HookChain(
            listOf(
                HttpHook("POST", "http://127.0.0.1:8848/admin/v1/auth/login", body = """{"username":"admin"}"""),
                SleepHook(3_000, "等 agent 注册"),
            ),
        ),
    )
    // ③ 场景结束后：收尾（正常 / 失败 / 中断三路径都执行）
    afterScenario(StopPidHook("hook-full.pid"))
    bot { username = "Admin"; action = "full" }
}
```

**三个时序点**：

| 钩子 | 时刻 | 用途 |
|---|---|---|
| `beforeScenario` | 运行目录就绪后、**服务端启动前** | 起外部依赖、等它就绪 |
| `readyScenario` | **全部节点端口就绪后**、bot 启动前 | 依赖服务端的初始化 |
| `afterScenario` | 场景判定之后 | 按 pid 收尾、清理（本次构建已判失败时照样执行，起的收尾进程照样启动） |

> **为什么不是单个 beforeScenario**：外部控制面天然有「起进程 → 服务端注册 → 审批」三段时序。
> 压缩成一段会导致要么审批在服务端起来前做（失败），要么控制面在服务端起来后才起（注册失败且拖慢）。

**失败语义刻意不对称**：前置钩子（`beforeScenario` / `readyScenario`）失败即**抛出**，场景判失败——
初始化没成功时后续跑下去只会得到误导性结果；收尾钩子（`afterScenario`）失败**只记 warn 并继续**，
不阻断其余清理、不掩盖场景本身的判定失败。

**收尾保障**：`afterScenario` 在各场景任务体内的 `finally` 段执行（进程收尾之后），正常 / 失败 / 中断三路径都执行——
且与 `beforeScenario` **按入口配对**：一次入口执行起几次外部依赖，收尾就执行几次。
（早期形态挂 `finalizedBy`：Gradle 任务一次构建只执行一次，同一场景直连 + 经代理双入口同跑时
前置钩子按入口各起一份外部进程、收尾任务却被去重成一次——先起进程的 pid 被后起者覆盖后漏收。）

**`readyScenario` 仅集群场景**：直连场景与经代理场景的后端是**前台自停**进程（ADR-0004），
bot 先起、后端后起，不存在「全部节点已就绪」的时刻。在这些形态声明会在**配置期**抛中文异常——
不静默忽略（静默忽略会让消费方以为初始化生效了，实际没跑）。

**内置钩子实现**（均为 `Serializable`，满足配置缓存对动作捕获图的要求）：

| 实现 | 作用 |
|---|---|
| `ExecHook` | 起后台进程（支持 TCP / 日志双就绪门），pid 落 `resultsDir/hook-<场景>.pid` |
| `StopPidHook` | 按 pid 收尾（进程已退出则静默跳过）：本次构建起的交给进程监管停；之前的构建留下的按进程台账核对身份后连同子孙进程一起停；对不上的（pid 已被复用或没登记）不碰，只记一行日志 |
| `HttpHook` | 发 HTTP 请求（用 `HttpURLConnection`，不抬高最低运行 JDK） |
| `SleepHook` | 沉降等待（等异步模块就绪等） |
| `HookChain` | 按序串联多个钩子，任一步失败即中断 |

**自动任务**：`before<Key>Scenario` / `after<Key>Scenario` **仅在声明了对应钩子时注册**。两任务的入图方式不对称，须区分：
（早期版本让钩子任务自己 `dependsOn(prepareE2e<Key>)` 是错的：集群场景不生成该任务，声明 `beforeScenario` 会报 `Task with path 'prepareE2e…' not found`）。
`readyScenario` **不生成任务**——它需要「节点已就绪」这一时刻，由集群任务在端口就绪门之后、bot 启动之前直接调用。

**哪些钩子任务会自动入图**：

- `before<Key>Scenario`：**仅直连形态**会被场景接线自动拉入执行图（`launch<Key>Bot` / `launch<Key>Driver` / `e2e<Key>` 依赖它）。
  经代理 / 压测 / 集群形态的 `beforeScenario` **在体内执行**、不经过该任务——此时 `before<Key>Scenario` 虽注册但不自动入图，
  仅当你手动 `./gradlew before<Key>Scenario` 时执行（用于输出监管与单独诊断）。
- `after<Key>Scenario`：**任何形态都不会**被场景接线自动拉入执行图。`afterScenario` 全形态在场景任务体内 `finally` 段执行，
  `after<Key>Scenario` 任务注册仅保留供手动 `./gradlew after<Key>Scenario` 单独触发与诊断。

**自定义收尾接线迁移**：若你此前依赖「`afterScenario` 经 `finalizedBy` 挂到场景任务」的行为（例如在 `after<Key>Scenario` 上 `dependsOn` 自定义收尾任务、
或反过来让自定义任务 `finalizedBy(after<Key>Scenario)`），请注意该任务**不再随场景自动执行**。
迁移方式：把自定义收尾逻辑搬进 `afterScenario { }` 钩子（在体内 `finally` 与 `before` 配对执行，三路径都覆盖）；
若必须保留独立任务，请显式 `./gradlew ... after<Key>Scenario` 触发，或改用 `StopPidHook` 按 pid 收尾外部进程。

**钩子执行点按形态分两种**：

- **直连形态**：`beforeScenario` 保持任务层接线——`before<Key>Scenario` `dependsOn(prepareE2e<Key>)`、
  再由 `launch<Key>Bot` / `launch<Key>Driver` / `e2e<Key>` 依赖它，保证「运行目录就绪后、服务端启动前」。
  （此前钩子与 prepare 之间没有序约束，并行或顺序颠倒时钩子写入会被 prepare 的目录重建抹掉。）
- **经代理 / 压测 / 集群形态**：`beforeScenario` 由场景任务**体内承载**（不接任务层 `dependsOn`）。
  这三条路径的 prepare / 代理 stage 都在场景任务体内做、且都会重建运行目录——钩子若跑在任务层，
  其向 `plugins/` 等目录的写入（接入配置、外部插件 jar）会被随后的目录重建**必然抹掉**（非竞态）。
  因此时序固定为：全部 prepare + 代理 stage → `beforeScenario` → 起服 / 起代理（目录不再重建）→ 就绪门 →（集群再有 `readyScenario`）→ bot。
- **`afterScenario` 全形态体内配对**：在各场景任务体内 `finally` 段（进程收尾之后）执行，
  与 `beforeScenario` 按入口一一配对（见上方「收尾保障」）。

#### `beaconBroker { }` — Beacon broker 测试环境一键供给

`scenario` 上的 `beaconBroker { }` 块把上面的三段时序打包成一条声明，为「消费方插件依赖 Beacon 控制面/agent 链路」的场景提供现成的 broker 测试环境：

```kotlin
scenario("broker-messaging") {
    backends("s1", "s2"); via = "wf"
    beaconBroker {
        port = 18848                     // 控制面 http-addr 端口（默认 18848）
        // version = "1.5.0"             // Beacon 版本（GitHub release 坐标）
        // adminPassword / authSecret    // 缺省读 env BEACON_ADMIN_PASSWORD / BEACON_AUTH_SECRET，再缺省用 e2e 内置值
        // namespaceName / namespaceCode = "e2e"
        // injectAgents = true           // 向 plugins/ 注入 BeaconAgent.jar / BeaconAgentProxy.jar 并写接入 config.yml
        // approveIdentities = true      // ready 钩子轮询批准 agent 身份（挂 readyScenario，仅集群/直连+代理就绪门形态）
        // serverIds = mapOf("s1" to "s1") // 后端名 → approve 绑定的 serverId 覆盖
        // messagingProbe = true         // 全部 active 后自跑 send→poll→ack 探针自证投递链
        // expectedSha256 = "…"          // 供给产物 SHA-256 校验
    }
    resultTimeoutSeconds = 900
}
```

接线语义：

- **供给**：按平台标签（`darwin|linux|windows-amd64|arm64`）从 `releaseBaseUrl`（默认 GitHub release 坐标 `…/download/v<version>/`）供给 `beacon-<version>-<tag>` 控制面二进制与 `BeaconAgent/BeaconAgentProxy` jar，走 `ExternalArtifactProvisioner` 缓存（`resultsDir/beacon-cache`），`expectedSha256` 可钉校验。
- **起控制面**：写 `config.yml`（sqlite + admin 凭据）起 `beacon -config`，TCP 就绪门后登录并 `ensureNamespace`（已存在则轮换取回明文 token），接入凭据落 `resultsDir/beacon-broker-<场景>.properties`（endpoint / adminUser / adminPassword / namespaceId / namespaceCode / bootstrapToken，运行时生成、非仓库凭据）。
- **接入**：每后端写 `plugins/BeaconAgent/config.yml`（`beacon.endpoints` + `bootstrap-token`）并注入 `BeaconAgent.jar`；代理同型注入 `BeaconAgentProxy.jar`。
- **approve 链**：`readyScenario` 轮询 `GET /admin/v2/agent-identities`，对 pending 身份走 `approve → approval-requests/approve` 二级批准，绑定 serverId（后端名或 `serverIds` 覆盖，代理为 `proxy`）；期望数全部 `active` 才算就绪。
- **消息自检**：`messagingProbe` 注册两个临时身份（`mctk-probe-a/b`，kind backend），同样走完 approve 链，再真实 `send→poll→ack` 一轮——broker 投递链可用与否当场有结论，不依赖服务端内 agent 行为。
- **收尾**：自动挂 `afterScenario(StopPidHook("hook-<场景>-beacon.pid"))` 收控制面进程；台账登记端口，残留进程可被 `stopE2eProcesses` 兜底。

适用形态：集群（`backends + via`）与直连/经代理场景均可（`approveIdentities` 的 ready 钩子只在有就绪门的形态生效，其他形态配置期按 `readyScenario` 既有规则抛中文错）。

**隔离与可重跑**：控制面 sqlite 库在每轮起动前清库（`beacon.db*`），上轮残留身份不混进本轮 approve 链；namespace token 只读凭据文件不再轮换（轮换会踢掉已接入 agent）。

### 3.6 结果文件（测试结论真源，已冻结）

桩写出 `<scenario>.properties`，编排 verify 任务**只认此文件**判定（不靠日志猜测，架构不变量真源）：

- `status`：`PASS` / `FAIL`。
- `message`：结论说明（失败原因写这里）。
- 其余键：场景特定字段（如 `rewardCount` / `costLeft` / `txId`），由消费方桩与场景自定。

> **桩怎么知道写哪**：编排起后端时经 `MC_TESTKIT_E2E_SCENARIO` / `MC_TESTKIT_E2E_RESULT_FILE`（§3.3）下发场景与结果文件绝对路径；桩优先读这两个 env（覆盖自身配置默认），把结果写到 `RESULT_FILE` = verify 读取处。这样通用编排无需知道各消费方桩的配置格式即可对齐结果位置。`template/harness` 已按此实现。
>
> **取证（probe）与断言（assertion）必须分开——这是踩过的坑**：注册断言（`registerServerAssertion`）一旦返回 `pass`，基类就写结果文件并**关服**，那是判定的正确语义。但如果把「只想看一眼」的取证也注册成断言，它会抢先写出 `PASS`、关掉服务端，于是机器人随后上报的真实 `FAIL` 打在了已关闭的服务端上，**根本到不了**——真实失败被自己的取证结论洗成了通过。
>
> 真机上发生过：一个恒 PASS 的名字解析探针掩盖了「状态挂不上」的失败，多次「全绿」里含假绿。这种假通过比直接失败危险得多——它看起来是好的。
>
> 因此取证必须走 `registerProbe`：结果只经 `E2E_PROBE_RESULT:<name>:<text>` 回显给触发者，**不写结果文件、不关服**，判定权完全留在机器人/编排那一侧。

> **须原子落盘**：桩写结果文件必须**原子**完成（写同目录临时文件 + 原子 rename 替换），避免编排 verify 读到「写了一半」的结果文件而误判。单后端前台路径靠「后端进程退出后才 verify」时序天然隔离，但集群/压测轮询结果文件、以及消费方桩异步写时存在并发窗口，故约定为契约。共享库 `harness-core` 的 `McTestkitResultWriter` 已按此实现；`template/harness` 继承 `McTestkitHarnessPlugin` 即获得该保证（消费方自写桩须照此保证，见 §4）。

### 3.7 机器人与钩子进程的输出预算（FR-34，[ADR-0029](adr/0029-bot-output-budget-and-run-ownership.md)）

bot 进程与场景钩子后台进程（`ExecHook`）的 stdout / stderr 合流写入各自的日志文件（bot 为结果目录下的 `bot-<key>.log`，钩子为其声明的日志文件），按字节计入预算。服务端日志不计入。

| 上限 | 默认 | 调整（系统属性优先，其次环境变量） |
|---|---|---|
| 单个日志文件 | 64 MiB | `mc.testkit.bot.log.limit.bytes` / `MC_TESTKIT_E2E_BOT_LOG_LIMIT_BYTES` |
| 整个构建合计 | 1 GiB | `mc.testkit.bot.log.runLimit.bytes` / `MC_TESTKIT_E2E_BOT_LOG_RUN_LIMIT_BYTES` |

- 取值为字节数（十进制正整数），不超过 16 GiB；单文件上限不得大于构建上限，构建上限至少 32 KiB。非法值使任务失败，不退回默认。系统属性须落在执行构建的 JVM 上：命令行 `-Dmc.testkit.bot.log.limit.bytes=…`，或 `gradle.properties` 里的 `systemProp.mc.testkit.bot.log.limit.bytes=…`。
- 日志文件个数与受监管进程数不设上限（压测一次起数百个 bot 是正当用法），磁盘由整个构建的字节上限兜底。
- 单个日志越限只截断这个日志：末尾写一行 `[OUTPUT_LIMIT] limit=per-sink sink=<文件名>`，之后的输出照常从管道读出来丢掉（进程不会卡在写满的管道上），构建结束时告警截断了几个日志；不判失败、不停任何进程。
- 整个构建越限：触发者的日志末尾写一行 `[OUTPUT_LIMIT] limit=run sink=<文件名>`，结束本次构建监管的全部 bot 与钩子进程，任务以 `RUN_FAIL: OUTPUT_LIMIT limit=run …` 失败——桩或导演已写出 PASS 也一样。
- 钩子拿不到预算时拒绝启动外部命令，不退回无上限写盘。本次构建已判失败后，普通 bot 与钩子进程拒绝启动；场景后钩子（`afterScenario`）起的收尾进程照样启动、照样计入预算与监管。

判失败的全部情形（原因为有界 ASCII 文本，先到先得，任务报错为 `RUN_FAIL: <原因>`）：

| 原因 | 含义 |
|---|---|
| `OUTPUT_LIMIT limit=run sink=<文件名>` | 越过整个构建上限（单个日志越限只截断，不在此列） |
| `CHILD_EXIT code=<n>` | 受监管进程非零退出 |
| `TIMEOUT log=<日志文件名>` | 超过监管期限：场景 `resultTimeoutSeconds` + 600 秒宽限，压测另加 `stress.durationSeconds`（见 FR-32）；serve 的 bot 不设期限 |
| `RUN_FAIL inherited-pipe-or-descendant` | 根进程已退出，子孙进程仍在或仍握着输出管道 |
| `RUN_FAIL descendant-count` | 单个进程**同时存活**的子孙超过 1024 个（按当前存活计，已退出的不计；fork 密集但并发低的良性进程不误判） |
| `RUN_FAIL detached-child-at-build-end` | 构建结束时仍有既没停止、也没退出的受监管进程（随即被杀掉） |
| `RUN_FAIL stop-deadline` / `RUN_FAIL pump-stop-deadline` / `RUN_FAIL cleanup-deadline` | 停止 / 收尾期限内无法确认进程已退出、日志已写完 |
| `IOFAIL sink=<文件名> <异常>` | 写日志失败 |
| `RUN_FAIL bot-start <异常>` / `RUN_FAIL hook-start <异常>` / `IOFAIL bot-launch <异常>` / `IOFAIL hook-pid <异常>` | bot / 钩子进程起不来，或 pid 文件写不进 |
| `RUN_FAIL after-hook <异常>` | 场景后钩子执行出错 |
| `RUN_FAIL supervisor <异常>` | 进程监管线程自身出错 |
| `RUN_FAIL prior-output-owner-not-successful <说明>` | 结果目录的上一次构建可能仍有进程在写（见下） |

**结果目录的输出所有权 `output-run.state`**：每个结果目录一份，记录最近一次构建对该目录输出的所有权（UTF-8，按行）。只有起进程、读判定的任务（`e2e*`、`serve*` 等）接手结果目录；`stopE2eProcesses`、`stop<Key>Cluster`、`stop<Key>Stress`、`stop<Key>Serve`、`stopProxy<Proxy>`、`after<Key>Scenario` 与运行库缓存任务（`syncE2eRuntimeCache` / `purgeE2eRuntimeCache`）不接手、不写记录，也不受下表的拒绝影响。

```text
RUNNING                     构建进行中
<runId>
owner=<pid>@<启动毫秒>      跑这次构建的 JVM；取不到启动时刻时为空
```

```text
CLOSED_OK 或 RUN_FAIL        构建已收尾
<runId>
bytes=<计入预算的字节数>
<失败原因，成功时为空行>
live=<pid>@<启动毫秒>,…    收尾期限到时仍存活的受监管进程；正常为空，无法确认时为 unknown
```

下一次构建接手该目录时：

| 上一次的记录 | 本次 |
|---|---|
| 没有、空文件或 `CLOSED_OK` | 接手 |
| `RUN_FAIL`，且 `live=` 为空或所列进程都已结束 | 告警后接手。上一次的失败已由那次构建报告；场景结果文件开跑前会清掉，不会沿用 |
| `RUNNING`，`owner=` 已结束或就是当前 JVM，且进程台账里没有仍在写日志的 bot 与钩子进程 | 告警后接手。那次构建没收尾就结束了（被强杀、断电或收尾前出错）；一个 Gradle 守护进程同时只跑一个构建，持有者就是当前 JVM 时那次构建必定已经结束。「仍在写日志」指台账里身份核对得上、仍存活、又不归本次构建监管的 `bot/…` 与 `hook/…` 记录 |
| 其余情形（见下表） | 拒绝：`RUN_FAIL prior-output-owner-not-successful <说明>`，并保留原记录 |

拒绝时的说明与恢复办法（报错日志给出状态文件路径与对应步骤）：

| 说明 | 含义 | 恢复 |
|---|---|---|
| `state=RUNNING run=… owner=ended ledger-live=<个数>` | 持有者已结束，台账里还有它留下的、仍在写日志的 bot 或钩子进程（报错列出它们的台账 key） | 跑 `stopE2eProcesses`（或对应的 stop 任务），之后的构建自己接手 |
| `state=RUN_FAIL run=… live=<pid>@<启动毫秒>,…` | 上一次失败，收尾时没停下的进程仍存活（只列仍存活的） | 同上 |
| `state=RUNNING run=… owner=<pid>@<启动毫秒>` | 持有记录的构建 JVM 仍存活且不是当前 JVM，多为同一工程的另一个构建正在用这个目录 | 等它结束后重跑；确认没有构建在跑、只是 Gradle 守护进程卡住时，先 `./gradlew --stop` |
| `state=RUNNING run=… owner=unrecorded`、`state=RUN_FAIL run=… live=unknown`、`state=RUN_FAIL run=… live=unrecorded`、`state=unreadable`、`state=oversized` | 无法确认：旧版本写下的 `RUNNING`（没有持有者）、持有者为空（取不到启动时刻）或读不懂、收尾时无法确认进程是否都已结束、没有 `live=` 行的旧格式、读不懂或超过 4 KiB | 跑 `stopE2eProcesses` 收掉台账里能找到的进程，确认没有进程还在写这个目录后，删除该文件重跑 |

stop 任务不受这道检查拦截：它们按进程台账收掉之前的构建留下的服务端、代理、bot 与钩子进程（台账记着命令与启动时刻，对不上的不杀；对得上的连同子孙进程一起收），也收掉 `RUN_FAIL` 记录里 `live=` 列出、pid 与启动时刻都对得上的进程。记录本身不用动，下一次构建按上表重新判定后自己接手。被拒的构建不改写记录，所以隐患未消除前会一直拒绝。

### 3.8 常驻批量车道（常驻批量复用，加法扩展）

常驻批量解决的是「一组同后端场景逐一起停太贵」的问题：逐场景 `e2e<Key>` 串行时，每个场景都要付出一次完整的「起服 + 关服」（数十秒）。批量让一组场景**共享一次服务端起停**——桩判定写结果文件后不关服、复位幂等门待命，编排逐场景重起 bot、把桩重指（rearm）到下一幕，连续判定整组成员。相比逐场景串行，省掉的是 (N-1) 次服务端起停。

> 这是 DSL 由「六块」演进为「七块」的**加法、非破坏**变更：新增第 7 个顶层块 `batch("组名") { }`，既有六块语义不变。成员场景仍照常保留各自的 `e2e<Key>` 原车道任务——同一幕既能被单独跑（原车道），也能被 `batch` 引用（新车道），两条车道并存。

#### 声明形态

```kotlin
mcTestkit {
    backend("paper") { version = "1.20.1" }
    scenario("chest-open") { backend = "paper"; bot { } }
    scenario("chest-take") { backend = "paper"; bot { } }
    scenario("chest-put")  { backend = "paper"; bot { } }

    batch("chest-suite") {
        scenarios("chest-open", "chest-take", "chest-put")  // 成员引用（按名，执行顺序即声明顺序）
        rearmSettleSeconds = 5                              // rearm 沉降窗口（秒），默认 5；可配 0
        continueOnFail = true                               // 单成员 FAIL 后是否继续跑剩余成员，默认 true
        betweenScenarios(CleanupChestHook())                // 场间清场钩子（消费方具名类，可多个）
    }
}
```

- **`scenarios(vararg names)`**：按名引用已声明的场景，可多次调用累加；执行顺序 = 声明顺序。
- **`rearmSettleSeconds`**（默认 5）：rearm 与桩复位之间的安全沉降窗口。桩判定后按 `shutdownDelayTicks`（默认 20tick ≈ 1s）延迟复位，本窗口把「重起 bot」推到复位落定之后，防止下一幕的断言抢在复位前到达被旧门挡死。桩侧加固（rearm 内联复位）落地后该竞态结构性消除，窗口退化为纯保险丝——保留默认无害，可配 0。
- **`continueOnFail`**（默认 true）：单成员场景结果文件写 FAIL 后是否继续跑剩余成员。默认 true（聚合跑完）——批量的价值恰在多场景一览，首个 FAIL 就中止会把批量退化成串行单场景。注意「结果文件**超时缺席**」**永远中止整批**（与本开关无关）：迟到的判定写可能落在已被 rearm 的新结果文件上污染后续场景，继续跑得到的是不可信结论。
- **`betweenScenarios(hook)`**：声明「场间清场」钩子（隔离接缝），每个成员判定结束、bot 收净之后执行，再进下一场景。**框架只定义这个接缝——清什么（数据库重置、世界状态还原、插件数据清理）由消费方决定**。典型动作：经 console 命令通道或直接连数据库清表、删插件数据文件、重置世界区域。钩子抛异常即**中止整批**（在脏状态上继续跑后续场景只会得到误导性结果）。每迭代末尾都执行一次（含最后一迭代后；统一执行更简单，消费方清场通常幂等）。

#### 生成的任务

| 任务名 | 用途 |
|---|---|
| `e2eBatch<Name>` | 常驻批量运行：后端一次起停 + 桩常驻复位，逐成员连续判定；任一成员失败 / 缺席即任务失败，报错列全部明细 |
| `stopBatch<Name>` | 停止该批的后端与机器人（收尾方式同 `stop<Key>Cluster`）；由 `e2eBatch<Name>` 经 `finalizedBy` 触发，亦可单独调用 |

成员场景的原车道任务（`e2e<Key>` 等）照常注册。同一条命令里同后端的批量与场景经 `mustRunAfter` 串行边保证不互踩（批量排在同后端全部场景之后）；批与批之间共享后端的也按声明顺序串行。

#### 批量专用 env（编排→bot）

编排在起每个 bot 时额外注入批量三件套（见 §3.3 通用 env 之外的批量专用项）：

| env | 含义 |
|---|---|
| `MC_TESTKIT_E2E_BATCH_MODE` | `true` 表示本 bot 跑在批量车道里，驱动函数应先发 rearm 再驱动 |
| `MC_TESTKIT_E2E_BATCH_SCENARIO` | 本 bot 应 rearm 到的场景 id（= 场景 DSL 名） |
| `MC_TESTKIT_E2E_BATCH_RESULT_FILE` | 本 bot 应 rearm 到的结果文件绝对路径（与上一项配对） |

服务端侧另有 `MC_TESTKIT_E2E_PERSISTENT_BATCH=true`（编排→桩，桩据此判定后不关服；harness-core 已支持）。

#### 消费方驱动模板（bot 侧）

批量模式下 bot 的驱动函数**必须先 rearm 再驱动**。rearm 走现成的 `execCommand`（console 命令通道，令牌自动注入，消费方无需管）：

```js
module.exports = async function runBatchScenario(context) {
  const { bot, log } = context
  if (process.env.MC_TESTKIT_E2E_BATCH_MODE === 'true') {
    const sc = process.env.MC_TESTKIT_E2E_BATCH_SCENARIO
    const rf = process.env.MC_TESTKIT_E2E_BATCH_RESULT_FILE
    const res = await execCommand(bot, `mc-testkit-rearm ${sc} ${rf}`)
    if (!res.ok) throw new Error(`rearm 失败：${res.output}`)
    log(`rearm 已确认：${sc}`)
  }
  // …等 E2E_READY / 驱动 / 触发断言（与原车道一致）
}
```

**「await rearm 回执后再驱动」是硬要求**：`execCommand` await 的是 `E2E_CMD_DONE` 回执，而桩侧 rearm 在主线程执行后才发回执——回执到达即 rearm 已生效，不存在「rearm 还在途」的不确定性。统一模板（首场景也走 rearm，重指到相同值是幂等 no-op）让消费方写一个驱动函数就能组任意顺序的批量，没有「首场景一种写法、后续场景另一种写法」的分叉。

#### 消费方桩的批量适配义务（harness 侧）

框架无法代办消费方桩的批量适配——这是真实工作量。消费方桩须自行保证「跨场景状态可复位」：

1. **幂等门复位**：基类 `resetForNextScenario()` 只复位 `finished` + `assertionCaller`。消费方自己的单次门（模板例：`started`、`readySignalSent`、per-scenario 时钟 / 集合）**必须自行复位**——覆盖 `resetForNextScenario()`（protected 非 final，可覆盖）：
   ```kotlin
   override fun resetForNextScenario() {
       super.resetForNextScenario()
       started.set(false)
       readySignalSent.set(false)
       // …其余 per-scenario 状态复位
   }
   ```
   漏一个就会出现「场景 N+1 的驱动被场景 N 的门挡住」的静默卡死，表象是批量超时。
2. **per-scenario bootstrap 接缝**：基类新增 `protected open fun onScenarioRearmed(requester: Player?, newScenarioId: String)`，rearm 成功后回调（`requester` = 触发 rearm 的 bot 玩家，READY 可直接发给它）。消费方覆盖它做装备发放 / READY 重发 / 超时 arm 等每场景初始化——比挂在 join 时刻干净（后续场景 bot join 时桩尚未 rearm）。
3. **场景驱动的启动以 rearm 后为准**：join 处理器只做装备（inventory / 权限），**场景驱动的启动挂在业务动作 / 断言触发路径上而不是 join 时刻**。bot 侧的驱动顺序是「先 rearm 再驱动」，桩侧收到的第一个业务动作必然在 rearm 之后——只要消费方桩把「武装玩家」与「开始判定」都挂在业务动作上，就没有错位。**join 即时型（现状模板形态）不适用批量后续场景**——批量场景的桩逻辑要按 rearm 驱动型重排。
4. **动态读当前场景**：`onHarnessEnabled` 只跑一次，其内解析的场景只是首场景。批量下不得把 `scenario` 缓存为单一值驱动所有逻辑，而要在触发点动态读当前 `scenarioId`（基类的 `scenarioId` 字段是 volatile 可见的 protected 镜像，状态机重指后由基类同步，只读不写）。

落地建议：先做 2 场景 pilot 验证消费方桩改造模式，再铺开几十格。

#### 配置期校验（V1-V10，失败中文报错）

批量在配置期拦下不支持的形态，不静默放到执行期：

- **V1** 成员名必须存在于已声明场景（引用悬空否则到执行期才炸）。
- **V2** 成员必须是**直连单后端**形态（`via`/`backends`/`stress` 全空）——最小链路只做单后端直连；经代理 / 集群 / 压测场景的批量语义未定义。
- **V3** 全部成员解析到**同一个后端**——「共享一次起停」的前提是同一个服务端进程。
- **V4** 每个成员至少声明一个 bot——rearm 只能由 bot 发；无 bot 场景在批量里无法推进。
- **V5** 成员场景名不得含空白字符——rearm 命令在首个空白处切分，含空格会切错。
- **V6** 成员间不得重复引用同一场景——同一场景的结果文件名相同，组内重复会互相覆盖判定。
- **V7** 成员含 `driver` 拒绝——driver 逐场景生命周期接入批量未设计（后续项）。
- **V8** 成员声明 `readyScenario` 钩子拒绝——批量没有「全部节点就绪」的每场景时刻（before/after 照常用，批量级）。
- **V9** 成员 bot 的显式 `action` 须等于场景名——批量模式下 READY handshake 用的是场景名，action 错位会让 bot 等不到就绪信号。
- **V10** 后端版本须支持 bot（≥1.8）——批量必有 bot，版本过低会让全部场景超时。

#### 边界与后续

- v1 只支持**直连单后端 + 有 bot** 的场景。经代理 / 集群批量、矩阵 × 批量组合、无 bot 场景批量（合成 rearm bot）、driver 批量接入都是后续项。
- 矩阵展开出的场景各自在不同后端，不满足 V3——批量引用矩阵场景会在配置期被拒（矩阵与批量是两种正交的提速维度）。
- smoke（无 bot）场景进不了批量（V4）。
- 钩子的配对语义：成员 `beforeScenario`/`afterScenario` 在批量里是**批量级**（一次，before 配对 after），不是逐场景级（N 次）——批量里「服务端启动 / 停止」只发生一次。逐场景的隔离清场由 `betweenScenarios` 承接。
- `ops.json` 与 `CMD_SENDERS` 在起服期一次性注入，覆盖全组成员 bot 的并集（逐场景轮换的全部 bot 身份都要有合法命令通道身份）。

## 4. 共享构件（FR-09，ADR-0014）

桩与机器人的协议胶水以可发布构件提供，消费方依赖构件而非照抄 / 手写（见 docs/specs/fr-09-shared-harness-bot.md）：

- **`harness-core`**：`top.wcpe.mc:harness-core:0.5.1`（Maven，maven.wcpe.top）。纯 Java、零 Kotlin 依赖、**Java 8 字节码**（兼容 Paper 1.7.10–1.21 多版本烟雾）、paper-api 仅 compileOnly。提供 `McTestkitEnv`（契约 env 常量 / 读取 / serve 空闲判断）、`McTestkitProtocol`（冻结控制协议常量）、`McTestkitResultWriter`（结果文件原子写出）、`McTestkitHarnessPlugin`（Bukkit 抽象基类：场景/结果文件解析、serve 空闲短路、判定收尾、E2E_READY、Paper/Folia 兼容调度、按世界投递 `runOnWorldThread`、常驻批量复位与 rearm）。模板 `plugin.yml` **不声明 `api-version`**（声明 1.20 会拒载旧版，声明 1.8 会被 1.20+ 拒绝）。
- **`@wcpe/mc-testkit-bot`**：`@wcpe/mc-testkit-bot@0.4.0`（npm）。mineflayer 公共内核 `runBot({ scenarios })`（端口探测 / 重试 / action 分发 / 断线重连 / 优雅收尾），子路径 `@wcpe/mc-testkit-bot/lib/{messages,random,normalize,env,commands,exec}`（`commands` 为命令通道通信原语、`exec` 为命令执行 API，见 §3.4.1 / §3.4.2；`exec` 的两个函数在 `commands` 上也有惰性别名）。断线重连延迟自 0.4.0 起可配：进程级经 `…BOT_RECONNECT_DELAY_MS`（缺省 3000，向后兼容），场景级经 `reconnectOnDisconnect({ delayMs })` 逐次覆盖（须在本次 quit/end 前登记；重复登记不累加延迟，也不补发先前 Promise）——「玩家 quit → 离场 ≥N 秒 → 同身份重进」的会话状态机验收赖此表达（**客户端重连等待**下界，自客户端 end 事件起计；服务端实际离场时长由桩侧 quit → 重进的精确计时判定，模板样例见 `template/bot/src/scenarios/quitReconnect.js`）。

**消费方接线**：桩插件 `implementation("top.wcpe.mc:harness-core:0.5.1")`（打进插件 jar），继承 `McTestkitHarnessPlugin` 写业务场景；机器人 `npm i @wcpe/mc-testkit-bot`，入口登记 action → 场景驱动表。`template/` 是这两个构件的示例消费者。

## 5. 编程 API：复用下载/运行基建（FR-23，ADR-0017）

除 DSL 与自动任务外，插件还**公开**了内部的下载与运行能力。适用场景：消费方有自己的编排模型（如驱动真实游戏客户端的验收编排、长期持有进程的 `BuildService`），用不上整体编排，但想复用下载 / 起服 / 缓存 / 校验。

```kotlin
import top.wcpe.mc.testkit.provision.*
import top.wcpe.mc.testkit.config.ServerProperties

// 平台 + 版本 → jar（含 `*_JAR` 覆盖 / Maven 坐标 / 内置下载三级裁决；缓存复用）
val provisioner = ServerJarProvisioner.create(cacheRoot) { System.getenv(it) }
val paper = provisioner.resolve("paper", "1.20.1") { logger.lifecycle(it) }

// Fill v3 客户端：解析任意 PaperMC 项目的构建与下载项（含 `module:*`）
val api = PaperDownloadsApi()
val build = api.latestBuild("waterfall", "1.20")
val modules = api.downloads("waterfall", "1.20", build)

// Waterfall `module:*` 预置（保 `/server` 切服可用）
WaterfallModuleProvisioner().provision("1.20", proxyRunDir)

// 起服（返回 Process；stdin 保持打开，可向控制台注入命令）
val process = ServerLauncher.launch(paper, runDir, "s1", jvmArgs = listOf("-Xmx1G"))

// 可选：让服务端拿到**真终端**（PTY，附加控制台用；由 pty4j 提供 Windows ConPTY/WinPty 与 Unix PTY）
// PTY 模式下列为「输出不重定向」——process.inputStream 是服务端终端流，由调用方消费并落盘，
// 否则管道写满会阻塞服务端；pid 文件记的是 PTY 进程的 pid（杀它，服务端随 pty 关闭退出）。
val tty = ServerLauncher.launch(paper, runDir, "s1", jvmArgs = listOf("-Xmx1G"), pty = true)

// 其它：Java 运行时选择 / 服务端属性 / 完整性校验
JavaRuntimeSelector.executable("1.20.1") { System.getenv(it) }
ServerProperties.edit(runDir, mapOf("server-port" to "25565"))
val digest = paper.sha256()
```

**外部制品源**（平台枚举之外的第三方制品，如固定版本下载端点、API 动态解析的最新版地址）：

```kotlin
val external = ExternalArtifactProvisioner(cacheRoot)

// ① 固定 URL
val fixed = ExternalArtifactSource.FixedUrl(
    id = "placeholderapi",
    fileName = "example-plugin-1.0.0.jar",
    url = "https://artifacts.example.com/api/v1/projects/example-plugin/versions/1.0.0/download",
)

// ② API 动态解析：先取 apiUrl 响应文本，再交纯函数 resolver 解析地址
val resolved = ExternalArtifactSource.ApiResolved(
    id = "papi-expansion-player",
    fileName = "PAPI-Expansion-Player.jar",
    apiUrl = "https://ecloud.placeholderapi.com/api/v3/?platform=bukkit",
    // 取最后一个匹配（版本数组按升序，末项即最新；避免硬编码带内容哈希的地址）
    resolver = ArtifactUrlResolver.lastUrlMatch(""""url"\s*:\s*"([^"]*PAPI-Expansion-Player[^"]*\.jar)""""),
)

val jar = external.provision(resolved) { logger.lifecycle(it) }   // 命中缓存不发网络
val path = external.cacheFile(fixed)                              // 纯函数推导，不下载
```

**公开面**：`ServerJarProvisioner`、`ServerLauncher`、`JavaRuntimeSelector`、`PaperDownloadsApi` / `PaperDownload`、`Downloader`、`DownloadProgress`、`WaterfallModuleProvisioner`、`ExternalArtifactProvisioner` / `ExternalArtifactSource` / `ArtifactUrlResolver`、`File.sha256()`。

**HTTP 代理（`Downloader` 自动生效）**：下载与取文本会**自动走你为 Gradle 配的代理**——读系统属性 `http.proxyHost/Port` 与 `https.proxyHost/Port`（即 `gradle.properties` 里 `systemProp.http.proxyHost=…` 的落点；Gradle 会把它施加为守护进程的真实系统属性，而插件正运行其中），未配置该组时回退环境变量 `HTTP_PROXY` / `HTTPS_PROXY`（两种大小写拼法都认，JVM 原生不读它，容器 / CI 常只提供这个）。绕过清单 `http.nonProxyHosts`（Java 语义：`|` 分隔、子域须显式 `*.`）与 `NO_PROXY`（curl 语义：`,` 分隔、裸域名**同时命中其子域**、支持 `*`）都会被遵守。**不接管代理认证**——带 userinfo 的地址只取 host:port；需要认证请用系统属性形式交由 JVM 的 `Authenticator` 处理。未配置任何代理时行为与本功能引入前完全一致（直连）。

**下载进度**：`Downloader.download` 的第四参 `progress`（默认不回报）可拿到字节级进度，用于替代「十几 MB 的 jar 下载期间完全无输出」：

```kotlin
// 自定义：只要进度条 / 计数
Downloader.download(url, target, logger) { written, total ->
    println("$written / ${if (total > 0) total else "?"}")
}
// 或直接用框架的按百分比节流日志（推荐：逐块回调约 240 次，不节流会刷屏）
Downloader.download(url, target, logger, DownloadProgress.logging(logger, "paper-1.20.1.jar"))
```

框架自身的下载路径（`ServerJarProvisioner` 起服任务、Waterfall 模块预置、外部制品源）**默认已开启**该进度日志，无需消费方额外接线。`total` 为 `-1` 表示总长未知（分块传输 / 无 `Content-Length`），此时 `logging` 退化为按 MB 节流。

**契约与约束**：

- 公开面**即对外契约**：签名变更按 SemVer 升 major；新增为加法演进。
- **须可序列化**：消费方会把这些对象捕获进任务动作 / `BuildService` 参数，配置缓存拒不可序列化者。故实现自定义解析器时**不要用 Kotlin lambda**（SAM 转换结果不是 `Serializable`）——用具名类或 object 表达式，或直接用 `ArtifactUrlResolver.lastUrlMatch(...)`。
- **不是市场客户端**：外部源刻意不做市场 API / 搜索 / 版本列表 / 鉴权管理，也不做依赖传递解析——只拉你声明的那个制品。需要鉴权的源请自行保证 URL 可达。
- 未公开（`internal`）：`ProvisionPlatform`（对外平台用 `dsl/Platforms`）、`JarProvisionService` / `JarCache`（其能力已由 `ServerJarProvisioner` 以 `String` 平台完整覆盖）。
