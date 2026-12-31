# multi-bot 双运行时对照

范围限直连单后端。使用[同一消费工程](../../template/README.md)、同一服务端构建和同一份 Harness，依次切换运行时。mcbot 为一个共享进程、每个身份一条连接，Mineflayer 为每个身份一个进程。旧 `count = 3` 写法仍可配合新版 JS 和桩使用，未声明角色槽位时统一切到槽 1。

## 验收步骤

在独立复制的模板目录执行。Windows 将 `sh harness/gradlew` 换为 `.\harness\gradlew.bat`。可将 `-Ptarget=paper` 换为 `-Ptarget=folia`。运行前按[消费说明](../../template/README.md)配置 Java、服务端及相应运行时，使用已接受服务端条款的隔离测试环境。

```sh
sh harness/gradlew :harness:test --rerun-tasks --no-build-cache
sh harness/gradlew e2eMultiBotWithBot -Ptarget=paper -Pprofile=trio -Pruntime=mcbot
sh harness/gradlew e2eMultiBotWithBot -Ptarget=paper -Pprofile=trio -Pruntime=mineflayer
sh harness/gradlew e2eMultiBotWithBot -Ptarget=paper -Pprofile=roles -Pruntime=mcbot
sh harness/gradlew e2eMultiBotWithBot -Ptarget=paper -Pprofile=roles -Pruntime=mineflayer
```

每轮单独保存 `build/mc-testkit/results/` 下的证据，下轮会复用这些路径。只认本轮 `multi-bot.properties` 的 `status`。结果中的名字按字典序排列，槽位从 0 计数，模板使用非默认槽位。

| 配置 | expectedBots、joinedBots、departedBots | actions（解析 properties 后） |
| --- | --- | --- |
| trio | P1,P2,P3 | P1:1,P2:1,P3:1 |
| roles | Admin,Observer,Target | Admin:1,Observer:3,Target:2 |

- Harness 从编排名单和 `MULTI_BOT_SLOTS` 读取本轮期望。每个身份只进服一次，同名换连接或同一身份换名均失败。
- 本人连接依次收到完整的 `E2E_READY:multi-bot` 和 `MULTI_READY:<玩家名>`，切槽后发 `/kitcheckin`。命令没有玩家名或槽位参数。服务端核验发送者身份，直接读取其快捷栏。
- 最后一位完成动作时开始共同计时并向各自连接发送 `MULTI_CHECKED:<玩家名>`。15 秒后复核单调时钟和在线身份，通过后分别发送 `MULTI_EXIT:<玩家名>`。中途掉线立即失败。
- 只有最后一次真实 `PlayerQuitEvent` 到达才可通过。检查 `onlineMs >= 15000`、`count=3`，并核对独立的 `multi-bot.departures`，每人一行，顺序不限、不得重复。该记录只用于查证。进程台账里的本轮进程应已退出，监听端口释放，`output-run.state` 没有活跃会话。

## 失败策略和负例复验

示例要求全员成功。首个失败由服务端记录具体原因和当时的身份、动作、退出集合。首人到场后 40 秒内须完成整轮，等待首人的时限另由桩配置控制。mcbot 端发生步骤错误时取消同场景其余等待并回收进程，逐角色诊断见[并行执行说明](fr-37-parallel-barriers.md)。如没有本轮服务端结果，按编排失败排查，不能计作负例通过。

在临时副本以 `roles` 配置逐项测试，每次只改驱动，保留原始服务端计划、判据和槽位。每项都分别运行两种实现。预期 Gradle 失败、结果为 FAIL，复核独立离场记录及进程回收。不得用上轮结果代替本轮证据。

| 用例 | 临时驱动改动 | 预期原因 |
| --- | --- | --- |
| 少一人 | 仅将 `slots.forEach` 换成 `slots.filterKeys { it != "Observer" }.forEach` | 缺席 Observer，两人完成动作不足以放行 |
| 中途退出 | 在 Kotlin 和 JS 中仅让 Observer 跳过最后一次 `MULTI_EXIT` 等待，收到全员报到确认即退出 | Observer 提前离场，独立记录包含 Observer |
| 等错身份 | 仅让 Observer 在自己的连接上等待 `MULTI_READY:Admin`，超时设为 60 秒 | Observer 未报到，Admin 的真实消息不能唤醒 Observer |
| 重复身份、错槽或冒用连接 | 运行 `:harness:test` 中的身份和动作反例 | 拒绝非法计划或保留首个身份错误 |

切换运行时必须保留相同的角色、槽位和服务端契约。升级旧的多角色示例时同时复制新版桩和 JS 驱动，避免一端仍然只等待 READY。
