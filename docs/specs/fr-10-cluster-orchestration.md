# 功能规格：FR-10 多后端集群编排

> 状态：已交付@v0.1.0　·　关联 PRD：FR-10、ADR-0008（DSL/编排决策）、ADR-0004（编排模型）

## 1. 背景与目标

v0.1.0 只支持单后端（±1 代理）。下游消费者的跨服一致性 E2E（双后端同 data-group + bot 经代理 `/server` 切服 + 桩跨服判定）无法表达，迁移卡住。本 FR 让 mc-testkit 能编排「N 后端 + 代理」集群拓扑、驱动 bot 在后端间切换、按结果文件判定。属 PRD §7 第三期「更多拓扑形态」，提前到 v0.2.0 解锁下游。

## 2. 需求（要什么）

- 范围内：① DSL 扩展 scenario 块声明集群（`backends("s1","s2")` + `via`）；② 编排：同时后台拉起 N 后端（各自端口/运行目录、BungeeCord 模式）+ 1 代理（单 listener + N 具名 server）+ 切换 bot；③ 以结果文件为权威判定；④ 收尾 N 后端 + 代理，端口干净；⑤ template 跨服示例桩/bot。
- 不做：压测（FR-11，另做）；不替消费方写真实跨服数据断言（template 示例最薄，演示机制）；MySQL/Redis 仍由消费方提供。

## 3. 设计（怎么做）见 ADR-0008

- **DSL**：`ScenarioSpec.backends(vararg)`（与 `backend =` 互斥）；声明 `backends` 即集群场景，必须 `via`。
- **校验**（TopologyResolver）：集群场景的后端均存在、必须有 `via`、且该代理 `routesTo` 覆盖场景全部后端；`backend` 与 `backends` 不可并用——配置期中文报错。
- **任务**：`e2e<Key>Cluster`（+ 收尾 `stop<Key>Cluster`）。
- 默认集群共用一个结果文件。启用 `requireAllBackends` 后，每个后端获得独立的 `MC_TESTKIT_E2E_RESULT_FILE`。编排清理旧文件，启动后端和代理，等到各服桩在结果文件旁创建同名 `.ready` 文件后才让 Bot 接入。只有全部后端本轮结果都为 PASS 才能通过，见[原生代理约定](fr-37-native-bot.md#bungeecord-代理)。
- **契约新增**：env `MC_TESTKIT_E2E_CLUSTER_BACKENDS`（有序后端名→bot）；ProxyConfig 集群变体（单 listener + N server）；RunLayout per-backend 运行目录/pid。
- [跨服示例](../../template/network.gradle.kts)使用 BungeeCord 连接 `hub` 与 `game`。mcbot 和 Mineflayer 分开运行。玩家以同一身份往返两次，后端桩逐轮核对身份、实际选中槽和离场，再各自写出结果。

## 4. 任务拆分

- [x] PRD FR-10/11 登记、ADR-0008、本 spec。
- [x] DSL + 契约 + 校验（测试先行）：ScenarioSpec.backends、TaskNames.cluster、env CLUSTER_BACKENDS、TopologyResolver 集群校验。
- [x] 编排器：ProxyConfig 集群变体、RunLayout per-backend、McTestkitTasks.registerClusterTask（含收尾）。
- [x] template 跨服桩/bot 示例。
- [x] 实机验收 + doc-sync（API.md/ARCHITECTURE/CHANGELOG）+ 中文提交。

## 5. 验收标准

- 配置期：集群场景非法（后端不存在 / 无 via / 代理路由未覆盖 / backend 与 backends 并用）→ 中文报错；`e2e<Key>Cluster` 等任务按命名注册（TestKit）。
- 使用[模板命令](../../template/README.md#受控离场与跨服)分别在两个 Paper 或两个 Folia 后端运行 `e2eCrossServerCluster`，核实两份结果、目标拒绝、错服、过期消息、取消等待和三个监听端口的释放。
- 纯函数（集群校验、ProxyConfig 集群 config、RunLayout 路径）穷举单测；收尾是高风险区重点测。

## 6. 风险 / 待定

- 多后端收尾路径多（N 后端 + 代理 + bot），收尾不净会残留占端口——双保险 + 实机复验端口。
- 代理 `/server` fast-transfer 的就绪时机：bot 切服需目标后端已就绪；沿用 180s 连接窗口与重试。
- 跨服示例只核对身份、访问顺序、物品栏操作和离场。跨服业务数据一致性由消费方在桩中验证。
