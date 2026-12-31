# Kotlin 多角色和同步屏障

在同一个直连场景里，每个 `bot` 都声明 `mcbot`。Gradle 启动一个进程并建立多条连接。同一连接的步骤按声明顺序执行，各连接并行推进。默认 Mineflayer 保持原有行为。

## 声明

```kotlin
scenario("party") {
    backend = "server"
    barrier("start") {
        participants("admin", "worker-1", "worker-2", "worker-3")
        timeoutMs = 15_000
    }
    bot("admin") {
        username = "Admin"
        mcbot {
            waitReady()
            awaitBarrier("start")
            command("party open")
        }
    }
    bot("worker") {
        username = "Worker"
        count = 3
        mcbot {
            waitReady()
            awaitBarrier("start")
            chat("worker-ready")
        }
    }
}
```

四名玩家各自等待系统消息 `E2E_READY:party`。四人到齐后才允许开队和聊天，放行后的两种动作没有先后保证。若聊天必须晚于开队成功，应让服务端确认开队后通知各个 worker，再由它们等待对应消息。

- `BotProcessPlanner` 为副本派生 `worker-1` 至 `worker-3`，登录名为 `Worker1` 至 `Worker3`。片段声明上下文的 `role` 是组名 `worker`。副本复用动作声明，连接、订阅、游标和在途请求独立。
- 角色和副本合计最多 32 个，对应 IPC 客户端的在途请求上限。共享进程要求相同的版本和可执行文件。旧脚本、代理、压测、集群、常驻批量和 serve 不支持原生屏障。
- 参与者按展开的身份声明，可选部分角色。各参与者须以相同次数调用 `awaitBarrier("start")`。各自的第 N 次调用只参与第 N 轮。屏障只在 Kotlin 中执行，不发送 IPC 动作。
- 屏障默认最多等 60 秒，可用 `awaitBarrier("start", timeoutMs = 3000)` 单独缩短。实际等待取声明时限、步骤时限和剩余场景动作预算中的最小值。不要安排循环等待。
- 正常主动离场只断开本角色。动作失败、断线、等待超时或任务取消会停止同场景的其它步骤并回收进程。各次执行独立，配置缓存不保留已到达的角色。判定仍读取服务端结果文件。

## 本地验收

[消费工程](../../src/test/fixtures/mcbot-multirole/build.gradle.kts)直接运行当前插件。按[真服环境说明](fr-37-native-bot.md#在本仓库运行真服验收)设置 JDK 17、21 和后端文件。为每个后端把 `NATIVE_PROBE_API_DIR` 指向对应 API 及其依赖 jar 目录。可指定 `NATIVE_PROBE_BIN` 或复用固定版本的分发缓存。可用 `NATIVE_PROBE_TEMPLATE` 提供本机模板。只在已接受使用条款的隔离测试环境运行，建议绑定回环地址。移除 PATH 中的 Node.js、npm、npx 和 Go。

```sh
./gradlew pluginUnderTestMetadata --rerun-tasks --no-build-cache
./gradlew -p src/test/fixtures/mcbot-multirole e2eMcbotMultiroleWithBot -Ptarget=folia -Pmode=normal --configuration-cache --no-build-cache --rerun-tasks
```

使用 `-Ptarget=paper` 验证 Paper 1.21.1，用 `-Ptarget=folia` 验证 Folia 1.20.1。可用 `-PtestPort` 指定端口。每个后端依次跑正例、两种负例、再跑正例，每轮核对新写出的 `.tmp/multirole/<target>/mc-testkit/results/mcbot-multirole.properties`、单个 mcbot 进程和端口回收。

| 模式 | 服务端行为与预期结果 |
| --- | --- |
| `normal` | 检查五名玩家的身份、两轮命令时的实际槽位和每人聊天内容。五人全部离场后 PASS，`joined/first/second/chat/quit` 各为 5 |
| `timeout` | 第一轮不给 Target 发送槽位确认。屏障报缺少 target，后续命令与聊天均为 0，Harness 写 FAIL，任务失败 |
| `disconnect` | 第一轮断开 Target。任务报告该角色断线，后续命令与聊天均为 0，Harness 写 FAIL |

这里的示例命令只验证本轮玩家动作与顺序，消费项目应在自己的 Harness 中检查实际业务状态。
