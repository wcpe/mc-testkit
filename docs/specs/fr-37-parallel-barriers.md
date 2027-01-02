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
- 正常主动离场只断开本角色。默认情况下，动作失败、断线、等待超时或任务取消会停止同场景的其它步骤并回收进程。各次执行独立，配置缓存不保留已到达的角色。判定仍读取服务端结果文件。

## 角色故障策略

`McbotFailurePolicy.FAIL_FAST` 为默认值。在 `bot("target")` 的 `mcbot` 块中指定 `ISOLATE` 后，只有这个角色及其副本采用隔离策略。每个展开身份独立处理，场景至少保留一个默认策略的角色。下面的片段要求服务端先让目标角色离场，再向观察者发送系统通知。

```kotlin
import top.wcpe.mc.testkit.dsl.McbotFailurePolicy

// 放在已有的 scenario 块内。两个角色须共同通过初始屏障。
barrier("started") { participants("target", "observer") }
bot("target") {
    username = "Target"
    mcbot {
        failurePolicy = McbotFailurePolicy.ISOLATE
        waitReady()
        awaitBarrier("started")
        command("test-drop")
        waitMessage("TARGET_FINISHED")
    }
}
bot("observer") {
    username = "Observer"
    mcbot {
        waitReady()
        awaitBarrier("started")
        waitMessage("TARGET_LEFT")
        switchItem(3)
        disconnectAfterMs = 0
    }
}
```

- 已交付连接意外断开、该代次的动作执行失败或插件消息队列溢出时，结束该角色的步骤并回收其连接。日志保留展开身份、连接代次和固定原因码，如 `DISCONNECTED`、`ACTION_CONNECTION_ENDED`、`ACTION_EXECUTION_FAILED`、`PAYLOAD_OVERFLOW`。不输出动作参数、消息正文或断线原文。
- 该角色若还有未放行的屏障轮次，失败仍中止场景。需要故障后汇合时，单独声明仅含存活角色的屏障。
- 未成功建立连接、协议错误、等待超时、调用方取消、共享管道 EOF 和收尾失败仍中止场景。退订期间发生的断线不能覆盖此前的错误。控制器按剩余场景时限等待，失败时取消屏障并中断其他角色，等待工作线程退出的上限为 5 秒。进程监管另有自己的收尾时限。单后端共享进程执行失败后，编排额外留出最多 2 秒供桩写入离场结果。即使这时收到 PASS，任务仍报告原始错误。
- 角色隔离不会改写服务端结果。业务桩必须独立验证故障和后续动作。没有收到服务端 PASS 时不能用客户端诊断代替。

## 本地验收

[消费工程](../../src/test/fixtures/mcbot-multirole/build.gradle.kts)直接运行当前插件。按[真服环境说明](fr-37-native-bot.md#在本仓库运行真服验收)设置 JDK 17、21 和后端文件。为每个后端把 `NATIVE_PROBE_API_DIR` 指向对应 API 及其依赖 jar 目录。可指定 `NATIVE_PROBE_BIN` 或复用固定版本的分发缓存。可用 `NATIVE_PROBE_TEMPLATE` 提供本机模板。只在已接受使用条款的隔离测试环境运行，建议绑定回环地址。移除 PATH 中的 Node.js、npm、npx 和 Go。

```sh
./gradlew pluginUnderTestMetadata --rerun-tasks --no-build-cache
./gradlew -p src/test/fixtures/mcbot-multirole e2eMcbotMultiroleWithBot -Ptarget=folia -Pmode=normal --configuration-cache --no-build-cache --rerun-tasks
```

使用 `-Ptarget=paper` 验证 Paper 1.21.1，用 `-Ptarget=folia` 验证 Folia 1.20.1。可用 `-PtestPort` 指定端口。多角色夹具在五人都已加入后，通过各玩家的区域调度器分别发送就绪信号。每个后端先跑正常模式，再逐项注入故障，最后复跑正常模式，每轮核对新写出的 `.tmp/multirole/<target>/mc-testkit/results/mcbot-multirole.properties`、单个 mcbot 进程和端口回收。

| 模式 | 服务端行为与预期结果 |
| --- | --- |
| `normal` | 检查五名玩家的身份、两轮命令时的实际槽位和每人聊天内容。五人全部离场后 PASS，`joined/first/second/chat/quit` 各为 5 |
| `timeout` | 第一轮不给 Target 发送槽位确认。屏障报缺少 target，后续命令与聊天均为 0，Harness 写 FAIL，任务失败 |
| `disconnect` | 第一轮断开 Target。任务报告该角色断线，后续命令与聊天均为 0，Harness 写 FAIL |
| `isolate` | 五人完成首轮后断开 Target。桩收到其离场事件后通知其余四人，逐人核对第二轮槽位、聊天和离场，预期 PASS |
| `slow` | Target 注册测试频道，先等突发结束再消费。桩发 48 帧，触发容量 32 的订阅队列溢出，日志应含 `PAYLOAD_OVERFLOW`。其余四人仍须完成动作，预期 PASS |
| `cancel` | 桩确认五人都已发送挂起命令后，夹具中断当前场景等待。任务报告取消，桩写 FAIL，后续命令与聊天均为 0 |
| `eof` | 五人挂起后桩写入本轮 `results/roles-parked`。仅在隔离环境由故障注入器结束本轮受管 mcbot，验证共享管道关闭会终止整场。未注入时仅会超时，不能当作 EOF 验收 |

每轮检查日志中的 `connections=0 requests=0 subscriptions=0 alive=false`，并核对进程台账中的后端和唯一原生进程均已退出。直连模式保留历史登记，可在同一夹具及相同目标下运行 `stopE2eProcesses` 清理失效记录。取消和超时应保留原始失败原因，缓存同步与其他收尾任务不得连带失败。

这里的示例命令只验证本轮玩家动作与顺序，消费项目应在自己的 Harness 中检查实际业务状态。
