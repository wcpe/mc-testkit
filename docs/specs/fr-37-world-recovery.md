# 重生、重连与切服后的交互恢复

[原生机器人](fr-37-native-bot.md)按展开后的角色隔离会话。即使玩家名、实体编号、窗口号、坐标或回复文本完全一样，前一轮的对象也不能作为新一轮的证据。本文的新接口需要包含 [#102](https://github.com/wcpe/mc-testkit/issues/102) 改动的插件源码。真服夹具使用 mcbot v0.38.1、普通 IPC v1 和离线测试身份。

## 切换规则

| 入口 | 必须观察到的变化 | 后续操作的前提 |
| --- | --- | --- |
| `respawn(readyMessage, timeoutMs)` | 同一连接下一次出生，原因是 `death` 或 `respawn` | 新轮次位置快照和指定的系统消息 |
| `reconnect(delayMs, maxAttempts, timeoutMs)` | 旧连接退出，重新登录后代次递增，出生轮次回到 1 | 新连接位置快照及已有的 `waitReady()` |
| `switchServer(target, readyMessage, command, timeoutMs)` | 同一连接下一次出生，原因是 `transfer` 或 `reconfiguration` | 目标世界位置快照和目标桩的系统消息 |
| 明确声明的[故障接管](fr-37-native-bot.md#逐后端判定) | 保留连接切服，或在确认默认后端按约定退出后重新登录 | 核对实际连接代次，使用存活服的快照和就绪消息 |

每次切换重新检查连接能力。位置查询须同时满足 `status=ready`、`ready=true`、匹配的 `spawn_round` 以及有效的三维坐标。收到过期读数时只在剩余时限内重新查询。切换命令只发一次，旧世界的移动、实体交互和业务命令不重发。断开后不沿用旧频道。重生或同连接切服只重建尚未注销的显式频道声明。

`respawn` 只申请重生一次。先由服务端桩确认玩家确实死亡并发出通知。普通传送或同文聊天不能替代下一轮出生。等待期间发生意外重生时，旧步骤失败，不自动重试。

## 操作示例

下面的片段放在 `mcbot` 块中。测试插件负责触发死亡，在第二轮玩家真正存活后再发送就绪信号。

~~~kotlin
waitReady()
command("recover die 1")
waitMessage("DIED:1")
respawn("NEW:2", timeoutMs = 60_000)
waitStateAt(7.5, 160.0, 7.5, radius = 1.0)
~~~

- `waitInventory { synced(); slot(36, 2) }` 检查当前玩家背包。检查容器时使用 `waitInventory { openWindow(); slot(0, 12) }`。先从玩家窗口 0 取得当前活动窗口号，再检查该窗口的完整快照与内容。不要混用玩家快捷栏选择和容器条件。容器槽位应在 `openWindow()` 之后声明。
- `interactEntityFromPayload(channel, prefix)` 从已注册的测试频道读取目标。约定为 1 至 256 字节的精确前缀，随后是四字节大端非负实体编号。由服务端按访问轮次分配不同前缀。只使用当前频道订阅，忽略不匹配的消息，执行一次主手交互。桩还须独立检查被点击的真实实体及交互次数。
- `waitBlockChange(x, y, z, stateId)` 等待当前订阅收到指定坐标的方块状态编号。服务端必须已向玩家下发目标区块。若紧跟在 `command` 后，订阅先于命令建立，避免漏掉即时更新。增量可能被合并，不提供历史回放。状态编号按游戏协议选择，最终仍核对服务端世界。
- 所有等待都受步骤与场景预算限制。会话更替时取消旧请求，清空队列并释放订阅。旧句柄的关闭不能断开同一身份的新会话。每个边界记录当前角色的连接代次、出生轮次、在途请求和订阅数，不记录消息正文。

本示例使用服务端指定目标、当前容器只读快照和方块变化事件。它没有实现通用实体查询、容器点击或方块缓存重建。[mcbot #144](https://github.com/wcpe/mcbot/issues/144) 追踪这些上游交互能力的完整恢复合同。

## 本地验收

从仓库根目录使用 [Gradle 夹具](../../src/test/fixtures/mcbot-recovery/build.gradle.kts) 和 [服务端观察插件](../../src/test/fixtures/mcbot-recovery/src/main/java/probe/RecoveryProbe.java)。按[多角色环境说明](fr-37-parallel-barriers.md#本地验收)设置 JDK、API 依赖目录、程序和仅监听本机的隔离模板。代理测试另需 `MC_TESTKIT_E2E_BUNGEECORD_JAR`。测试服需已接受使用条款，且允许测试插件控制离线玩家、测试平台和目标生物。各轮顺序执行，保留本轮结果后再开下一轮。

~~~sh
./gradlew pluginUnderTestMetadata --rerun-tasks --no-build-cache
./gradlew -p src/test/fixtures/mcbot-recovery e2eRecoveryWithBot -Ptarget=paper -Pmode=respawn
./gradlew -p src/test/fixtures/mcbot-recovery e2eRecoveryWithBot -Ptarget=paper -Pmode=reconnect
./gradlew -p src/test/fixtures/mcbot-recovery e2eRecoveryCluster -Ptarget=paper -Pmode=transfer
~~~

将 `-Ptarget` 换成 `folia` 复验。默认使用 Paper 1.21.1 或 Folia 1.20.1。代理在两个相同平台和版本的后端之间往返。可用 `-PtestPort` 指定三个连续端口的起始值。

每轮有两名玩家共享同一个原生进程。旅行者逐轮检查背包、容器、实体、方块和移动。同伴保持原连接并在每个同步点完成一次独立槽位动作。测试夹具先发过期目标，再向同一实体编号发送本轮目标。服务端在正式目标发出前就收到交互，或收到重复动作，都判定失败。

结果位于 `.tmp/accept/<平台>-<模式>/mc-testkit/results/`。直连读取 `recovery.properties`，集群读取 `cluster-recovery/first.properties` 和 `second.properties`，全部后端均需 PASS。正常三轮应合计 `checks=3`、`hits=3`、`arrivals=3` 和 `observer=3`，恢复边界后的在途请求和订阅数均为零。追加 `-PstaleOnly=true` 时第二轮只发送过期目标，必须收到本轮目标所在后端的 `status=FAIL` 与 `stage=stale-only`，且第二轮没有新的实体交互。未生成结果文件不能作为反例通过。

[IPC 回归](../../src/test/kotlin/top/wcpe/mc/testkit/bot/mcbot/ipc/McbotWorldTest.kt)另外覆盖同窗口号、同修订号、同实体编号以及旧请求号、旧轮次、旧订阅和取消后的迟到响应。
