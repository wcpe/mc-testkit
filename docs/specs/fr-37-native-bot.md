# Kotlin 直连 mcbot

使用支持 FR-37 的本地插件，在既有 `scenario` 中声明以下 Bot。若工程使用发布版，请先确认已包含此 DSL。消费工程仍需提供自己的服务端桩。

```kotlin
mcTestkit {
    backend("server") {
        platform = paper
        version = "1.21.1"
        javaVersion = 21
    }
    scenario("native-probe") {
        backend = "server"
        bot {
            username = "NativeBot"
            mcbot {
                version = "v0.35.0"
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

上例的 `nativecheck` 是[测试桩](../../src/test/fixtures/mcbot/src/main/java/probe/NativeProbe.java)提供的玩家命令。使用自己的插件时替换动作和服务端断言。命令允许一个前导斜杠，沿用玩家权限，切槽范围为 0 到 8。不要在动作参数里传入凭据。离场等待只控制连接持续时间，不能证明操作成功。

## 使用范围

- 首批支持 1.20、1.20.1（763）及 1.21、1.21.1（767），离线模式、直连单后端、单角色单 Bot。名称遵循离线玩家名规则。可用 `bot.op` 显式配置玩家权限。
- 不支持把 mcbot 与脚本 action、bot 环境变量或其他 Bot 混合声明。代理、集群、压测、常驻批量和 serve 保留已有实现。要回退，请恢复旧 `bot` 声明、脚本目录及 Node.js 依赖。
- 启动任务先校验程序、启动子进程并协商 IPC。验证任务在端口可连后执行能力查询和登录。每次 spawn 显式打开生命周期事件，等到服务端权威位置确认后才执行动作。仅连接交付前可重试的失败允许在时限内额外尝试三次，不重放动作。
- 进程就绪、玩家出生与插件业务就绪分别处理。客户端回执仅供诊断。最终由 Harness 根据本轮实际状态写出 `build/mc-testkit/results/<场景>.properties`。

## 等待和订阅

- `waitSpawn()` 可选，只能在第一步前声明一次。默认等待首次出生最多 60 秒，含连接重试。省略此行仍会等待首次出生。传送校正和重生不会重新执行场景。
- `waitReady()` 默认最多等 120 秒，精确匹配当前场景的字面系统消息 `E2E_READY:<场景名>`。在服务端调用 `sendReady(player)` 即可。进程 `ready`、动作栏和玩家聊天不能替代该通知。
- `waitMessage(text, timeoutMs = 10_000L, kind = McbotMessageKind.SYSTEM, contains = false)` 默认等字面系统消息全文，可选 `CHAT` 或 `ACTION_BAR`。子串匹配需显式设置 `contains = true`。匹配串应为 1 到 1024 个 UTF-8 字节的非空白文本。等待时限单位是毫秒，范围 1 到 86400000，实际时限还受场景剩余动作预算限制。
- 声明消息等待后，插件会在登录前检查消息能力，在出生后订阅当前连接。实时推送只统计收到与丢弃数量，不保存原始组件或记录正文。实际匹配通过 [mcbot 的 wait_message](https://mcbot.wcpe.top/ipc/messages) 完成，按角色、连接代次和出生轮次隔离。第一次等待从游标 0 回看，连续等待从上次命中之后查找。紧跟切槽或命令的 `waitMessage` 从动作前取得的连接游标开始，用于排除旧响应。
- 断线、等待中重生、取消、超时或历史淘汰会中止后续步骤。若收到 `MESSAGE_CURSOR_EXPIRED`，请减少消息洪峰或缩短回看距离。旧版仅可使用其具备的动作，缺失消息能力会在登录前报错。

## 安装与回退

默认从固定版本的 GitHub Release 取得对应系统和架构的程序，核对清单、校验文件、大小、SHA-256 与版本信息。在 Gradle 用户目录的 `caches/mc-testkit-jars/mcbot` 下按版本及平台缓存。缺失或损坏的缓存无法用于离线运行。

已经取得受信任的程序时，设置 `executable = file("tools/mcbot")`（Windows 使用对应的 exe）。本地覆盖优先，版本与平台不符时直接报错。自备路径由调用者负责来源与摘要校验，运行时还会核对程序报告的构建信息。纯原生消费路径不调用 npm 或脚本入口。

## 在本仓库运行真服验收

[独立消费工程](../../src/test/fixtures/mcbot/build.gradle.kts)直接加载当前工作树编译的插件，并将 harness-core 源码编入测试桩，无需发布插件。使用 JDK 17 启动 Gradle，指定 `MC_TESTKIT_JAVA_HOME_17` 和 `MC_TESTKIT_JAVA_HOME_21`，分别供 Folia 和 Paper 使用。只在已接受相应使用条款的受控测试环境运行。

```sh
./gradlew pluginUnderTestMetadata --rerun-tasks --no-build-cache
./gradlew -p src/test/fixtures/mcbot e2eNativeProbeWithBot -Ptarget=paper --configuration-cache
./gradlew -p src/test/fixtures/mcbot e2eNativeProbeWithBot -Ptarget=folia --configuration-cache
```

可用 `-PtestPort` 指定空闲端口。固定版本可用 `-PmcbotVersion` 覆盖。可选环境变量 `NATIVE_PROBE_BIN` 指定 mcbot，`NATIVE_PROBE_API_DIR` 指定编译桩的 API 及依赖 jar 目录，`NATIVE_PROBE_TEMPLATE` 用于本机后端模板。已有后端可通过标准的 `MC_TESTKIT_E2E_PAPER_JAR` 或 `MC_TESTKIT_E2E_FOLIA_JAR` 提供。所有依赖就绪后可加 `--offline`。消费工程使用当前编译目录，验收期间不要清理或重编插件。

消费工程的结果在其自身的 `build/mc-testkit/results/native-probe.properties`。每轮检查结果文件时间、任务退出码、端口释放与进程收尾。运行前可从 PATH 移除 Node.js、npm、npx 与 Go。用 `-Pmode` 选择以下场景。

| 模式 | 预期服务端观测 |
| --- | --- |
| `normal` / `delayed` | 入服时或延迟发送正确就绪标记。只执行一次命令，执行时槽位为 5，收到回复后切到 6 并离场，PASS |
| `no-ready` | 只有场景名不符的系统通知和同文动作栏，等待超时，命令数和最终槽位都为 0，FAIL |
| `stale` | 命令前发送旧回复，命令后只有同文动作栏，最终停在槽位 5，FAIL |
| `missing` / `silent` / `wrong` | 分别省略切槽、跳过命令或使用错误玩家，FAIL |
| `basic` | 兼容仅执行动作的旧程序，可搭配 `-PmcbotVersion=v0.34.0`，执行时和离场时槽位均为 5，PASS |
