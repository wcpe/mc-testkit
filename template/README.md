# mc-testkit 脚手架模板（`template/`）

这是 [mc-testkit](../README.md) 提供的**照抄脚手架**：把它整个拷进你的插件仓库，改几处场景代码，就有了一套「服务端桩插件 + Mineflayer 机器人」的 E2E 骨架，配合 mc-testkit 的 `mcTestkit { }` 编排即可在真实「代理 + 后端」上跑端到端测试。纯 JVM 消费方也可以保留同一份 harness，改用 `bot { mcbot { ... } }` 走原生 Kotlin IPC。

> **它是拷贝物，不是依赖。** 模板不会被 mc-testkit 插件在运行期依赖、不进插件构建产物、也不会被加进 mc-testkit 的 `settings.gradle.kts`（架构不变量）。你把它拷走后，它就完全归你的项目所有，按需自由分叉。
>
> **协议胶水来自共享构件（共享胶水构件，ADR-0014 取代 ADR-0002）**：桩侧依赖 `harness-core`（`top.wcpe.mc:harness-core:0.5.0`，Maven / maven.wcpe.top——`build.gradle.kts` 已配好该仓库；**Java 8 字节码**，`plugin.yml` 不写 `api-version`，兼容 Paper 1.7.10–1.21），机器人侧依赖 `@wcpe/mc-testkit-bot`（npm，maven.wcpe.top/npm/npm-release/）。你只需写业务场景，协议层随构件升级。
>
> **仅 Mineflayer 路径需要先声明 npm 源作用域**，否则 `npm install` 会去公共 registry 找并报 404。在消费方项目根（或本机 `~/.npmrc`）加一行：
>
> ```
> @wcpe:registry=https://maven.wcpe.top/repository/npm-release/
> ```
>
> 该包**匿名可读**，公开源不需要凭据；只有 `npm publish` 才需要账号。若本机 `~/.npmrc` 里残留了过期的 `_authToken`，反而会让安装报 401 —— 删掉那一行即可。

---

## 目录结构

```
template/
  harness/        # 服务端桩插件骨架（Kotlin，框架无关的 Bukkit/Paper 插件）
    build.gradle.kts            # 独立 Gradle 子工程（paper-api compileOnly）
    settings.gradle.kts
    src/main/kotlin/com/example/e2e/
      McTestkitE2eHarnessPlugin.kt  # 桩主体：入服派发场景、发控制消息、写结果文件、收尾关服
      HarnessConfig.kt              # 读 config.yml 的场景配置（纯数据）
      ScenarioName.kt               # 场景枚举（内置 smoke / example-bot / cross-server / continuous-stress / multi-bot / crash-takeover / quit-reconnect / serve 空闲）
      ScenarioResultWriter.kt       # 把 PASS/FAIL 写成 <scenario>.properties（测试结论真源）
    src/main/resources/
      plugin.yml                    # 桩插件描述
      config.yml                    # 桩自身配置（场景名 / 结果文件 / 超时）
  bot/            # mineflayer 机器人内核（Node ≥ 18）
    package.json                 # 依赖 mineflayer；devDep eslint/prettier
    .eslintrc.json / .prettierrc.json
    src/
      connectAndWait.js          # 入口：探测端口 → 登录 → 按 action 分发场景 → 等结果；集中读环境变量
      lib/{env,messages,normalize}.js  # 环境变量读取 / 消息等待 / 文本归一（纯函数）
      scenarios/exampleBot.js    # 机器人驱动示例（同目录还有 crossServerBot / continuousStress / multiBot / crashTakeover / execCommandDemo）
      scenarios/execCommandDemo.js  # 示范 execCommand：以服务端 console 身份执行命令（FR-31，不需 bot 有 OP）
      scenarios/quitReconnect.js # 受控重连示例：quit → 离场 ≥30s → 同身份重进（桩侧三态观测判定）
  README.md       # 本文件
```

### Kotlin 原生 example-bot

