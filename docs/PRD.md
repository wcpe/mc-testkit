# 产品需求文档（PRD）：mc-testkit

> 需求的单一真源（WHAT / WHY），也是产品的**需求登记册 + 路线图**。每个需求在 §4 加一行 FR（带优先级/期 + 状态），交付即标版本。单功能详细规格放 `docs/specs/`，PRD 只保留"一行 FR + 期 + 状态"的索引级。

## 1. 背景与目标

一个团队常同时维护多个 Bukkit 系插件，其中需要端到端验证的，各自手搓了一套 E2E：起真实服务端、拉机器人入服、驱动场景、判定结果——做法五花八门、大量重复、难统一维护，踩过的坑（代理下机器人协议版本、paper-global 代理在线模式、BungeeCord 后端配置、数据源/Redis 注入）在每个项目里重复踩。

mc-testkit 提供**统一的「全平台 E2E 编排」Gradle 插件 + 配套脚手架模板**：让任意插件用声明式 DSL 拉起真实「代理 + 后端」拓扑、用机器人驱动端到端场景、判定结果并干净收尾。**一句话价值**：把各插件重复的 E2E 编排沉淀成一处可复用、可维护、契约固化的工具。

### 非目标

- 不替消费项目编写具体业务场景与断言（场景逻辑天然项目特定，框架只提供骨架与编排）。
- 已发布共享协议胶水构件：`harness-core`（Maven，桩侧）+ `@wcpe/mc-testkit-bot`（npm，机器人侧，见 ADR-0014 取代 ADR-0002）。共享的是**协议胶水**；消费方业务场景 / 断言仍留在各项目，不入库。
- 不取代单元测试框架（JUnit / MockBukkit 等仍是单元/集成测试的职责）。
- 不驱动真实游戏客户端作为**游戏内行为驱动**（Fabric/Forge mod 客户端）；该角色由 Mineflayer 或显式选择的 mcbot 承担。真客户端 / 任意外部命令作为**场景外进程**（calcite 真客户端打另一视角、压测器、探针）经 driver 车道（FR-35）由编排统一生命周期，语义与「驱动客户端」不同：编排不管它做什么，只拉起、监管、收尾。
- 不支持 Bukkit/Sponge 后端（不列入计划，见 ADR-0003；Spigot 已纳入，见 ADR-0013）。

## 2. 角色

- **插件开发者（消费方）**：在自己插件仓库应用本插件，声明拓扑与场景，跑 E2E。
- **CI**：以一条命令跑 E2E，用退出码反映 PASS/FAIL。
- **框架维护者**：维护编排插件与模板，修一处环境契约让所有消费项目受益。

## 3. 用户故事

- 作为插件开发者，我希望用一段 DSL 声明「代理 + 后端」拓扑并 `./gradlew` 跑通一个购买 E2E，以便不必每个项目重搓编排。
- 作为插件开发者，我希望照抄 `template/` 就有桩插件 + 机器人骨架，以便快速加自己的场景。
- 作为 CI，我希望一条 Gradle 命令跑完 E2E 并以退出码反映 PASS/FAIL，失败有可定位的日志与结果文件。
- 作为框架维护者，我希望环境契约（机器人协议版本、代理在线模式、BungeeCord 后端配置、数据源/Redis 注入）固化在一处，改一次全项目生效。

## 4. 功能需求（FR）

