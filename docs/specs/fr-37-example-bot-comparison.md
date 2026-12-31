# example-bot 双运行时对照

[独立消费工程](../../src/test/fixtures/example-bot-comparison/build.gradle.kts)在同一后端使用同一个场景 `example-bot`、离线身份 `ExampleBot` 和服务端 [ExampleBotProbe](../../src/test/fixtures/example-bot-comparison/src/main/java/probe/ExampleBotProbe.java)。两个运行时都从 Gradle 的 `e2eExampleBotWithBot` 进入。插件默认运行时仍是 Mineflayer。

## 使用原生模板

普通消费工程按[模板说明](../../template/README.md#kotlin-原生-example-bot)配置。Kotlin 的 `waitReady()` 匹配当前场景的完整系统消息。Mineflayer 示例也精确匹配同一文本，带额外后缀的其他场景不能放行。

对照工程额外检查离场。两种实现都在发送聊天后等到桩的 `EXAMPLE_CHAT_RECEIVED` 才主动断开，避免异步聊天尚未处理就退出。该消息只说明聊天已送达，内容错误也会收到。桩在同一玩家离场时检查身份、就绪、次数和内容。普通模板的桩收到聊天即进行判定，无需复制这个额外回执。

## 真服复验

从仓库根目录执行。使用 JDK 21 启动 Gradle，准备 `MC_TESTKIT_JAVA_HOME_17`、`MC_TESTKIT_JAVA_HOME_21` 和目标后端的 `NATIVE_PROBE_API_DIR`（对应 API 及依赖 jar 所在目录）。按[原生接入说明](fr-37-native-bot.md#在本仓库运行真服验收)提供后端和 mcbot。可选 `NATIVE_PROBE_TEMPLATE` 覆盖回环地址模板。请在已接受服务端条款的隔离测试环境执行。

```sh
./gradlew pluginUnderTestMetadata --rerun-tasks --no-build-cache
./gradlew -p src/test/fixtures/example-bot-comparison e2eExampleBotWithBot -Ptarget=paper -Pdriver=mcbot -Pmode=normal --rerun-tasks --no-build-cache
```

- `target` 取 `paper`（1.21.1）或 `folia`（1.20.1）。可用 `-PtestPort` 覆盖端口。
- `driver=mcbot` 通过原生 Kotlin IPC 控制正式版 v0.35.0。可从 PATH 移除 Node.js、npm、npx 和 Go 后执行，不需要脚本目录。
- `driver=mineflayer` 通过兼容启动器运行模板的示例动作。需要 Node.js 和 npm。夹具只在这一模式下复制模板入口所需文件到 `.tmp/example-bot/bot` 并安装依赖。
- 按下表串行切换 `mode`，结束后再跑一次正例。每轮核对新写出的 `.tmp/example-bot/<target>/mc-testkit/results/example-bot.properties`，下一轮会清理前一轮结果。所有用例都要求 `player=ExampleBot`、`scenario=example-bot` 和 `quit=true`。核对进程退出和端口释放。

| 模式 | 服务端收到的动作 | ready | chats | matched | 结果和任务 |
| --- | --- | --- | --- | --- | --- |
| normal | 指定聊天 | true | 1 | true | PASS，成功 |
| missing-ready | 仅发送另一场景的就绪信号，玩家未发聊天 | false | 0 | false | FAIL，失败 |
| missing-action | 玩家就绪后直接离场 | true | 0 | false | FAIL，失败 |
| wrong-action | 玩家发送错误文本 | true | 1 | false | FAIL，失败 |

本地对照使用 mcbot v0.35.0 和模板锁定的 Mineflayer 4.37.1（共享内核 0.4.0）。两端应核对上表中每组业务字段完全一致。缺结果文件、上轮遗留结果或仅有任务非零退出均不能证明负例成立。