同一服务端 harness 可以用 Kotlin 控制 mcbot 执行 example-bot。它复用场景 id、玩家身份、`E2E_READY` 和服务端结果文件，消费方不需要安装 Node.js。

```kotlin
scenario("example-bot") {
    backend = "s1"
    bot {
        username = "ExampleBot"
        mcbot {
            waitReady(timeoutMs = 8_000L)
            chat("mc-testkit example bot says hello")
        }
    }
}
```

`template/bot` 仍然是 Mineflayer 的兼容基线。迁移时先用同一 Harness 对照两种运行时，再按消费方场景逐项替换。完整正负例和 Paper/Folia 真服入口见 [example-bot 双运行时对照](../docs/specs/fr-37-example-bot-comparison.md)。

---

## 它与 mc-testkit 的契约对齐

模板与 mc-testkit 编排之间靠三件**已冻结的契约**对接（详见 mc-testkit 的 `docs/API.md`）：

1. **结果文件**：桩把结论写成 `<scenario>.properties`，键 `status`（`PASS`/`FAIL`）+ `message`。编排的 verify 任务**只认这个文件**判定。见 `ScenarioResultWriter.kt`。
2. **控制协议**：桩经聊天通道向机器人发 `E2E_READY:<scenario>` 等消息（载荷走 `:` 后缀）。见桩里的 `sendControlMessage` 与机器人 `lib/messages.js`。跨服 / 崩溃接管示例还另用 **template 约定标记**（`E2E_CLUSTER_ARRIVED` 到达确认、`E2E_TRIGGER_CRASH` 触发默认后端模拟宕机）——属示例约定、**非冻结契约**，消费方可按业务替换。
3. **环境变量**：机器人连接 / 超时等参数以 `MC_TESTKIT_E2E_BOT_` 为前缀（如 `MC_TESTKIT_E2E_BOT_HOST` / `_PORT` / `_USERNAME` / `_VERSION` / `_CONNECT_TIMEOUT_MS` / `_RETRY_DELAY_MS` / `_READY_TIMEOUT_MS` / `_RECONNECT_DELAY_MS`）。由编排在启动机器人时注入。见 `connectAndWait.js`。

> 这些名字是 mc-testkit 的冻结契约，**不要在模板里改名**，否则编排与桩 / 机器人对不上。改场景逻辑、加新场景是自由的；改协议 / 结果文件键 / env 名不是。

---

## 怎么用（四步接线）

### 1. 拷贝

把整个 `template/` 目录拷进你的插件仓库（例如改名为 `e2e/`），然后：

- 改 `harness/` 的包名 `com.example.e2e` 为你自己的包名，同步改 `plugin.yml` 的 `main`、`build.gradle.kts` 的 `group`。
- 改 `harness/build.gradle.kts` 与 `plugin.yml` 里的 `paper-api` / `api-version` 到你后端的 Minecraft 版本（默认 `1.20.1` / `'1.20'`）。
- 桩若需读被测插件的 API：在 `plugin.yml` 的 `depend` 里加上你的插件名，并在 `harness/build.gradle.kts` 加 `compileOnly(...)` 依赖。

### 2. 在 `mcTestkit { }` 里声明场景

在你的主工程 `build.gradle.kts` 应用 mc-testkit 并声明拓扑与场景（场景 `action` 必须与下面桩 / 机器人侧的场景 id 一致）：

