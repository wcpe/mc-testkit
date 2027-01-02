# Kotlin 控制 mcbot

首次接入可直接复制[独立 Kotlin 消费模板](../../template/README.md)，模板使用已发布的桩库 0.5.1 和 mcbot v0.37.0。背包、重连与代理接口自插件 0.31.0 起可用。新增的直连版本需要使用当前源码或包含此变更的发行版。模板提供单人聊天和[多角色对照](fr-37-multi-bot-comparison.md)，包含安装、离线预置、能力诊断和切回 Mineflayer 的步骤。模板显式选择 mcbot，不改变插件在旧工程中的默认行为。

也可在已有工程中声明以下自定义场景，消费方需提供对应的服务端桩。

```kotlin
mcTestkit {
    backend("server") {
        platform = paper
        version = "1.21.1"
        javaVersion = 21
        env("NATIVE_PROBE_VERSION", version)
    }
    scenario("native-probe") {
        backend = "server"
        bot {
            username = "NativeBot"
            mcbot {
                version = "v0.37.0"
                waitSpawn()
                waitReady(timeoutMs = 10_000L)
                switchItem(5)
                command("nativecheck")
                waitMessage("NATIVE_SLOT:5", timeoutMs = 3000L)
                switchItem(6)
                disconnectAfterMs = 2200L
            }
        }
    }
    dependencies { pluginUnderTest = "PROBE_JAR" }
}
```

`NATIVE_PROBE_VERSION` 供示例桩核对实际版本，使用其他桩时可移除。上例的 `nativecheck` 是[测试桩](../../src/test/fixtures/mcbot/src/main/java/probe/NativeProbe.java)提供的玩家命令。使用自己的插件时替换动作和服务端断言。命令允许一个前导斜杠，沿用玩家权限，切槽范围为 0 到 8。不要在动作参数里传入凭据。离场等待只控制连接持续时间，不能证明操作成功。

## 在 Kotlin 中复用场景和角色步骤

`McbotScenario` 可以描述完整场景，也可以只定义一段动作。下面的片段沿用上例的后端与测试桩。把导入放在构建脚本开头，替换上例的场景声明。

```kotlin
import top.wcpe.mc.testkit.dsl.McbotScenario

val selectSlot = McbotScenario { ctx ->
    switchItem(ctx.intParameter("slot"), timeoutMs = 3000L)
}

val checkSlot = McbotScenario { ctx ->
    waitReady()
    val slot = ctx.parameter("first")
    include(selectSlot, mapOf("slot" to slot))
    command("nativecheck", timeoutMs = 3000L)
    waitMessage("NATIVE_SLOT:$slot")
    include(selectSlot, mapOf("slot" to "6"))
}

mcTestkit {
    scenario("native-probe") {
        backend = "server"
        bot("editor") {
            username = "NativeBot"
            mcbot {
                waitSpawn()
                include(checkSlot, mapOf("first" to "5"))
                disconnectAfterMs = 2200L
            }
        }
    }
}
```

- `ctx.scenario` 是外层场景名，`ctx.role` 在上例为 `editor`。使用匿名 `bot { … }` 时，角色标识沿用场景名。角色标识与登录用户名分别取值。任务名仍由场景名决定，上例入口为 `e2eNativeProbeWithBot`。
- 每次 `include` 使用独立的字符串参数表。嵌套片段通过参数显式传值。`parameter(name)` 要求非空白文本，`intParameter(name)` 还要求能转换为十进制 `Int`。槽位等约束由对应步骤校验。已有的 `fun McbotSpec.probe(…)` 扩展函数也可继续使用。
- 动作名来自参数时可用 `step("switchItem", "5", timeoutMs = 3000L)`。支持的方法名为 `waitSpawn`、`waitReady`、`switchItem`、`command`、`chat`、`look`、`moveTo`、`awaitBarrier` 和 `waitMessage`。前两项不接受文本参数，其余各需一个参数。按来源或子串匹配时直接使用 `waitMessage` 方法。
- 配置期按调用顺序展开片段。未知动作、缺少参数、槽位越界和非法时限等错误会标明场景、角色和展开后的步骤位置，例如 `mcbot 场景 native-probe 角色 editor 第 2 步 switchItem 快捷栏槽位必须为 0 至 8`。`waitSpawn` 只设置首次出生时限，不占动作序号。诊断不输出参数值、未知动作名或片段抛出的原始异常文本。场景和角色名使用公开标识。
- 配置缓存只保存展开后的声明，包括实际命令和匹配文本，请勿传入凭据。片段内只写声明，不发起网络操作。每次执行时同一个 Kotlin 会话依次控制当前 Bot，遇到失败或超时即停止后续动作。缓存复用不会追加步骤。mcbot 自己的文件场景由其文件执行器处理，此 DSL 不解析 YAML，也不会把步骤交给脚本 `action`。
- `switchItem` 和 `command` 的单步时限默认为 10000 毫秒，可通过 `timeoutMs` 设置为 1 至 86400000 毫秒，并受场景剩余预算限制。动作前的消息游标查询计入该步骤时限。

