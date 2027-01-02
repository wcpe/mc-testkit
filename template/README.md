# mc-testkit 消费模板

复制一份干净的 `template/` 到空目录，进入副本根目录。它是使用已发布编排插件的独立 Gradle 工程。默认运行 Kotlin + mcbot，无需 Node.js、npm、Go 或全局安装 mcbot。只跑这条路径可以不复制 `bot/`。此默认值只适用于本示例，旧工程仍默认使用 Mineflayer。


## 快速运行

1. 安装 JDK 17，将 `JAVA_HOME` 指向该 JDK。示例桩使用 Kotlin 1.9.25 和 JDK 17 工具链。Wrapper 在 `harness/` 下，命令从副本根目录执行。
2. 选择后端并设置对应的环境变量。默认 Paper 需要另备 Java 21。首次运行需要联网下载 Gradle 8.9、编译依赖、服务端和 mcbot。也可按下文预置文件。
3. Linux 上部分服务端（如 Folia 1.20.1）启动时会加载 Java AWT。若 `libawt_xawt.so` 报缺少 `libXext.so.6` 等库，请检查完整 Java 运行环境的系统依赖。无需启动桌面或真实游戏客户端。
4. 仅在已接受 Minecraft 服务端条款的隔离测试环境运行。[默认服务端模板](server/server.properties)只监听本机。端口占用时加 `-PtestPort=25585`。每次执行一个场景。

| 参数 | 真服与协议号 | 环境变量，值为 Java 安装目录 |
| --- | --- | --- |
| `-Ptarget=paper`（默认） | Paper 1.21.1，767 | `MC_TESTKIT_JAVA_HOME_21` |
| `-Ptarget=folia` | Folia 1.20.1，763 | `MC_TESTKIT_JAVA_HOME_17`，可与 `JAVA_HOME` 相同 |

Windows PowerShell（示例采用已有的 `JAVA_HOME` 和 `JAVA21_HOME`）运行以下命令。

```powershell
$env:MC_TESTKIT_JAVA_HOME_17 = $env:JAVA_HOME
$env:MC_TESTKIT_JAVA_HOME_21 = $env:JAVA21_HOME
.\harness\gradlew.bat e2eExampleBotWithBot
.\harness\gradlew.bat e2eMultiBotWithBot
```

Linux 使用同样的两个任务。

```sh
export MC_TESTKIT_JAVA_HOME_17="$JAVA_HOME"
export MC_TESTKIT_JAVA_HOME_21="$JAVA21_HOME"
sh harness/gradlew e2eExampleBotWithBot
sh harness/gradlew e2eMultiBotWithBot
```

只有 JDK 17 时，两条命令均加 `-Ptarget=folia`。也可先执行 `sh harness/gradlew :harness:test` 单独检查桩。示例的被测插件就是桩自身，[构建脚本](build.gradle.kts)用 `pluginUnderTest(from = harnessJar)` 建立任务依赖，不需要手工复制 jar。

| 场景 | 由服务端检查的事实 | 本轮结果，位于 `build/mc-testkit/results/` |
| --- | --- | --- |
| example-bot | 同一位 ExampleBot 收到业务就绪信号后发送指定聊天 | `example-bot.properties` 的 `status=PASS`、`player=ExampleBot` 和 `chat=mc-testkit example bot says hello` |
| multi-bot | Admin、Target、Observer 分别切到槽位 1、2、3，全员共同在线至少 15 秒后逐一退出 | `multi-bot.properties` 的 `status=PASS`、`onlineMs`、`actions` 和三份一致的名单。另核对 `multi-bot.departures` 每人一行 |

多角色共用一个进程。加 `-Pprofile=trio` 改用 P1、P2、P3 三名同质玩家。任一角色失败都使本轮失败。每次保存本轮证据后再切换运行时。缺少新结果、客户端自报成功或旧文件残留都不能判 PASS。

### Kotlin 原生 example-bot