```kotlin
plugins {
    id("top.wcpe.mc-testkit")
}

mcTestkit {
    backend("s1") { platform = paper; version = "1.20.1" }
    scenario("smoke")                  // 无机器人：仅校验桩就绪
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
2. **机器人**：在 `bot/src/scenarios/` 加驱动文件（参照 `exampleBot.js`）→ 在 `connectAndWait.js` 的 `scenarioRunner()` 分发表加一个 `case`。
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
- **桩**：`cd harness && ./gradlew compileKotlin`（独立编译，首次需联网拉 paper-api）。

---

## 注意

- 运行期产物（`node_modules/`、`run/`、`*.log`、结果文件目录）应被你项目的 `.gitignore` 排除，不要入库。
- 桩的 `config.yml` 由编排在 prepare 阶段覆盖写入（场景名、结果文件路径）；仓库里这份只是默认占位与字段说明。
- 模板刻意做到最薄：示例机器人不点 GUI、不断言背包，避免把任何业务玩法固化进骨架。窗口点击 / 背包断言等辅助按你的真实场景自行补。
- 桩骨架已**兼容 Folia**：`plugin.yml` 声明 `folia-supported: true`（否则 Folia 拒绝加载插件），运行期探测到 Folia 时改用 `GlobalRegionScheduler` 调度（否则用 Bukkit 调度器），同一份桩可直接用于 Paper 或 Folia 后端、无需改代码（用反射调用，不引入对 Folia 专有 API 的编译依赖）。仅在 Paper 上跑可删 `folia-supported`（Paper 忽略它）。
- **持久手测 serve 空闲场景**（`ScenarioName.SERVE`，持久手测 serve）：mc-testkit 的 `serve<Key>` 任务（起拓扑挂住供真人客户端手测）经保留场景 id `__mc_testkit_serve__` 下发，桩据此**空闲**——不驱动任何场景、不挂超时、不写结果、不关服。这是 serve 模式的对接点，**不要删**（删了 serve 起服后桩会默认跑 `smoke` 把服务端关掉）；它不是业务场景，无需为它写 bot。
- **执行服务端命令**（FR-31）：`execCommand(bot, 'time set day')` 走**插件消息 console 通道**，服务端以 console 身份执行，**不需要 bot 有 OP**；`await` 后直接判 `result.ok`，不会 reject。**它拿不到命令的业务输出**——`ok` 只表示「命令被服务端接受并执行」，`output` 是执行结果说明（未被接受的原因 / 抛出的异常）。要看执行效果，用服务端断言或由桩在命令后检查世界状态；实际输出仍在服务端控制台日志里。反过来，`bot.chat('/time set day')` 走玩家权限路径，**必须** `bot { op = true }`，但正因如此才会真的过一遍被测插件的命令拦截与权限校验。示范见 `bot/src/scenarios/execCommandDemo.js`（action `exec-command-demo`，需照第 3 节在桩侧与编排侧同步登记同一个 id 才能真正跑起来）。
- **受控重连（quit → 离场 N 秒 → 同身份重进）**：`bot/src/scenarios/quitReconnect.js` + 桩侧 `QUIT_RECONNECT` 分支演示完整范式——bot 用 `reconnectOnDisconnect({ delayMs })` 向内核逐次指定**客户端重连等待**下界（自客户端 end 事件起计；服务端实际离场时长以桩侧观测为准——经代理时后端判离线可能晚于客户端断开），桩侧用三态状态机观测判定：首进采样登记身份 → quit 瞬间记时并挂**离场期中段采样**（`runLater`，窗口过半时查该身份是否仍离线）→ 重进终采比对 UUID（同身份）并断言实际离场窗口 ≥ 场景约定下界。会话租约 TTL、离场清场、重进恢复类业务把三态采样点的读取替换为自己的插件内部状态即可——**注意**：中段采样由服务端 tick 排程，低 TPS 时可能晚于重进（此时明细记 online 且不代表提前重连），一旦把该采样换成业务读取就必须把它纳入判定并处理这一退化情形，否则「样例通过」不等于「离场期状态被验证过」。进程级缺省延迟可用契约 env `MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS` 覆盖（缺省 3000，合法区间为整数毫秒 [0, 2147483647]，越界或带单位等非整串整数回落缺省，崩溃接管语义不变）；**注意 bot 包须 ≥ 0.4.0**——旧版内核不认识 `delayMs`，会按 3 秒缺省重连，桩侧会以「离场窗口不足」如实判负。