## 使用范围

- 离线模式下的单后端直连按 [Paper 直连版本表](mcbot-capabilities.md#paper-直连)选择协议，可声明[多个角色和副本](fr-37-parallel-barriers.md)。名称遵循离线玩家名规则。可用 `bot.op` 显式配置玩家权限。
- 省略运行时选择或在 `bot` 内调用一次 `mineflayer()` 均使用旧脚本。不能同时选择两种运行时，也不支持把 mcbot 与脚本 action、bot 环境变量或 Mineflayer 混合声明。压测、常驻批量和 serve 保留已有实现。要回退，请恢复旧 `bot` 声明、脚本目录及 Node.js 依赖。
- 内部 IPC 支持同一进程的多个角色独立离场。不同角色的连接代次可以相同。关闭某个角色只发送该角色的 `disconnect`，用原登录请求号和代次匹配离场。已失效的会话不能对同名新角色执行动作。场景或构建服务收尾时才执行进程级 `quit`。每个角色的消息等待和订阅独立，所有角色按场景名匹配就绪。
- 启动任务先校验程序、启动子进程并协商 IPC。验证任务在端口可连后按实际步骤进行离线预检和登录。每次 spawn 显式打开生命周期事件，等到服务端权威位置确认后，再核对当前角色和代次的连接能力。详见[能力预检顺序](mcbot-capabilities.md)。仅连接交付前可重试的失败允许在时限内额外尝试三次，不重放动作。
- 进程就绪、玩家出生与插件业务就绪分别处理。客户端回执仅供诊断。最终由 Harness 根据本轮实际状态写出 `build/mc-testkit/results/<场景>.properties`。

## 背包和光标

使用 mcbot v0.37.0。两个方法均先按连接和出生轮次订阅，再读取玩家窗口 0。checkInventory 只检查一次，waitInventory 在增量到达时重读快照并在丢帧时定期复核。只有同一修订的所有条件都成立才继续。未同步的槽位不等于空槽，数量 0 仅匹配已确认空槽。重生、断线或取消使等待失效，不使用本地切槽预测。物品编号依游戏协议变化，实际业务仍由服务端桩核对。

~~~kotlin
waitInventory(timeoutMs = 10_000) {
    synced()
    selectedSlot(3)
    slot(36, 7)
    cursor(0)
}
checkInventory { slot(37, 0) }
~~~

玩家窗口槽号为 0 至 45，快捷栏对应 36 至 44，选中槽序号为 0 至 8。slot 和 cursor 可传非负的 itemId 约束非空物品。真实双角色例子见 [inventory-probe](../../src/test/fixtures/mcbot-inventory/build.gradle.kts)。

活动容器和死亡重生使用[交互状态恢复](fr-37-world-recovery.md)中的接口。

## 同身份离场与重连

在直连场景中，reconnect(delayMs = 30_500, maxAttempts = 2, timeoutMs = 120_000) 主动关闭当前连接并请求有限次重连。延迟从旧连接完成清理后开始，下一代必须重新出生并通过连接预检，取得本轮就绪的位置快照。这个步骤会自动在新连接上等待本场景的 E2E_READY，新连接业务就绪受独立的消息时限与场景总预算限制。旧请求和频道不会重放，需要的频道请重新注册。取消或等待超时会终止策略，登录拒绝和重试耗尽都会阻止后续步骤。

使用 e2eQuitReconnectWithBot 对照两种运行时。桩使用单调时钟判断同一身份是否真正离场至少 30 秒，记录中段离线采样，拒绝过早的重进和错误身份。

## BungeeCord 代理

单后端声明 backend 和 via 后使用 `e2e<Key>Via<Proxy>` 入口。双后端声明 backends 和 via 后使用 `e2e<Key>Cluster`。将尖括号及其中的占位词替换成任务名对应的场景和代理。已有直连入口保留。只支持 BungeeCord 配合同平台、同版本的一个或两个 Paper 1.21.1 或 Folia 1.20.1 后端。Velocity、Waterfall、混合版本和超过两个后端在原生路径启动前拒绝。旧工程默认的 Mineflayer 路径保持原有拓扑策略。

switchServer(target, readyMessage, command, timeoutMs) 默认发送 server 加目标名。代理须提供对应命令，或在 command 参数传入桩的切服命令。先登记下一轮切服，再发送命令。只接收同一代次的下一次 transfer 或 reconfiguration，重新检查连接能力和本轮权威位置后等待目标桩的专属消息。普通重生、断线或旧轮次消息不能替代到达。目标消息应包含本轮后端标识和访问序号。新世界就绪后才重建显式声明且尚未注销的频道，不重放业务命令。示例见 [BungeeCord 双后端夹具](../../src/test/fixtures/mcbot-proxy/build.gradle.kts)。

## 逐后端判定

[故障接管示例](../../template/README.md#故障接管)显式使用 `expectBackendExit("hub", 70)`。故障发生时，若代理保留上游连接，仍按同代次的新世界核对。若代理断开，在原切换时间预算内确认本轮默认服的许可已消费和退出码匹配后，通过同一代理创建一次同身份的新连接，重新预检、出生、等待目标服消息。旧代次、已取消的等待和失败前执行过的动作不会被重放。普通切服断线仍然失败。

集群声明 `requireAllBackends = true` 后，编排在启动前清理每服的旧结果和就绪标记。每个后端桩完成初始化后，在分配的 `后端名.properties` 旁创建 `后端名.ready`。编排等待所有标记后才允许玩家接入，标记只能表示可接入。以同一个超时预算等候所有结果，任一失败即终止，不再使用单个后端的 PASS 作为整个网络的结论。旧集群默认保留单一结果模式。原生代理和采用逐服判定的 BungeeCord 仅绑定本机。参见[两次往返示例](../../template/README.md#受控离场与跨服)。

## 等待和订阅

- `waitSpawn()` 可选，只能在第一步前声明一次。默认等待首次出生最多 60 秒，含连接重试。省略此行仍会等待首次出生。传送校正和重生不会重新执行场景。
- `waitReady()` 默认最多等 120 秒，精确匹配当前场景的字面系统消息 `E2E_READY:<场景名>`。在服务端调用 `sendReady(player)` 即可。进程 `ready`、动作栏和玩家聊天不能替代该通知。
- `waitMessage(text, timeoutMs = 10_000L, kind = McbotMessageKind.SYSTEM, contains = false)` 默认等字面系统消息全文，可选 `CHAT` 或 `ACTION_BAR`。子串匹配需显式设置 `contains = true`。匹配串应为 1 到 1024 个 UTF-8 字节的非空白文本。等待时限单位是毫秒，范围 1 到 86400000，实际时限还受场景剩余动作预算限制。
- 声明消息等待后，插件会在登录前检查消息能力，在出生后订阅当前连接。实时推送只统计收到与丢弃数量，不保存原始组件或记录正文。实际匹配通过 [mcbot 的 wait_message](https://mcbot.wcpe.top/ipc/messages) 完成，按角色、连接代次和出生轮次隔离。第一次等待从游标 0 回看，连续等待从上次命中之后查找。跟在动作之后的 `waitMessage`（中间可有屏障） 从动作前取得的连接游标开始，用于排除旧响应。
- 每次 registerChannel 先等待本地 payload 订阅确认，再声明服务端频道。不同频道可独立订阅。同一角色、连接代次、出生轮次和频道内禁止重复注册。sendPayload 后可用 waitPayload 消费早到响应，unregisterChannel 先撤销声明再取消监听。发送和显式匹配上限为 32767 字节，下行上限为 1 MiB，每份订阅保留 32 条。非标准 Base64、丢帧和队列溢出会终止该订阅的等待。客户端动作回执不能代替服务端效果。
- execCommand 复用 mc-testkit:cmd 的 E2E_CMD v2 授权协议，凭据由构建服务注入。按角色、连接代次和本进程唯一请求编号匹配，execCommands 顺序执行，首个拒绝或超时即停止，不重放。支持输出捕获的宿主可用 execCommand("list", expectedOutput = "DemoBot") 断言回执包含指定文本。Folia 反馈捕获降级时应改由桩核对实际执行。控制端日志不打印命令、凭据和回执原文。
- bot-command 使用两个独立角色，桩检查本轮身份、命令授权、实际执行顺序及余额。只有具备 OP 权限的角色能修改指定槽位。未执行、权限不符或仅发送聊天标记均无法满足这些条件。示例与回退入口见[模板](../../template/README.md)。
- 断线、等待中重生、取消、超时或历史淘汰会中止后续步骤。若收到 `MESSAGE_CURSOR_EXPIRED`，请减少消息洪峰或缩短回看距离。旧版仅可使用其具备的动作，缺失消息能力会在登录前报错。

## 安装与回退

默认从固定版本的 GitHub Release 取得对应系统和架构的程序，核对清单、校验文件、大小、SHA-256 与版本信息。在 Gradle 用户目录的 `caches/mc-testkit-jars/mcbot` 下按版本及平台缓存。缺失或损坏的缓存无法用于离线运行。Linux 冷下载和断网复用的验证方式见[正式制品验收](fr-37-mcbot-distribution.md)。

已经取得受信任的程序时，设置 `executable = file("tools/mcbot")`（Windows 使用对应的 exe）。本地覆盖优先，版本与平台不符时直接报错。自备路径由调用者负责来源与摘要校验，运行时还会核对程序报告的构建信息。纯原生消费路径不调用 npm 或脚本入口。

## 在本仓库运行真服验收

[单人模板对照](fr-37-example-bot-comparison.md)与[多角色屏障](fr-37-parallel-barriers.md)使用真实的 Gradle 任务。

### chat、look、moveTo 真服 Harness

仓库提供独立的 mcbot-actions 夹具，位于 src/test/fixtures/mcbot-actions。它由服务端 Harness 观察聊天、视角、位移和离场后写结果文件。控制端直接启动 mcbot IPC，客户端回执只用于推进步骤，不能代替服务端判定。

执行前准备环境变量 MC_TESTKIT_JAVA_HOME_17、MC_TESTKIT_JAVA_HOME_21、MC_TESTKIT_E2E_FOLIA_JAR、MC_TESTKIT_E2E_PAPER_JAR、MC_TESTKIT_ACTION_API_DIR_FOLIA、MC_TESTKIT_ACTION_API_DIR_PAPER 和 MCBOT_ACTION_BIN。

PowerShell 运行命令为 ./src/test/fixtures/mcbot-actions/verify-actions.ps1。脚本会移除 Node.js、npm、npx 和 Go 的执行路径，分别启动 Folia 1.20.1 和 Paper 1.21.1。两端都必须看到结果文件 status=PASS，并核对 chat=true、look=true、moved=true、quit=true。服务端桩会等待登录传送完成后再发送 E2E_READY，避免传送确认覆盖后续动作。

[独立消费工程](../../src/test/fixtures/mcbot/build.gradle.kts)直接加载当前工作树编译的插件，并将 harness-core 源码编入测试桩，无需发布插件。使用 JDK 17 启动 Gradle，指定 `MC_TESTKIT_JAVA_HOME_17` 和 `MC_TESTKIT_JAVA_HOME_21`，分别供 Java 17 和 Java 21 的后端使用。只在已接受相应使用条款的受控测试环境运行。

```sh
./gradlew pluginUnderTestMetadata --rerun-tasks --no-build-cache
./gradlew -p src/test/fixtures/mcbot e2eNativeProbeWithBot -Ptarget=paper --configuration-cache
./gradlew -p src/test/fixtures/mcbot e2eNativeProbeWithBot -Ptarget=folia --configuration-cache
```

可用 `-PtestPort` 指定空闲端口。固定版本可用 `-PmcbotVersion` 覆盖。可选环境变量 `NATIVE_PROBE_BIN` 指定 mcbot，`NATIVE_PROBE_API_DIR` 指定编译桩的 API 及依赖 jar 目录，`NATIVE_PROBE_TEMPLATE` 用于本机后端模板。已有后端可通过标准的 `MC_TESTKIT_E2E_PAPER_JAR` 或 `MC_TESTKIT_E2E_FOLIA_JAR` 提供。所有依赖就绪后可加 `--offline`。消费工程使用当前编译目录，验收期间不要清理或重编插件。

消费工程的结果在其自身的 `build/mc-testkit/results/native-probe.properties`。每轮检查结果文件时间、任务退出码、端口释放与进程收尾。运行前可从 PATH 移除 Node.js、npm、npx 与 Go。用 `-Pmode` 选择以下场景。

| 模式 | 预期服务端观测 |
| --- | --- |
| `matrix` | 指定 `-PpaperVersion`，验证版本、登录、系统就绪、槽位 5 上的唯一命令、依次收到同文动作栏和系统回执、槽位 6 离场。运行步骤见[直连版本表](mcbot-capabilities.md#paper-直连) |
| `no-bar` | 命令只回同文系统消息，等待动作栏超时，退出时仍在槽位 5，FAIL |
| `normal` / `delayed` | 入服时或延迟发送正确就绪标记。只执行一次命令，执行时槽位为 5，收到回复后切到 6 并离场，PASS |
| `no-ready` | 只有场景名不符的系统通知和同文动作栏，等待超时，命令数和最终槽位都为 0，FAIL |
| `stale` | 命令前发送旧回复，命令后只有同文动作栏，最终停在槽位 5，FAIL |
| `missing` / `silent` / `wrong` | 分别省略切槽、跳过命令或使用错误玩家，FAIL |
| `basic` | 兼容仅执行动作的旧程序，可搭配 `-PmcbotVersion=v0.34.0`，执行时和离场时槽位均为 5，PASS |