业务步骤位于 [构建脚本](build.gradle.kts) 的 `scenario("example-bot")` 中。下面的片段可放入已有的 `bot { }`，运行时会先等待出生，再等本连接收到桩的业务就绪消息。

```kotlin
mcbot {
    version = "v0.38.1"
    waitSpawn()
    waitReady()
    chat("mc-testkit example bot says hello")
}
```

## 受控离场与跨服

基础直连模板继续使用已发布的插件 0.30.0。网络例子单独在 [network.gradle.kts](network.gradle.kts) 声明，使用本地含新增 DSL 的插件源码。发布前不要仅用 0.30.0 运行网络例子。以下命令从仓库根目录执行，先按上文设置 Java 环境。Windows 可将 ./gradlew 换成 .\gradlew.bat。

~~~sh
./gradlew -p template --include-build "$PWD" -Pnetwork=true -Ptarget=folia e2eQuitReconnectWithBot
./gradlew -p template --include-build "$PWD" -Pnetwork=true -Ptarget=paper e2eCrossServerCluster
./gradlew -p template --include-build "$PWD" -Pnetwork=true -Ptarget=paper -Pruntime=mineflayer e2eCrossServerCluster
~~~

- 默认 mcbot v0.38.1。受控离场设置 30.5 秒延迟，服务端用单调时钟检查实际离场至少 30 秒，并验证同一身份重进与新连接的业务消息。旧脚本路径仍由 Mineflayer 内核控制离场。重连示例的结果只提供 `sameIdentity=true`，身份比对在服务端进行，读取旧版 `uuid` 字段的脚本需改用该标志。
- 跨服示例需要本机 BungeeCord，已在 build 2104 验收。可用 MC_TESTKIT_E2E_BUNGEECORD_JAR 指向可信的本地程序，设置 MC_TESTKIT_JAVA_HOME_17。测试使用三个连续端口，可用 -PtestPort 设置首个端口。代理只监听回环地址。依次访问 hub、game、hub、game、hub，每次切换到对应快捷栏并由服务端命令读取。通过后端发送标准 Connect 消息，不依赖代理命令模块。
- 结果目录 build/mc-testkit/results/cluster-cross-server 包含 hub.properties 和 game.properties。前者应有第 1、3、5 次访问，后者有第 2、4 次。两个文件都要通过。结果保留原有的 `backendName` 字段，`backend` 与它一致。目标服缺失、错误身份、错槽、重复访问或提前离场均不能判成功。其他使用单一结果文件的集群无需改动。

## 网络取证

[独立取证工程](forensics/README.md)提供 Kotlin IPC 和 Mineflayer 两种驱动。经 BungeeCord 重连后，由独立观察插件验证 24 条 1 KiB 消息和一条 24 KiB 消息。仅汇总频道、长度、序号及完整摘要。该工程独立运行，通用业务桩无需登记新场景。

## 故障接管

仅在隔离测试目录和已接受相应条款的本地服务端上运行。任务会模拟默认后端崩溃，**不会执行该后端的关服钩子**。请勿指向需要保留数据的世界、常驻后端或外部服务。本例只验证 BungeeCord 回退和存活服动作，业务数据恢复与租约过期需由消费方另加服务端断言。

