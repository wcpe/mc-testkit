# 架构决策记录（ADR）

记录本项目的重大架构决策：背景、决策、理由、后果与被否的备选。每条决策一页，便于后来者理解"为什么是这样"。

| 编号 | 决策 | 状态 |
|---|---|---|
| [0001](0001-gradle-plugin-and-self-provisioning.md) | 以 Gradle 插件形态构建，自实现服务端/代理的下载与运行 | 已接受 |
| [0002](0002-plugin-and-template-only.md) | 本期只做编排插件 + 脚手架模板，不发布共享桩/机器人库 | 已被 0014 取代 |
| [0003](0003-p1-platform-scope.md) | 平台范围：Paper/Folia 后端 + Velocity/Waterfall/BungeeCord 代理（不含 Spigot/Bukkit/Sponge）| 已被 0013 取代 |
| [0004](0004-orchestration-model.md) | 前台被测后端 + 后台代理/集群 + pid 收尾 + 环境契约固化 | 已接受 |
| [0005](0005-kotlin-language-version.md) | Kotlin 语言/API 版本锁 1.9，兼容 K1 与 K2 | 已接受 |
| [0006](0006-public-contract-conventions.md) | 对外契约命名约定（env 前缀 / 任务命名 / 控制协议 / 结果文件） | 已接受 |
| [0008](0008-cluster-and-stress-dsl.md) | 集群/压测以「扩展 scenario 块」表达，编排走「后台多后端 + 轮询结果文件」（补充 0006/0004） | 已接受 |
| [0009](0009-multi-bot-per-scenario.md) | 单场景多 bot：扩 scenario 的 bot 声明加 `count` + `bot("角色")`，复用既有 env/任务名（补充 0008） | 已接受（决策 4 的 bot 收尾方式被 0029 取代） |
| [0010](0010-velocity-modern-forwarding.md) | Velocity modern forwarding（共享 secret + 单端口 → 不支持压测钉服，补充 0004/0008） | 已接受 |
| [0011](0011-persistent-serve-mode.md) | 持久/挂起手测模式：`serve` 顶层块 + 非自停生命周期（补充 0004） | 已接受 |
| [0012](0012-proxy-runtime-and-javaagent.md) | 代理版本、独立 Java 运行时与 Java Agent 注入（补充 0010） | 已接受 |
| [0013](0013-spigot-backend-support.md) | 把 Spigot 后端纳入平台范围（受控公共构件源 + 多源回退 + 溯源，取代 0003） | 已接受 |
| [0014](0014-shared-harness-bot.md) | 发布共享桩协议胶水库 harness-core 与机器人内核包 bot-core（取代 0002 的「暂不发布」条款） | 已接受 |
| [0015](0015-maven-coordinate-plugin-dependencies.md) | 依赖插件制品按 Maven 坐标解析，交给 Gradle 原生依赖解析（限定捕获范围以兼容配置缓存） | 已接受 |
| [0016](0016-maven-coordinate-server-jars.md) | 服务端 / 代理 jar 支持按 Maven 坐标解析（注册期查镜像以真正短路解析，镜像进 mc-testkit-jars） | 已接受 |
| [0017](0017-provision-api-and-external-artifact-sources.md) | 开放下载/运行基建为公开 API，并引入声明式外部制品源（固定 URL / API 动态解析） | 已接受 |
| [0018](0018-ci-release-and-pr-gating.md) | 发布流程改为「分支保护 + PR 门禁 + 打 tag 触发 CI 发布」 | 已接受（决策 1 的「一切改动必须走 PR」被 0028 取代） |
| [0019](0019-release-notes-from-prs.md) | Release 正文改为「GitHub 从 PR 自动生成」（补充 0018） | 已接受 |
| [0020](0020-scenario-lifecycle-hooks.md) | 场景生命周期钩子：beforeScenario / readyScenario / afterScenario 三个时序点，含失败路径收尾保障 | 已接受 |
| [0021](0021-serve-console-line-completion.md) | serve 控制台采用「框架侧行级补全 + 历史」，不引入 PTY（补充 0011） | 已接受（PTY 一条被 0022 部分修正） |
| [0022](0022-serve-attach-console-pty.md) | serve 附加控制台：给服务端分配 PTY，另开终端 attach 得到原版控制台 | 已被 0023 取代 |
| [0023](0023-windows-pty4j-console.md) | serve 附加控制台改用 pty4j，跨平台支持 Windows ConPTY | 已接受（决策 2 的 provider 构件被 0024 取代） |
| [0024](0024-attach-console-jline-native-provider.md) | attach 客户端的 JLine 原生 provider 改用 terminal-jni（按 JLine 3.30 运行期注册约定，修正 0023 决策 2） | 已接受 |
| [0025](0025-plugin-under-test-artifact-source.md) | 待测插件产物来源可配置：`pluginUnderTest(from = …)` + 与字符串形式互斥（配置期中文报错）+ 框架自动建立产物任务依赖（扩展 0015） | 已接受 |
| [0026](0026-plugin-artifact-source-and-shared-backend-serial.md) | 依赖插件产物来源 `plugin(from = …)`（扩展 0015）+ 共用同一后端的场景自动串行（补齐 FR-04 的多场景并行缺口） | 已接受 |
| [0027](0027-bot-command-channels.md) | bot 命令执行通道：原版 OP 提权（`bot { op = true }`）+ 插件消息 console 通道（`E2E_CMD` 协议）+ 机器人侧 `execCommand` 封装 | 已接受 |
| [0028](0028-pr-gating-by-change-nature.md) | PR 门禁按变更性质分级：发版提交与纯文档更新可直推 `master`，代码修复 / 功能 / 重构仍必须走 PR（取代 0018 决策 1） | 已接受 |
| [0029](0029-bot-output-budget-and-run-ownership.md) | bot 与钩子进程的输出走管道 + 字节预算（单个日志超限只截断，整次构建超限判失败）；结果目录记录输出所有权，只在上一次构建可能仍有进程在写时拒绝接手；停任务不接手，按进程台账跨构建收掉 bot 与钩子进程（取代 0009 决策 4 的 bot 收尾方式） | 已接受 |

[ADR-0032](0032-kotlin-mcbot-runtime.md) 直连 Bot 可选 Kotlin 控制的 mcbot（已接受）

[ADR-0033](0033-mcbot-multiple-roles.md) 直连场景共享 mcbot 进程

[ADR-0034](0034-runtime-object-store.md) 按内容共享运行库，按项目和版本恢复

[ADR-0035](0035-mcbot-proxy.md) 原生机器人重连与代理切服（拟议）

[ADR-0036](0036-backend-takeover.md) 双后端故障接管与退出证据（拟议）

[ADR-0037](0037-runtime-seeds.md) 从启动包声明生成跨工程基础种子

[ADR-0038](0038-runtime-retention.md) 保留跨项目运行库引用和独立验收证据

> 模板：状态 / 背景 / 决策 / 理由 / 后果 / 备选方案。

> **别慌通读**：ADR 有意稀少（只为重大决策写），理解现状看 [`../ARCHITECTURE.md`](../ARCHITECTURE.md)，ADR 只按需查"为什么"；被取代的归档不打扰，当前架构 = 未取代的活跃集。增长过快是滥写信号——日常变更归 PRD 状态列 + CHANGELOG。