| 编号 | 需求 | 优先级 | 状态 |
|---|---|---|---|
| FR-01 | Gradle 插件骨架：`top.wcpe.mc-testkit`（java-gradle-plugin + kotlin-dsl）、`mcTestkit { }` DSL 扩展、发布到 maven.wcpe.top | P1 | 已交付@v0.1.0 |
| FR-02 | 内置下载与运行：插件自实现下载并运行 Paper/Folia/Spigot 后端与 Velocity/Waterfall/BungeeCord 代理（Spigot 走受控公共构件源 + 多源回退 + 溯源，见 ADR-0013）；启动按构件形态选路（自包含 jar / paperclip 引导件走 `java -jar`，运行目录带注入运行库目录 `server-libraries/` 的 thin jar 经启动器 jar 传 classpath）（内置自实现，不外挂第三方下载库，见 ADR-0001）| P1 | 已交付@v0.1.0 |
| FR-03 | 声明式拓扑 DSL：声明「单后端」或「代理 + N 后端」节点、端口与路由 | P1 | 已交付@v0.1.0 |
| FR-04 | 任务自动编排：prepare / 启动机器人 / runServer / proxy / cluster / verify / 缓存回写；多场景共用同一后端时按「场景 → 所属后端」自动串行（见 FR-28） | P1 | 已交付@v0.1.0 |
| FR-05 | 固化环境契约：经代理固定机器人协议版本、paper-global 代理在线模式、BungeeCord 后端配置、依赖数据源/Redis 注入校验 | P1 | 已交付@v0.1.0 |
| FR-06 | 机器人驱动 + 结果判定：启动机器人进程、机器人↔桩控制协议、读结果文件判 PASS/FAIL | P1 | 已交付@v0.1.0 |
| FR-07 | `template/` 脚手架：桩插件骨架 + mineflayer 机器人内核 + 一个示例场景 + 复制说明 | P1 | 已交付@v0.1.0 |
| FR-08 | 以首个接入的真实插件项目作消费者验证：迁移其编排到本插件，跑通 smoke 与「经 Waterfall 代理购买」 | P1 | 已交付@v0.1.0 |
| FR-09 | 抽出可发布的共享桩基类库 / 机器人包：`harness-core`（Maven，桩协议胶水：契约 env / 结果原子写出 / serve 空闲 / 桩基类）+ `@wcpe/mc-testkit-bot`（npm，机器人内核：端口探测 / 重连 / action 分发 / 收尾），`template/` 改为依赖构件（第 2 个消费者验证后，见 ADR-0014 取代 ADR-0002）| P2 | 已交付@v0.8.0 |
| FR-10 | 多后端集群编排：声明「N 后端（同 data-group）+ 代理」拓扑，机器人经代理在后端间 `/server` 切换，桩跨服判定一致性（扩展 scenario 块 `backends(...)`，见 ADR-0008）| P3 | 已交付@v0.1.0 |
| FR-11 | 压测编排：N 服 × M bot 钉服持续随机动作（N-listener 代理或直连），每服桩收集各 bot `E2E_STRESS_RESULT` 聚合判定；业务不变量（不超卖）由消费方桩查共享 DB 断言（扩展 scenario 块 `stress{}` + 规模 env，见 ADR-0008）| P3 | 已交付@v0.1.0 |
| FR-12 | 每后端身份注入：编排起每个后端时下发本后端声明名 env `MC_TESTKIT_E2E_BACKEND_NAME`（与下发给 bot 的 `CLUSTER_BACKENDS` 同源、有序对应），消费方据此 per-backend 派生身份（如各服不同 `server-id`）；编排只负责告诉每个后端「它是谁」，不规定怎么用（见 docs/specs/fr-12-per-backend-identity.md）| P1 | 已交付@v0.2.0 |
| FR-13 | 测试环境默认 peaceful 难度：最小 `server.properties` 默认写 `difficulty=peaceful` 保护测试玩家不被怪物/环境杀；消费方服务端模板已设 `difficulty` 则保留其值（不覆盖）| P2 | 已交付@v0.2.0 |
| FR-14 | 桩兼容更新版 Kotlin 编译的被测插件 API：`template/harness` 加 `-Xskip-metadata-version-check`，使桩能 compileOnly 引用「元数据版本高于本工程编译器可读上限」的被测插件类（仅编译期跳过，运行期字节码仍兼容）| P2 | 已交付@v0.2.0 |
| FR-15 | 集群代理崩溃接管 fallback：集群代理 listener `priorities` 改为**全部后端**有序列表（首个仍为默认服 + `force_default_server`，其余作 fallback），默认后端宕机时由代理直接回退或让 Bot 经代理重连。双后端[故障接管示例](../template/README.md#故障接管)核对本轮默认服的退出码、存活服的玩家身份和实际动作，支撑「崩溃接管」类 E2E（某后端崩溃 → bot 落存活后端、由其在归属租约 TTL 过期后接管上线）；正常 `/server` 切换与 `force_default_server` 落默认服不受影响（集群编排加法增强，见 ADR-0008）| P3 | 已交付@v0.2.1 |
| FR-16 | 单场景多 bot：一个 `scenario { }` 可驱动多个 bot——**异质**（多个具名 `bot("角色") { }` 各有 `username`/`action`/`env`）与**同质批量**（`bot { count = N }` 复制 N 份、各唯一 username、经 `BOT_INDEX`（1..N）区分）；用于集群（多 bot 各自经代理 `/server` 切）与单后端（多 bot 直连，可分角色）。复用既有 env（`BOT_USERNAME`/`BOT_ACTION`/`BOT_INDEX`/`CLUSTER_BACKENDS`）与任务名（声明多 bot 时 `e2e<Key>`/`Cluster`/`launch<Key>Bot` 起多个进程），与压测 FR-11「同质钉服」划清边界、随场景结束全部回收；结果仍由桩按 username/index 聚合（扩展 scenario 的 bot 声明，见 ADR-0009）| P3 | 已交付@v0.2.2 |
| FR-17 | 持久开启·单后端手测：新增 `serve { }` DSL 块声明持久目标，复用拓扑起后端（+可选经代理）、注入被测/依赖插件并挂住等真人客户端连入手测；经保留哨兵场景 id `__mc_testkit_serve__` 使桩空闲（不驱动/不关服、不下发结果文件、不判 PASS/FAIL）；挂住期间**终端输入即服务端控制台命令**（直连转后端、经代理/集群转代理，0.13.0 增补）；手动停（Ctrl+C / `stop` 任务）收尾走 pid 文件 + 跨轮进程台账兜底 + 起服前端口预检（0.14.0 增补）（见 docs/specs/fr-17-persistent-serve.md，ADR-0011）| P3 | 已交付@v0.4.0 |
| FR-18 | 持久开启·集群拓扑手测：`serve { }` 支持多后端 + 代理整套挂起，真人经代理 `/server` 跨服手测、人眼复现跨服 bug；停后全部后端 + 代理收尾干净、端口不漏（见 docs/specs/fr-18-cluster-serve.md，ADR-0011）| P3 | 已交付@v0.4.0 |
| FR-19 | 持久模式可选并起 bot（人机混场）：`serve { }` 可选起场景 bot 把环境驱到某状态但**不**按结果文件收尾，挂住让真人同时连入同测；停时 bot + 后端 + 代理全收尾（见 docs/specs/fr-19-bot-mixed-serve.md，ADR-0011）| P3 | 已交付@v0.4.0 |
| FR-20 | 节点运行时注入：保持 `dependencies { }` 仅注入后端，为 backend / proxy 增加每节点 env 与模板目录、为 proxy 增加专属插件注入，并覆盖 v0.4.2 全部 E2E / serve 启动路径；以真实 BungeeCord 下游消费、旧 DSL 兼容且不引入 `provide` 为交付门禁（见 docs/specs/fr-20-node-runtime-injection.md）| P1 | 已交付@v0.5.0 |
| FR-21 | 多版本服务端拉起适配：增强 mc-testkit 支持 8 个代表版本（1.7.10 / 1.8.8 / 1.12.2 / 1.16.5 / 1.17.1 / 1.19.4 / 1.20.1 / 1.21.1）的 Paper 服务端拉起 + bot 协议支持——`ServerProperties.versionAwareOverrides`（版本感知键过滤 + level-type 转换）、`PaperConfigAdapter`（按版本生成 paper.yml / paper-global.yml / 跳过）、`JavaRuntimeSelector`（`MC_TESTKIT_JAVA_HOME_<版本段>` 覆盖 + `JAVA_HOME` 回退）、`MinecraftVersionGroup`（版本段分组查询）、bot 版本范围校验（1.7.10 跳过 bot + 告警，1.8.8+ 正常） | P2 | 已交付@v0.6.0 |
| FR-22 | 多版本代理与诊断型 JVM 编排：代理 DSL 增加独立 `version` 与 Java 运行时/JVM 参数声明，Velocity 支持 3.1.1、最新 3.x、4.1.0（含 Java 25）矩阵；后端/代理均可注入 `-javaagent`；提供消费方协议流量客户端与诊断 fixture 接线能力，[独立取证示例](../template/forensics/README.md)按两条连接核验合成插件消息与完整摘要，支撑 消费方的全平台网络取证和 Arthas MCP 真机验收，同时保持旧 DSL/env/任务向后兼容 | P1 | 已交付@v0.7.0 |
| FR-23 | 开放下载/运行基建为公开 API + 声明式外部制品源：把 `provision/` 中稳定的下载与运行能力（`PaperDownloadsApi` / `Downloader` / `WaterfallModuleProvisioner` / `File.sha256()`，连同已公开的 `ServerJarProvisioner` / `ServerLauncher` / `JavaRuntimeSelector`）开放给消费方，使其可**只复用底层、自建编排**而不必接受整体编排模型；并提供声明式的平台枚举之外制品来源（固定 URL / API 动态解析），覆盖第三方插件注入场景。两种形态均为加法变更，既有 DSL / 任务名 / env / 协议不变（见 [ADR-0017](adr/0017-provision-api-and-external-artifact-sources.md)、docs/specs/fr-23-provision-api-and-external-artifacts.md）| P2 | 已交付@v0.12.0 |
| FR-24 | 场景生命周期钩子：为 `scenario` 增加 `beforeScenario` / `readyScenario` / `afterScenario` 三个时序点的钩子，供消费方插入「起外部依赖进程 → 等它就绪 → 依赖服务端的初始化（审批 / 造数）→ 收尾」这类时序敏感动作，而无需自建整套编排；配套 `ExecHook` / `StopPidHook` / `HttpHook` / `SleepHook` / `HookChain` 五个内置实现（均可序列化，满足配置缓存）。收尾钩子在场景任务体内 `finally` 段执行（进程收尾之后），正常 / 失败 / 中断三路径都执行，且与 `beforeScenario` 按入口配对（早期形态挂 `finalizedBy`，双入口同跑时收尾被去重成一次导致进程漏收，后收口为体内配对）；`readyScenario` 仅集群场景提供，其他形态配置期报错不静默忽略。属加法变更（见 [ADR-0020](adr/0020-scenario-lifecycle-hooks.md)、接线机制收口见 [ADR-0031](adr/0031-scenario-hook-in-body-execution.md)）| P1 | 已交付@v0.14.0 |
| FR-25 | serve 附加控制台（PTY）：`serve { }` 可选声明 `attachConsole = true`，由框架用 pty4j（Windows 优先 ConPTY、必要时 WinPty fallback，Linux/macOS Unix PTY）把目标进程放进**伪终端**启动、并在就绪时打印一条可直接粘贴的 attach 命令；开发者在**另一个终端**运行随 jar 发布的客户端后，该终端即成为服务端**自己的**控制台——Tab 补全（含参数）、↑↓ 历史、←→ 行编辑、颜色、Ctrl+C 停服都是服务端 JLine 原生行为。PTY native backend 不可用时不阻断 serve，中文说明并退回「本终端行级补全」；默认关闭，既有行为与日志契约不受影响（见 docs/specs/fr-25-serve-attach-console.md、[ADR-0023](adr/0023-windows-pty4j-console.md)）| P3 | 已交付@v0.15.0 |
| FR-26 | 制品按 Maven 坐标解析：`dependencies { mavenPlugin("g:a:v") }` 声明依赖插件、`backend/proxy { mavenServer("g:a:v") }` 声明服务端/代理 jar，解析交给 Gradle 原生依赖解析（不自行解析 POM、不做传递依赖、不管仓库与鉴权），供制品不随公开仓库分发的场景在 CI 中直接取用。坐标配置期校验三段非空并拒绝动态版本与版本区间；服务端坐标解析出的 jar 镜像进 `<gradleUserHome>/caches/mc-testkit-jars/maven/…`，非快照坐标注册期先查镜像，命中即零仓库访问且可离线；`-SNAPSHOT` 坐标每次重新核对仓库并刷新镜像，避免新快照被旧镜像遮挡。解析优先级为 env `*_JAR` 覆盖 > `mavenServer(坐标)` > 内置下载；坐标只被真正需要注入依赖的任务捕获，配置缓存兼容（见 [ADR-0015](adr/0015-maven-coordinate-plugin-dependencies.md)、[ADR-0016](adr/0016-maven-coordinate-server-jars.md)）| P2 | 已交付@v0.11.0 |
| FR-27 | 待测插件产物来源可配置：`dependencies { pluginUnderTest(from = …) }` 直接声明待测插件 jar 的产物来源（接受 `project.files(…)` 可接受的任意输入，推荐传 `TaskProvider`），框架据此自动把产物任务接到 `prepareE2e<Key>` 等运行期任务上，消费方无需手写 `dependsOn`。解决用 shadow 插件产 fat jar 的消费方只能关掉 `jar` 任务、按任务名猜字符串接线的场景。与路径 / 环境变量形式**互斥**（同时声明时配置期中文报错），语义与优先级不变（见 [ADR-0025](adr/0025-plugin-under-test-artifact-source.md)）| P2 | 已交付@v0.15.0 |
| FR-28 | 依赖插件产物来源可配置 + 共享后端场景自动串行：`dependencies { plugin(from = …) }` 与上条同构，为依赖插件声明产物来源，用于依赖插件由独立子工程或其它任务产出的场景。并补齐 FR-04 在多场景共用同一后端时的调度缺口——按「场景 → 所属后端」归组，组内把后声明场景的全部运行期任务串到前一个场景之后，避免并发铺同一运行目录（`FileAlreadyExistsException`）或抢同一端口；组间不加约束以便不同后端并行（见 [ADR-0026](adr/0026-plugin-artifact-source-and-shared-backend-serial.md)）| P1 | 已交付@v0.16.0 |
| FR-29 | bot 原版 OP 提权：`bot { }` 新增显式开关 `op = true`（默认关），框架在起服前按 bot 用户名把该玩家写进后端运行目录的 `ops.json`，使机器人能以玩家身份执行需要 OP 的命令（`/gamemode` / `/give` / `/tp` / `/execute` 等），且走服务端真实的玩家权限检查路径。覆盖直连 / 经代理 / 集群 / 压测的每个后端；`ops.json` 的 `uuid` 按离线模式 `OfflinePlayer:<name>` 的 MD5 派生（写错会被服务端静默忽略）；消费方模板自带 `ops.json` 时**合并**而非覆盖；1.7.10 无 bot 时静默跳过（见 [ADR-0027](adr/0027-bot-command-channels.md)）| P1 | 已交付@v0.17.0 |
| FR-30 | 插件消息命令通道（`E2E_CMD` 协议）：新增一条 bot ↔ 桩的结构化命令通道，走 Minecraft 自定义 payload（plugin message），不走聊天。机器人发 `E2E_CMD:<token>:<id>:<command>`（v2，自 0.20.0 起；v1 帧 `E2E_CMD:<id>:<command>` 被拒），桩侧以**服务端 console 身份**执行并回 `E2E_CMD_DONE:<id>:<PASS\|FAIL>:<output>`。通道双闸 fail-closed 鉴权——每构建 SecureRandom 令牌经 env 下发桩与 bot、发送者玩家名须在本轮 bot 名单内，令牌不进日志/回执（见 [ADR-0030](adr/0030-cmd-channel-auth.md)）。解决「mineflayer 拿不到 console 身份」与「靠聊天文本解析命令结果既脆弱又不完整（`/save-all` 这类不写聊天）」两个缺口；不进聊天流、无 256 字长度上限、其他玩家不可见。与 FR-29 互补：OP 验玩家权限路径，本通道验 console 路径（见 [ADR-0027](adr/0027-bot-command-channels.md)）| P1 | 已交付@v0.17.0，v2 鉴权升级@v0.20.0 |
| FR-31 | 机器人命令执行 API：`@wcpe/mc-testkit-bot` 新增 `execCommand(bot, command)` / `execCommands(bot, commands)`，封装 FR-30 通道为「发一条命令 → 拿到结构化结果（成功与否 + 输出文本）」的一行调用，场景代码不再需要手写协议前缀、拼 id、解析聊天回显。超时、桩未装载、命令抛异常均返回明确失败原因而非静默挂起（见 [ADR-0027](adr/0027-bot-command-channels.md)）| P1 | 已交付@v0.17.0 |
| FR-32 | 场景级结果等待上限：`scenario { resultTimeoutSeconds = N }` 按场景声明编排等桩写出结果文件的上限（秒），默认 600（与此前写死的值相同，未声明的场景行为不变），配置期校验须 >0。直连、经代理、集群场景到点仍无结果即强制结束并判失败，压测场景在 `stress.durationSeconds` 之外再等这么久。解决场景自身就要跑 10 分钟以上（长时间负载、长观测窗口）时被写死的 600 秒截断、且无任何配置项可调的问题；场景 bot 与场景钩子后台进程的监管期限同样由它推出（再加 600 秒宽限），serve 的 bot 不设期限（见 docs/specs/fr-32-scenario-result-timeout.md） | P1 | 已交付@v0.18.0 |
| FR-33 | 后端持久运行目录：`backend { runDirectory = "run/s1" }` 声明后端在哪个目录起服（相对工程目录或绝对路径），声明即持久——编排不再每轮清空该目录，世界、插件数据、日志留给后续测试；每轮仍铺模板、重写权威配置与 bot `ops.json`、换上本轮插件（按清单移除上一轮注入的 jar，不动消费方自放的 jar），清掉 `server-libraries/` 与残留 pid，并复位上一轮经代理留下的转发开关。注册期拒绝工程目录本身或其上级、与 `<buildDir>/mc-testkit` 重叠、后端间共用或嵌套的目录；未声明的后端行为不变（见 docs/specs/fr-33-backend-run-directory.md） | P2 | 已交付@v0.18.0 |
| FR-34 | bot 与钩子的输出预算与结果目录输出所有权：bot 与场景钩子后台进程的输出按字节计入预算——单个日志到上限（默认 64 MiB）只截断该日志并告警，整个构建到上限（默认 1 GiB）判失败并收尾全部受监管进程（可经系统属性或 `MC_TESTKIT_E2E_` 环境变量调整、上界 16 GiB，日志与进程个数不设上限）；非零退出、超过监管期限、子孙进程继承管道、构建结束仍未收尾同样判失败，桩或导演已判 PASS 也一样；钩子拿不到预算时拒绝执行。结果目录记录最近一次构建的输出所有权（构建进行中时记着跑构建的 JVM），只在上一次构建可能仍有进程在写时拒绝接手（并保留记录、按情形给出恢复指引），已确认收尾干净的失败、以及没收尾就结束但没留下存活 bot 与钩子进程的构建只告警、不连坐后续构建；停任务与清理任务不接手，按进程台账跨构建收掉之前的构建留下的进程及记录里没停下的进程，之后的构建自动接手；固定名任务 `stopE2eProcesses` 让只有直连场景的工程也能这样收尾。服务端日志不在此列。见 docs/specs/fr-34-bot-output-budget.md、ADR-0029、API §3.7 | P1 | 已交付@v0.18.0 |
| FR-35 | driver 车道（通用进程驱动）：`scenario { driver { } }` 声明消费方自带的任意可执行命令（calcite 真客户端、压测器、外部探针），编排像管 bot 一样管它的生命周期——就绪门前拉起、场景结束必杀净（温和→`killTimeoutSeconds` 限时→强杀，杀不净判不可信）、产物同 bot 口径（`driver-<场景>-<角色>.log/.pid` + 台账 `driver/<key>`）。`argsFromFile` 从构建期冻结模板读参数、`launchAfterReady` 分阶段拉起（后端端口可连后由 verify 体内拉起）、`recordEvidence` 注入 `…RECORD=1`+`…RECORD_DIR` 录屏截图证据契约（ffmpeg/xvfb 可选链，依赖缺失降级不误判）。当前限直连单后端。见 docs/specs/fr-35-driver-lane.md、API §3.2/§3.3 | P1 | 开发中 |
| FR-36 | 受控重连原语：bot 断线重连延迟从硬编码 3000ms 开成两层可配——进程级契约 env `MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS`（缺省 3000 向后兼容崩溃接管）+ 场景级 `reconnectOnDisconnect({ delayMs })` 逐次覆盖（仅下一次重连生效），合法区间为整数毫秒 `[0, 2^31-1]`（Node 定时器上限，越界 / 小数 / 非整串整数回落）。该值保证**内核侧客户端重连等待**（自客户端 end 事件起计）；服务端实际离场时长由桩侧 `PlayerQuitEvent` → 重进的精确计时判定（经代理时后端判离线可能晚于客户端断开），使「玩家 quit → 离场 ≥N 秒 → 同身份重进」的会话状态机验收可表达（离场租约 TTL / 会话清场 / 重进恢复类生命周期场景的首钉，源自消费方生命周期票）；离场等待不挤占连接重试预算；同身份由离线模式 UUID 派生规则天然保证（同用户名即同 UUID）。`@wcpe/mc-testkit-bot` 升 0.4.0，模板新增 `quit-reconnect` 三态观测样例（quit 瞬间 / 离场期中段 / 重进后）。见 docs/specs/fr-36-controlled-reconnect.md、API §3.3/§4 | P2 | 开发中 |
| FR-37 | 直连或已验证的 BungeeCord 单服及双服场景中用 Kotlin 控制固定版本的 mcbot，支持多个角色、同质副本和可取消的多轮屏障，纯 JVM 消费方无需 Node.js。旧工程保留 Mineflayer，允许显式选择。[独立消费模板](../template/README.md)固定插件和程序版本，支持离线预置、能力诊断与原脚本回退。支持复用参数化场景片段，按实际声明的动作执行离线和连接级能力预检，拒绝时停止后续步骤。按 [Paper 直连版本表](specs/mcbot-capabilities.md#paper-直连)分别验证动作栏与系统消息、命令时的槽位和离场槽位。内部会话按角色收尾，支持[显式隔离单连接故障](specs/fr-37-parallel-barriers.md#角色故障策略)，默认要求全员成功。验收早到与延迟的 `E2E_READY`、消息订阅和等待。背包按修订和连接隔离。[切换后的交互恢复](specs/fr-37-world-recovery.md)核对旧引用失效、新世界位置、当前容器、服务端指定的实体、方块变化和同伴动作。重连重新核验出生和业务就绪，跨服按目标轮次验证，支持逐后端独立判定。插件消息场景在起服前核对频道能力，按角色和代次完成两轮独立字节交互及注销。命令示例按授权记录和实际状态判定，双角色分别验证允许与拒绝。多角色模板按身份核对槽位、全员共同在线窗口和独立离场记录。以服务端观测动作与离场、拒绝错误场景和过期回复、退出无残留为依据。见 [ADR-0032](adr/0032-kotlin-mcbot-runtime.md) 和 [ADR-0033](adr/0033-mcbot-multiple-roles.md) | P1 | 已交付@v0.29.0 |
| FR-38 | [运行库缓存](specs/fr-38-runtime-cache.md)在同一 Gradle 用户目录按内容共享。项目、版本和后端独立恢复，可预览和按策略回收对象、清单及历史验收资料，保护活跃实例和跨工作树引用。新工程可使用经过启动包验证的基础种子，异常中断不得造成残留混用或清单缩短。 | P1 | 开发中 |

> 状态取值：计划 / 开发中 / 已交付@vX.Y.Z。优先级：P1(MVP 或阻断真实消费者接入的关键项) / P2 / P3。
> 标 `已交付` 有门：该 FR 的 §6 / spec 验收标准全部满足、对应测试 / 实机验收通过后，才由 `sdd-release-version` 在发版时统一标 `已交付@vX.Y.Z`，过程中不得自行预标。

## 5. 非功能需求（NFR）

- **可移植**：不写死本机绝对路径；服务端/代理 jar 经内置下载模块下载或环境变量提供；他人/CI 拉下即可用。
- **幂等可重跑**：运行目录可清理重建；下载产物缓存复用，避免反复下载。
- **收尾干净**：后台进程（代理、集群后端、机器人）必被收尾杀掉，不残留占端口。
- **可观测**：中文分级日志；结果文件 + 各服/各机器人日志可定位失败原因。
- **离线/CI 友好**：关键 jar 可缓存或经环境变量覆盖，支持无网/弱网环境。
- **正确性优先**：编排不得让"未真正完成"的测试报成功（结果以桩写出的结果文件为权威）。
- **消费端兼容性**：插件构件可被 K1（Gradle 8.x / Kotlin 1.9）与 K2（Gradle 9.x / Kotlin 2.x）的项目消费——Kotlin 语言/API 版本锁 1.9，构建脚本 KTS、实现纯 Kotlin（见 ADR-0005）。

## 6. 验收标准

- [x] 首个接入项目接入本插件后，`e2eSmoke` 与「经 Waterfall 代理购买」场景均 PASS（2026-08-31 自举实机验收：`e2eSmoke` 与 `e2eExampleBotViaPx`（经 Waterfall 代理 + bot 驱动场景）实测 PASS，Paper 1.20.1 + Waterfall 1.20；「购买」为消费方业务断言，其经代理链路已由自举等价场景验证，业务层断言待真实下游确认）。
- [x] 插件应用后配置期任务图无环、任务名稳定、缺依赖时报中文明确错误（由 TestKit 集成测试全绿覆盖：`NodeRuntimeInjectionFunctionalTest` / `McTestkitContractTest` 等，完整构建 312 测试通过；本次消费者工程应用期任务注册与运行正常）。
- [x] 一个全新项目按 `template/` 照抄，能在较短时间内（手动验收）跑通一个最小场景（2026-08-31 自举实机：消费者工程即由 `template/harness` 桩 + `template/bot` 机器人照抄组装，`e2eSmoke` / `e2eExampleBotWithBot` 实测 PASS）。
- [x] 后台进程在任务结束/失败后均被收尾，端口释放、无残留（2026-08-31 自举实机：5 个场景（smoke / example-bot 直连 / 经代理 / 集群跨服 / 多 bot）跑完后，运行目录全部 pid 文件对应进程已灭、5 个 mineflayer bot 全灭、端口 25665/25666/25677 全部释放）。
- [x] 集群/压测下各后端经 `MC_TESTKIT_E2E_BACKEND_NAME` 收到各自声明名，消费方据此派生**不同** `server-id`（FR-12）；smoke 结果含 `backendName=s1`、集群到达服结果含其服名（2026-08-31 自举实机：`smoke.properties` 含 `backendName=s1`，`cross-server.properties` 含 `backendName=s2` + `arrivedServer=Paper`，桩确认 bot 经代理到达本服）；下游跨服一致性 / 转服不丢数据断言由消费方桩查共享 DB 自证——自举桩用自带判定（非共享 DB），该部分待真实下游闭环（与 fr-16 实机项同挂）。
- [x] FR-20 以真实 BungeeCord 消费验证为交付门禁：下游代理插件经代理节点专属声明成功加载，backend / proxy 每节点 env 与模板分别生效；旧 DSL 与 `dependencies { }` 仅后端注入语义不回归；公共 DSL / 任务不引入 `provide`（**真实消费与完整构建已确认**）。
- [x] FR-22：同一消费项目可分别拉起 Velocity 3.1.1、最新 3.x（固定为 3.5.1）、4.1.0 并选择匹配 Java（4.1.0 使用 Java 25）；backend/proxy 节点 JVM 参数能传入 `-javaagent` 且不泄露本机路径到公共契约；真实协议流量与诊断 fixture 结果仍由 harness 结果文件判定；旧 DSL、任务名及 `MC_TESTKIT_E2E_` 冻结契约全部回归通过。
- [x] FR-02 thin jar 启动：运行目录带注入运行库目录 `server-libraries/` 的构件按 `-cp <启动器 jar> <Main-Class>` 拉起，`Class-Path` 条目按 UTF-8 百分号编码（含空格 / 中文路径不被截断）；自包含 jar、paperclip 主入口（含 1.8.8–1.17.1 的 `io.papermc.paperclip.Paperclip`）、读不出 `Main-Class` 三种情况退回 `-jar`；paperclip 自有的 `libraries/` 不参与 classpath；既有启动路径与全部单测回归通过；`-jar` / `-cp` 路径相对运行目录给出并附回归用例（Windows 命令行传参会把非 ASCII 字符换成 `?`，绝对路径里的中文会让 jar 找不到）（**单测维度**；thin jar 平台的真实拉起待下次实机维度一并确认）。

## 7. 分期（路线）

各期只描述**主题 / 目标**；具体哪个 FR 属于哪期，以 §4 FR 表的优先级列为唯一来源。

- **第一期（MVP）**：把核心立起来——Gradle 编排插件（Paper/Folia/Spigot 后端 + Velocity/Waterfall/BungeeCord 代理）+ 脚手架模板，以首个接入项目跑通。
- **第二期**：在第 2 个真实消费者验证后抽出可发布的共享桩 / 机器人库。
- **第三期**：完善——更多拓扑形态、并发压测沉淀、持久手测/沙盒模式（serve）、文档与示例丰富。

> 期是粗粒度路线图横轴，数量很少；一期含很多 FR、跨很多版本。某期是否完成看 §4 表里该期 FR 状态是否都 `已交付`。

## 8. 术语表

- **后端（backend）**：承载游戏逻辑的服务端（Paper/Folia/Spigot，见 ADR-0013）。
- **代理（proxy）**：玩家入口、转发到后端的代理（Velocity/Waterfall/BungeeCord）。
- **拓扑（topology）**：一次测试里代理与后端的组合与路由关系。
- **桩插件（harness）**：装进被测后端、装备玩家/驱动场景/判定结果的测试用服务端插件。
- **机器人（bot）**：基于 mineflayer 的 Node 程序，模拟真实玩家入服驱动场景。
- **场景（scenario）**：一次端到端用例（如「购买成功」「购买中退出」「持续压测」）。
- **控制协议**：机器人与桩之间的约定消息（如 `E2E_READY` / `E2E_STRESS_RESULT`）。