使用包含 `expectBackendExit` 的本地插件源码，现有插件 0.32.0 尚无该接口。按[网络示例](#受控离场与跨服)配置 Java 与 BungeeCord，选择两个 Paper 1.21.1 或两个 Folia 1.20.1 后端。每次仅运行一组，复用同一组端口前先确认上轮已收尾。以下命令从仓库根目录执行。

~~~sh
./gradlew -p template --include-build "$PWD" -Pnetwork=true -Ptarget=paper e2eCrashTakeoverCluster
./gradlew -p template --include-build "$PWD" -Pnetwork=true -Ptarget=paper -Pruntime=mineflayer e2eCrashTakeoverCluster
~~~

改用 `-Ptarget=folia` 可以复验 Folia。原生驱动无需 Node.js，Mineflayer 对照需要 Node.js 与 npm。两种驱动共用同一份桩和身份。

1. `hub` 和 `game` 的桩均完成初始化后，框架为 `hub` 建立一次性故障许可。只有计划内的玩家在默认服选中槽 2，执行 `/kitfailover`，且许可匹配当前测试 JVM 时，默认服才会以 70 退出。
2. 代理可保持上游连接直接回退，也可能断开连接。mcbot 仅在核对默认服退出后尝试一次同身份重连。两种驱动都必须收到存活服的专属就绪信号，再切到槽 6 并执行 `/kitrecover`。存活服核对独立的离线身份与实际槽位。
3. 检查 `build/mc-testkit/results/cluster-crash-takeover/` 下的 `hub.fault`、`hub.exit`（`exitCode=70`）和 `game.properties`（`status=PASS`、`backendName=game`、`sameIdentity=true`、`heldSlot=6`、`commands=1`）。主服不写业务结论。存活服提前写出结果时，默认服拒绝触发故障。下一轮会清除旧记录。

用 `-PrecoveryMode=reject` 让存活服明确拒绝并写出 FAIL。`-PrecoveryMode=unavailable` 仅从本轮代理的回退路由移除备用服，保持备用 JVM 运行，模拟无可用后端。`-PrecoveryMode=timeout` 保留连接但不发存活服就绪信号。三种反例都应失败。验证取消时，可在最后一种模式下等玩家进入存活服后中断本轮等待，核对三个端口和进程台账。

## 插件频道和命令示例

以下命令从仓库根目录运行，使用正式桩库 0.5.1。已发布的 0.5.0 桩库在 Folia 上可能拒绝命令反馈发送器。

~~~sh
./gradlew -p template e2ePluginPayloadWithBot -Ptarget=folia
./gradlew -p template e2eExecCommandDemoWithBot -Ptarget=paper
./gradlew -p template e2eBotCommandWithBot -Ptarget=folia
~~~

三组命令可加 -Pruntime=mineflayer 做同场景对照。纯 Kotlin 路径保持 -Pruntime=mcbot。两种驱动均需独立的本轮服务端结果。插件消息例子按次序交换两组不同字节并等待服务端注销通知。命令示例依次开户、增加 5、扣除 2。双人示例只给 KitAdmin 原版 OP，KitGuest 保持普通身份，服务端核验每位玩家的许可请求、实际执行顺序、余额和玩家命令产生的槽位变化。

插件消息场景使用 `registerChannel`、`sendPayload`、`waitPayload` 和 `unregisterChannel`。这组 API 需要包含 IPC payload 能力的 mc-testkit 与 mcbot 正式版本，仓库内的 `src/test/fixtures/mcbot-payload` 提供 Paper/Folia 服务端验收夹具。显式选择旧版 mcbot `v0.35.0` 会在能力预检阶段明确拒绝该场景。

console 命令场景使用 `execCommand` 或按顺序使用 `execCommands`。命令令牌由 mc-testkit 运行时注入，消费方不需要也不应该读取令牌。仓库内的 `src/test/fixtures/mcbot-command` 在 Paper/Folia 上用服务端世界规则变化判定命令确实生效。

## 固定版本、安装与离线复跑

- [插件版本](build.gradle.kts)固定为 `0.30.0`，[桩依赖](harness/build.gradle.kts)固定为 `top.wcpe.mc:harness-core:0.5.1`。模板自带 [插件仓库配置](settings.gradle.kts)。0.5.1 已包含 Folia 控制台分派兼容修复。
- 默认 `-PmcbotVersion=v0.38.1`，内含 mcproto v0.17.2。插件按本机系统和架构从 [mcbot Release](https://github.com/wcpe/mcbot/releases/tag/v0.38.1) 获取程序，校验清单、大小、SHA-256、版本和平台。热缓存位于 Gradle 用户目录的 `caches/mc-testkit-jars/mcbot/<版本>/<平台>/`，包含程序、`manifest.json` 和 `checksums.txt`。启动日志显示实际来源和版本。
- 自备程序可传 `-PmcbotBin=tools/mcbot`，Windows 传 `-PmcbotBin=tools/mcbot.exe`。路径相对于副本根目录或使用绝对路径。自行核对可信发布的校验文件，Linux 赋予执行权限。覆盖优先于缓存和下载，版本、平台不符会停止。不要把程序、缓存、结果、账号或凭据提交进项目。
- 离线前在同系统、同架构、同 Gradle 用户目录在线运行各目标场景，保留 Wrapper、编译依赖与 mcbot 缓存。如需离线跑桩单测，还要先联网运行一次 `:harness:test` 以缓存测试依赖。也可通过本地路径提供 mcbot。用 `MC_TESTKIT_E2E_PAPER_JAR` 或 `MC_TESTKIT_E2E_FOLIA_JAR` 指向对应的可启动服务端 jar，避免启动时查询下载源。
- Paperclip 初次启动还会准备原版服务端。可将已验证的对应版本文件放在副本的 `server/cache/`，文件名按该 jar 的 `META-INF/download-context`，例如 `mojang_1.21.1.jar`。也可用 `-PserverFiles=目录` 整体替换 [server](server/) 模板，保留回环监听配置。Gradle 的 `--offline` 约束依赖获取，无法限制第三方服务器和插件自己的网络请求。在隔离网络中复跑时，使用独立预热的 Gradle 用户目录，避免与其他网络中的守护进程争用缓存锁。

```sh
sh harness/gradlew e2eExampleBotWithBot --offline -PmcbotVersion=v0.38.1
sh harness/gradlew e2eMultiBotWithBot --offline -PmcbotVersion=v0.38.1 -PmcbotBin=tools/mcbot
```

## 能力诊断

插件会在连接前按场景动作预检协议和能力，出生后再核对连接能力。也可直接调用自备或已校验缓存中的程序。将下面的路径换成本机程序，Folia 使用 763。

```sh
./tools/mcbot version --json
./tools/mcbot capabilities --json --protocol 767 --require wait_message,chat,command,switch_item
```

检查实际版本、`ipc_version=1`、`protocol_supported=true` 和命令退出码。离线检查时 `session_ready=false` 正常。v0.38.1 声明 54 个稳定协议，覆盖 Java 1.7.2 到 26.4.1。插件仍按[直连版本表](../docs/specs/mcbot-capabilities.md#paper-直连)校验后端。这里仅对照表内两个直连后端，不推断其余协议、代理、跨服、压测、重连、模组握手或 GUI 等价。真实客户端 Driver 如 Calcite 需要单独安装客户端、对应 Java、图形环境及驱动自身依赖。使用其 Node.js 入口时仍需 Node.js。

| 现象 | 检查位置和处理 |
| --- | --- |
| 进程已报 `ready` 但没有玩家 | 这只表示 IPC 已启动。检查后端 Java、端口、协议和登录错误，`waitSpawn()` 等待本连接首次出生。 |
| 已出生但 `waitReady()` 超时 | 核对桩已加载、场景名和当前连接收到的完整系统消息 `E2E_READY:<场景名>`。多角色还要匹配本人的 `MULTI_READY:<玩家名>`。 |
| `ACTION_UNSUPPORTED` 或消息能力缺失 | v0.34.0 缺少 `wait_message`。恢复 v0.38.1 并检查是否仍传了旧的 `mcbotBin`。 |
| 离线缺件、摘要异常或版本不符 | 核对实际 Gradle 用户目录、程序来源、平台、版本和服务端原版缓存。联网修复目标版本缓存或指定可信本地文件。 |
| 某角色提前退出、报到或退出超时 | 按本轮结果的 `message`、`actions`、`joinedBots`、`departedBots` 定位角色，再查 bot 日志、后端日志和进程台账。 |

## 对照和回退到 Mineflayer

1. 保留现有工程的 DSL、JS 脚本、锁文件与配套的桩。在本模板中准备 Node.js 和 npm（建议 Node.js 22 或 24），保留 `bot/` 和 [目录设置](gradle.properties)。如需配置作用域，在 `bot/.npmrc` 中写入 `@wcpe:registry=https://maven.wcpe.top/repository/npm-release/`。无需全局 npm 包。
2. 对上述两个任务分别加 `-Pruntime=mineflayer`，保持后端、角色与槽位相同。Gradle 在本地安装 JS 依赖。移除该参数即可恢复原生路径。双实现只对照单人聊天和多角色动作、在线、离场。
3. 旧工程不必复制本模板根部的构建文件。若已改用 mcbot，回退时恢复原来的 `bot { username = …; action = … }`、机器人目录与相匹配的桩和脚本，移除原生专用的步骤和屏障，再跑原任务。新多角色桩要求 `/kitcheckin` 和主动离场，不能单独搭配旧版只等待 READY 的 JS。
4. 升级时单独修改一个版本，先跑能力检查，再跑两条场景并核对结果和进程收尾。失败时恢复已验证的插件、桩、mcbot 及其缓存组合。不要仅把消息场景的 mcbot 降为 v0.34.0。

## 目录结构

```
template/
  settings.gradle.kts     # 插件仓库和桩子工程
  build.gradle.kts        # 独立消费工程与两种驱动
  gradle.properties       # 兼容 JS 的机器人目录
  server/                 # 仅在本机监听的服务端模板
  harness/        # 服务端桩插件骨架（Kotlin，框架无关的 Bukkit/Paper 插件）
    build.gradle.kts            # 独立 Gradle 子工程（paper-api compileOnly）
    settings.gradle.kts
    src/main/kotlin/com/example/e2e/
      McTestkitE2eHarnessPlugin.kt  # 桩主体：入服派发场景、发控制消息、写结果文件、收尾关服
      HarnessConfig.kt              # 读 config.yml 的场景配置（纯数据）
      ScenarioName.kt               # 场景枚举（内置 smoke / example-bot / cross-server / continuous-stress / multi-bot / crash-takeover / quit-reconnect / serve 空闲）
      BotRoster.kt                  # 压测名单与上报
      MultiBotWindow.kt             # 多角色报到、在线计时和离场
    src/main/resources/
      plugin.yml                    # 桩插件描述
      config.yml                    # 桩自身配置（场景名 / 结果文件 / 超时）
  bot/            # 可选的 Mineflayer 驱动，内核来自 @wcpe/mc-testkit-bot
    package.json                 # Mineflayer、共享机器人内核和静态检查工具
    .eslintrc.json / .prettierrc.json
    src/
      connectAndWait.js          # 入口：探测端口 → 登录 → 按 action 分发场景 → 等结果；集中读环境变量
      scenarios/exampleBot.js    # 机器人驱动示例（同目录还有 crossServerBot / continuousStress / multiBot / crashTakeover / execCommandDemo）
      scenarios/execCommandDemo.js  # 示范 execCommand：以服务端 console 身份执行命令（FR-31，不需 bot 有 OP）
      scenarios/quitReconnect.js # 受控重连示例：quit → 离场 ≥30s → 同身份重进（桩侧三态观测判定）
  README.md       # 本文件
```

## 它与 mc-testkit 的契约对齐

模板与 mc-testkit 编排之间靠三件**已冻结的契约**对接（详见 mc-testkit 的 `docs/API.md`）：

1. **结果文件**：桩把结论写成 `<scenario>.properties`，键 `status`（`PASS`/`FAIL`）+ `message`。编排的 verify 任务**只认这个文件**判定。写出逻辑在 `harness-core` 的 `McTestkitResultWriter` 中。
2. **控制协议**：桩经聊天通道向机器人发 `E2E_READY:<scenario>` 等消息（载荷走 `:` 后缀）。见桩里的 `sendControlMessage`、Kotlin 的 `waitReady()` 和 JS 内核的 `lib/messages.js`。接管示例使用场景专属命令，旧的聊天标记不能触发退出或作为通过依据。
3. **环境变量**：Mineflayer 的连接 / 超时等参数以 `MC_TESTKIT_E2E_BOT_` 为前缀（如 `MC_TESTKIT_E2E_BOT_HOST` / `_PORT` / `_USERNAME` / `_VERSION` / `_CONNECT_TIMEOUT_MS` / `_RETRY_DELAY_MS` / `_READY_TIMEOUT_MS` / `_RECONNECT_DELAY_MS`）。由编排在启动机器人时注入。见 `connectAndWait.js`。

> 这些名字是 mc-testkit 的冻结契约，**不要在模板里改名**，否则编排与桩 / 机器人对不上。改场景逻辑、加新场景是自由的；改协议 / 结果文件键 / env 名不是。

---

## 在已有插件工程扩展示例

### 1. 拷贝

可按需把 `harness/` 和 `bot/` 放进已有工程。下例使用根目录下的 `harness/` 子工程和 `bot/`，已在 settings 中配置插件仓库并加入 `include("harness")`，在 gradle.properties 中设置 `mcTestkit.botDir=bot`。

- 改 `harness/` 的包名 `com.example.e2e` 为你自己的包名，同步改 `plugin.yml` 的 `main`、`build.gradle.kts` 的 `group`。
- 改 `harness/build.gradle.kts` 与 `plugin.yml` 里的 `paper-api` / `api-version` 到你后端的 Minecraft 版本（编译依赖默认 1.20.1，桩默认不声明 api-version）。
- 桩若需读被测插件的 API：在 `plugin.yml` 的 `depend` 里加上你的插件名，并在 `harness/build.gradle.kts` 加 `compileOnly(...)` 依赖。

### 2. 在 `mcTestkit { }` 里声明场景

在你的主工程 `build.gradle.kts` 应用 mc-testkit 并声明拓扑与场景（场景 `action` 必须与下面桩 / 机器人侧的场景 id 一致）：

```kotlin
plugins {
    id("top.wcpe.mc-testkit") version "0.30.0"
}

evaluationDependsOn(":harness")
val probeJar = project(":harness").tasks.named<Jar>("jar")

mcTestkit {
    backend("s1") {
        platform = paper
        version = "1.20.1"
    }
    dependencies { pluginUnderTest(from = probeJar) }
    scenario("smoke") { backend = "s1" }
    scenario("example-bot") {
        backend = "s1"
        bot {
            username = "ExampleBot"
            action = "example-bot"     // 与 ScenarioName.EXAMPLE_BOT.id / 机器人分发表一致
        }
    }
}
```

### 3. 加你自己的场景

一个新场景要在**三处**用同一个 id 登记：

1. **桩**：在 `ScenarioName.kt` 加枚举项 → 在 `McTestkitE2eHarnessPlugin.dispatchScenario` 加分支，写「装备玩家 + 发 `E2E_READY` + 判定写结果文件」逻辑。
2. Kotlin 路径直接在 `mcbot { }` 写步骤。Mineflayer 路径在 `bot/src/scenarios/` 加驱动文件（参照 `exampleBot.js`），并在 `connectAndWait.js` 登记。
3. **编排**：在 `mcTestkit { }` 加一个 `scenario("...") { ... }`。

> 判 PASS/FAIL 始终是**桩**的职责（写结果文件）；机器人只负责「像玩家一样操作」。单人示例检查当前玩家发送的指定聊天，多人示例检查本轮名单与在线情况，压测示例额外检查每人的汇总。真实场景还应由桩核对业务状态。受控重连依赖共享内核 0.4.0。

### 4. 跑

由 mc-testkit 生成的任务驱动（任务名见 mc-testkit `docs/API.md §3.2`），例如：

```bash
./gradlew e2eSmoke               # 烟雾场景
./gradlew e2eExampleBotWithBot   # 启动机器人 + 验证
```

只有 Mineflayer 需要 `npmInstallE2eBot` 自动安装脚本依赖。本地单独调试机器人：

```bash
cd bot
npm install
MC_TESTKIT_E2E_BOT_ACTION=example-bot \
MC_TESTKIT_E2E_BOT_HOST=localhost \
MC_TESTKIT_E2E_BOT_PORT=25565 \
npm run connect-and-wait
```

---

## 本地自检

- **机器人**：`cd bot && npm install && npm run lint`（eslint）+ `npm run format`（prettier）。
- **桩**：`cd harness && sh gradlew test`（独立编译和单测，首次需联网拉取依赖）。

---

## 注意

- 运行期产物（`node_modules/`、`run/`、`*.log`、结果文件目录）应被你项目的 `.gitignore` 排除，不要入库。
- 桩的 `config.yml` 由编排在 prepare 阶段覆盖写入（场景名、结果文件路径）；仓库里这份只是默认占位与字段说明。
- 模板刻意做到最薄：示例机器人不点 GUI、不断言背包，避免把任何业务玩法固化进骨架。窗口点击 / 背包断言等辅助按你的真实场景自行补。
- 桩骨架已**兼容 Folia**：`plugin.yml` 声明 `folia-supported: true`（否则 Folia 拒绝加载插件），运行期探测到 Folia 时改用 `GlobalRegionScheduler` 调度（否则用 Bukkit 调度器），同一份桩可直接用于 Paper 或 Folia 后端、无需改代码（用反射调用，不引入对 Folia 专有 API 的编译依赖）。仅在 Paper 上跑可删 `folia-supported`（Paper 忽略它）。
- **持久手测 serve 空闲场景**（`ScenarioName.SERVE`，持久手测 serve）：mc-testkit 的 `serve<Key>` 任务（起拓扑挂住供真人客户端手测）经保留场景 id `__mc_testkit_serve__` 下发，桩据此**空闲**——不驱动任何场景、不挂超时、不写结果、不关服。这是 serve 模式的对接点，**不要删**（删了 serve 起服后桩会默认跑 `smoke` 把服务端关掉）；它不是业务场景，无需为它写 bot。
- **执行服务端命令**（FR-31）使用带授权的插件频道。命令输出取决于宿主的反馈捕获能力，不能作为业务断言。参考可独立执行的 exec-command-demo 和 bot-command 示例。
- **受控重连（quit → 离场 N 秒 → 同身份重进）**：`bot/src/scenarios/quitReconnect.js` + 桩侧 `QUIT_RECONNECT` 分支演示完整范式——bot 用 `reconnectOnDisconnect({ delayMs })` 向内核逐次指定**客户端重连等待**下界（自客户端 end 事件起计；服务端实际离场时长以桩侧观测为准——经代理时后端判离线可能晚于客户端断开），桩侧用三态状态机观测判定：首进采样登记身份 → quit 瞬间记时并挂**离场期中段采样**（`runLater`，窗口过半时查该身份是否仍离线）→ 重进终采比对 UUID（同身份）并断言实际离场窗口 ≥ 场景约定下界。会话租约 TTL、离场清场、重进恢复类业务把三态采样点的读取替换为自己的插件内部状态即可——**注意**：中段采样由服务端 tick 排程，低 TPS 时可能晚于重进（此时明细记 online 且不代表提前重连），一旦把该采样换成业务读取就必须把它纳入判定并处理这一退化情形，否则「样例通过」不等于「离场期状态被验证过」。进程级缺省延迟可用契约 env `MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS` 覆盖（缺省 3000，合法区间为整数毫秒 [0, 2147483647]，越界或带单位等非整串整数回落缺省，崩溃接管语义不变）；**注意 bot 包须 ≥ 0.4.0**——旧版内核不认识 `delayMs`，会按 3 秒缺省重连，桩侧会以「离场窗口不足」如实判负。
