# 运维手册：mc-testkit

> 本项目是一个 Gradle 插件（开发期工具），不部署到服务器。这里给「构建 / 发布 / 升级 / 回滚 / 排障」操作指南，以及它作为工具运行时的常见故障处置。运维方式变化时更新。

## 1. 构建与发布

> 完整发版流程见 `docs/CONTRIBUTING.md` §8。**发布由 CI 完成**——本地不再手工 `publish`、不手工建 Release。

### 1.1 日常构建与校验（本地）

- **构建**：`./gradlew build`（含 ktlint 风格检查 + 全部单元 / TestKit 测试）
- **测试**：`./gradlew test`
- **本地校验**：`./gradlew :tasks` / `:help`（确认插件配置期无错、任务注册正常）
- 交付物 = 发布到 Maven 的 Gradle 插件构件（插件 jar + 插件标记），源码即真源（git）。

### 1.2 发布（打 tag 触发 CI）

1. **发版提交（可直推，免 PR）**：把 `CHANGELOG.md` 的 `## [未发布]` 段定稿为 `## [X.Y.Z] - YYYY-MM-DD`，根 `VERSION` 改成 `X.Y.Z`，单条提交 `chore(release): 发布 X.Y.Z` 后直接推 `master`（[ADR-0028](adr/0028-pr-gating-by-change-nature.md)；发布流程本身会再跑一遍完整验证门）。
2. **打 tag（唯一的手工动作）**：`git tag vX.Y.Z && git push origin vX.Y.Z`
3. **CI 自动完成**（[.github/workflows/release.yml](../.github/workflows/release.yml)）：校验 tag 与 `VERSION` 一致（`CHANGELOG` 缺段仅告警）→ 重跑验证门 → 发布**根插件**与 **`harness-core`** 构件到 maven.wcpe.top → 建 GitHub Release（**正文由 GitHub 从 PR 自动生成**）。

> **`harness-core` 是独立版本的共享构件**，不在根工程（root `settings.gradle.kts` 刻意不 include 它），故 `./gradlew publish` 覆盖不到，发布步骤单独用 `-p harness-core` 执行。它的版本号（`harness-core/build.gradle.kts` 的 `version`）与插件 tag **独立演进**，工作流不做 tag 比对，只做「远端已存在该版本则跳过」的幂等判断——Maven 构件不可覆盖，重复发布会红掉整条链。消费方的桩插件 / `template/harness` 按版本号依赖它，所以**发版时必须一起发**，否则会出现「模板与文档已引用新版本、远端却没有」的错位，消费方解析失败且看不出原因。

> **`@wcpe/mc-testkit-bot` 同理**（`bot-core/package.json` 的 `version`，发布到 maven.wcpe.top 的 **npm-release** 源）。它此前完全没有进入任何 CI 工作流，只能靠手工 `npm publish`——于是 `0.1.0` 之后新增的 `lib/commands` / `lib/exec` 长期没发出去，而模板已 `import` 它们，消费方装完模板一跑就报模块找不到。现已纳入 `release.yml`，同样按「远端已有该版本则跳过」保证幂等（npm 版本不可覆盖）。消费方安装该包需先声明作用域源：`@wcpe:registry=https://maven.wcpe.top/repository/npm-release/`（**匿名可读**，安装不需要凭据；只有 `npm publish` 需要，凭据复用 `WCPE_MAVEN_USERNAME` / `WCPE_MAVEN_PASSWORD`）。

**发布凭据**（只存 GitHub，不入库）：

| 名称 | 承载位置 | 用途 |
|---|---|---|
| `WCPE_MAVEN_USERNAME` | 仓库 Settings → Environments → **release** → secrets | 发布到 maven.wcpe.top 的账号 |
| `WCPE_MAVEN_PASSWORD` | 同上 | 对应密码 / 访问令牌 |

本地开发若需手工试验 `./gradlew publish`，可经 `~/.gradle/gradle.properties` 或同名环境变量提供这两个值（构建脚本两者都读），但**正式发布一律走 CI**。

### 1.3 CI / 实机 E2E

| 工作流 | 触发 | 内容 |
|---|---|---|
| `ci.yml` | 每个 PR + `master` 推送 | 插件构建 + ktlint + 单元/TestKit；模板 bot 静态检查。**是合并门禁**（master 分支保护的必需检查）。**不**拉起真实服务端 |
| `release.yml` | **推 `v*` tag** | 校验版本一致 → 重跑验证门 → 发布根插件与 `harness-core` 到 maven.wcpe.top，以及 `@wcpe/mc-testkit-bot` 到 npm 源 → 建 GitHub Release。**三个构件的发布与建 Release 全部幂等**（远端已有该版本则跳过），故失败后修好凭据重跑不会因「重复发布 / Release 已存在」再次变红 |
| `e2e.yml` | **仅手动**（Actions → E2E → Run workflow） | 并行矩阵：Paper 10 代表版本 `e2eSmoke` + Waterfall 全场景 / BungeeCord 集群 / Velocity 代理 / Folia 烟雾 |

实机 E2E 会下载服务端/代理 jar；工作流用 `actions/cache` 复用 `~/.gradle/caches/mc-testkit-jars`。**发版前应手动跑一遍 E2E**（`testing-and-quality.md`）。矩阵与缓存设计见 `docs/specs/e2e-parallel-matrix.md`。

## 2. 升级

- 遵循 SemVer。消费方升级只需改其 `plugins { id("top.wcpe.mc-testkit") version "X.Y.Z" }`。
- 破坏性变更（DSL/任务名/环境变量）升 major，并在 `CHANGELOG.md` 写明迁移步骤。

## 3. 数据备份与恢复

- 本项目**无持久化数据**：唯一真源是 git 仓库的源码与文档。
- "备份" = 远程仓库；"恢复" = 重新 clone。运行期产物（运行目录/日志/结果/缓存）均可重建，不需备份。

### 恢复演练
- 不涉及有状态数据，无需恢复演练。验证"可重建"即：clean 后重新构建并跑一次 E2E 能通过。

## 4. 回滚

- 代码回滚优先 `git revert`（经 PR 合入，不改写已 push 历史）。
- 已发布版本有问题：消费方降回上一个良好版本；必要时从发布 tag 切 `hotfix/*` 出补丁版（补丁版同样走「发版 PR → 打 tag → CI 发布」）。
- **Maven 已发布构件不可覆盖**：修好问题只能发新版本号（如 `0.12.1`），不要试图重推同一个 tag / 版本号。

## 5. 排障

### 5.1 本项目构建 / 发布
- 配置期报缺依赖/路径：按中文报错补齐对应环境变量或 jar 路径。
- **release 工作流报「缺少发布凭据」**：在仓库 Settings → Environments → `release` 配置 secrets `WCPE_MAVEN_USERNAME` / `WCPE_MAVEN_PASSWORD`（见 §1.2）。
- **release 工作流报 tag 与 VERSION 不一致**：先把 `VERSION` 改成该版本号并推向 `master`（发版提交，免 PR），再重新打 tag（不要移动已推送的 tag，改发新版本号）。
- **release 工作流告警 CHANGELOG 缺该版本段**：不阻断发布（Release 正文由 PR 自动生成），但请补上——把 `## [未发布]` 段定稿为 `## [X.Y.Z] - YYYY-MM-DD` 后推向 `master`（纯文档提交，免 PR），避免未发布段累积、CHANGELOG 与发布史脱节。
- **Release 正文不理想**（如需人工润色或补充说明）：Release 正文由 PR 自动汇总，改正文即改 PR 描述；也可事后 `gh release edit vX.Y.Z --notes-file <文件>` 手工覆盖（仅影响该 Release 的正文，不影响已发布构件）。
- **PR 合并按钮不可用**：看分支保护的必需检查是否全绿（`构建与测试（插件）` / `静态检查（模板 bot）`）；检查名若被改名需同步更新分支保护规则。
- 发布失败（网络 / 仓库拒绝）：检查 maven.wcpe.top 可达性与凭据权限（`maven-releases` 仓库的写权限）。

### 5.2 作为工具运行 E2E 时（消费方常见故障）
- **反复下载服务端/代理**：检查内置下载缓存目录是否被清；首次需联网，之后复用。
- <a id="runtime-cache"></a>**运行库缓存管理**
  - 默认后端在 `<根工程>/.gradle/mc-testkit/server-base/<后端名>/` 存放版本清单。新对象位于 `<GRADLE_USER_HOME>/caches/mc-testkit-runtime/v1/objects/`，与服务端下载缓存 `mc-testkit-jars` 独立。使用相同 Gradle 用户目录的多个工程可以复用内容。不同用户目录各存一套。
  - 单独 prepare 只做目录、模板及注入准备。默认后端不复制模板的 `cache/taboolib/<组名>/binary` 扫描结果。切换前确认自定义钩子不依赖此前已经恢复的库。非空残留隔离到 `build/mc-testkit/interrupted-<后端>-*`，由使用者在确认无需排查后处理，执行 clean 前另存需保留的文件。
  - 解析到实际启动包后，按项目清单、全局基础种子、冷启动依次选择，日志给出来源与恢复文件数。Paperclip 启动包的库和版本清单摘要必须与实际对象一致。若原版包没有由 Loom 提供且符合下载上下文，也可以进入种子。种子路径为 `<GRADLE_USER_HOME>/caches/mc-testkit-runtime/v1/seeds/`。项目级 purge 后仍可能命中种子。完全冷启动对照应使用新的 Gradle 用户目录和新工程目录，并单独控制 Loom。不要为了做对照而清空共享对象。
  - 启动前按清单校验并补齐运行库。启动期间各后端使用私有文件，支持写时复制的文件系统可减少实际复制。不同工程并发仍应使用各自的工作目录和端口。不要把两个任务指向同一个可写运行目录。
  - 终态任务自动触发 `syncE2eRuntimeCache`，成功写入清单后释放本轮已停机后端中与共享对象逐字节相同的文件，包括 JAR、校验文件和资源，并移除框架的 Paperclip 引导副本。即使场景失败也会尝试回写。单独同步只处理与当前配置匹配、已由新版准备的目录。自定义 `runDirectory`、代理及注入目录 `server-libraries` 不参加。
  - 使用 WCPE Loom 时，Paper 或 Folia 的 Paperclip 若声明了原版包校验值，启动前可只读复用 `<GRADLE_USER_HOME>/caches/fabric-loom/<版本>/minecraft-server.jar`。已设置 `-Dfabric.loom.cache.dir=...` 时只查该目录。保留已有运行文件，只在缺失时复制到私有临时文件，同时计算实际复制字节的摘要，按 Paperclip 的 `META-INF/download-context` 校验 SHA-256 后使用。未命中或校验失败时保留原有启动流程。
  - 停服时，若 Loom 仍保存内容一致的原版包，mc-testkit 不再为它写入新对象。后续清理 Loom 可能需要 Paperclip 重新下载原版包，离线使用时请保留该文件。已有的 mc-testkit 对象仍按原策略回收。Loom 的解包、映射和补丁产物不参与，清理任务也不会写入 Loom。
  - 若需保留其它工作树引用和失败证据，请先用 [previewE2eRetention](#retention) 预览。后述强制淘汰任务不受这些保留策略约束。
  - `./gradlew e2eRuntimeCacheInfo` 查看共享库对象数、字节数、种子索引数（存在不代表全部引用有效），以及本项目所有清单的引用、不同内容及缺失对象数。
  - `./gradlew purgeE2eRuntimeCache` 清理当前子项目的新清单。要让默认后端冷启动，还需在停机后清理对应运行目录。旧版目录缺少版本标记，升级后首次运行按冷启动处理。确认无人使用后再清理旧版的四个子目录，保留新版 `.index` 文件。
  - `./gradlew pruneE2eRuntimeCache -PmcTestkit.cacheMaxAgeDays=30 -PmcTestkit.cacheMaxMiB=4096` 先按最后使用时间，再按剩余总容量回收最旧的对象。两个参数可以单独使用。数值为非负整数，容量设为 0 会清空共享对象。最后使用时间按小时更新。此操作影响整个 Gradle 用户目录，运行中的私有副本不受影响，缺失对象的清单在下次准备时会失效，可能需要重新下载。离线环境请先确认可重新提供运行库。
- **服务端起不来且报 `ClassNotFoundException`**：先看运行目录的 `<key>.log`，再看启动日志里的选路行（`按自包含 jar 启动` / `按运行库 classpath 启动`）。运行目录带注入运行库目录 `server-libraries/` 的构件走后者，依赖由 `.mc-testkit-<key>-classpath.jar` 的清单给出；该清单是**启动时刻**的快照，运行库有变动需重跑任务重建。paperclip 自有的 `libraries/` 不参与 classpath（它是服务端自己的运行库目录，跨轮保留只为省重复下载）。
- **端口占用 / 残留进程**：框架在**起服前会做端口预检**——端口被占即在起服前中文失败，报错里直接给出该端口与按端口排查的命令（Windows `netstat -ano | findstr :<端口>`；Linux `ss -ltnp | grep :<端口>`），不会再出现「日志先报端口已就绪、随后服务端 `bind(..) failed: 地址已在使用`」那种误导形态。清理分三种情形：
  1. **先跑停任务**：`./gradlew stopE2eProcesses` 任何工程都有（只有直连场景的工程也有），它**按进程台账**收掉之前的构建留下的逃逸进程（服务端、代理、bot、场景钩子进程都登记，pid 文件已随运行目录清理丢失也能找回），核对身份后连同子孙进程一起收掉，再收掉 `output-run.state` 里记着的、上一次失败构建收尾时没停下的进程；它不按 pid 文件停，也不碰本次构建仍在监管的进程，和场景写在一起（`./gradlew stopE2eProcesses e2e<Key>`）就是先收尾再开跑。有配套停任务时（`stop<Key>Serve` / `stop<Key>Cluster` / `stop<Key>Stress` / `stopProxy<Proxy>`）也可以跑它：它先让进程监管停掉本次构建起的 bot 与钩子进程、按 pid 文件收该场景的服务端与代理，再做同样的台账兜底。停任务都不接手结果目录，结果目录被拒绝接手时也照常能跑。台账落 `<工程>/build/mc-testkit/results/process-ledger.properties`，可安全手工删除（删掉只失去「收尾上一轮逃逸进程」的能力，不影响后续起服）。
  2. **台账记录被跳过**：若日志出现「命令行与登记特征不符，已跳过」，说明该 pid 已被操作系统复用于无关进程——框架**刻意不杀**（避免误伤你自己起的服务端），此时按上面的端口命令手工确认后再处理。
  3. **收尾后端口仍被占**：停任务会明确告警并列出端口。这一般是两种情况：用户自己手工起的服务端，或台账也丢了的历史残留（早于本能力版本）。按端口命令查明的 pid 手工结束即可。
- **bot / 钩子日志末尾有 `[OUTPUT_LIMIT]` 行**（FR-34，契约见 [`API.md`](API.md) §3.7）：
  1. `limit=per-sink`：只是这个日志超过单个日志上限（默认 64 MiB）被截断，后面的输出没落盘；不影响判定，构建结束时会告警截断了几个。要看完整日志就调大 `-Dmc.testkit.bot.log.limit.bytes=…`（或 `MC_TESTKIT_E2E_BOT_LOG_LIMIT_BYTES`）。
  2. `limit=run`：整个构建的 bot / 钩子输出合计超过上限（默认 1 GiB），任务以 `RUN_FAIL: OUTPUT_LIMIT limit=run sink=<日志>` 失败，全部 bot 与钩子进程已被停掉。`sink=` 是跨过上限的那一个，不一定是写得最多的；先看哪些日志最大，降低它们的日志级别，确实需要再调大 `-Dmc.testkit.bot.log.runLimit.bytes=…`（或 `MC_TESTKIT_E2E_BOT_LOG_RUN_LIMIT_BYTES`）。
- **任务报 `RUN_FAIL prior-output-owner-not-successful`**：结果目录的上一次构建可能还有进程在写，本次不接手。构建被强杀后，只要台账里没有它留下的仍存活的 bot 与钩子进程，下一次构建会告警后直接接手，不会报这个错。报错按说明给出恢复办法（全表见 [`API.md`](API.md) §3.7）：
  1. `owner=ended ledger-live=<个数>`（构建被强杀或断电，台账里还有它的 bot 或钩子进程，报错列出它们）或 `live=<pid>@…`（上一次失败、收尾时没停下的进程仍存活）：跑 `./gradlew stopE2eProcesses`（见上条，它不受这道检查拦截），再重跑即可，下一次构建会自己接手。
  2. `owner=<pid>@<启动毫秒>`：持有记录的构建还在跑，多为同一工程的另一个构建，等它结束；确认没有构建在跑、只是 Gradle 守护进程卡住时，先 `./gradlew --stop`。
  3. `owner=unrecorded`（旧版本写下的 `RUNNING`）、`live=unknown` 等无法自动确认的：跑完停任务、按上条的端口 / 进程命令确认没有残留后，删掉报错里给出的 `output-run.state` 再重跑。
- **机器人连不上**：看机器人日志（端口未就绪/被踢）；经代理时确认机器人协议版本已固定为后端版本（编排默认处理），以及后端 BungeeCord 模式配置已生效。
- **serve 终端里 Tab 没候选 / ↑↓ 没历史**：Tab 补全的候选取自「服务端命令表 + 本控制台历史」。若就绪日志出现「未取到服务端命令表」，说明该平台控制台没有 `help` 命令（实测 BungeeCord / Velocity 没有，Paper / Spigot 有），此时候选只用历史命令——敲过几次后即可补全。历史文件在 `build/mc-testkit/results/serve-console-history-<serve>.txt`，删掉只会清空历史、不影响起服。命令表抓取失败不影响 serve 本身；要看抓取到了什么，翻运行目录的 `<后端名>.log`（`help` 输出只写日志、不回放控制台，避免刷屏）。
- **serve 终端里左右键 / Home / End 没用**：Gradle 的控制台按行转发、不做行内编辑，这些键拿不到编辑语义（服务端在管道 stdin 下也没有终端）。框架会明确提示并**不下发**该行；改已敲的内容请用退格，或 `Ctrl+U` 清行后重输（`↑` 可调出历史并重跑）。
- **依赖服务不可用**：被测插件依赖的数据库/Redis 等需先就绪（如本地容器已启动、端口/凭据匹配）。
- **想要「原版控制台」（Tab 补全含参数、行编辑、颜色）**：在 serve 声明里加 `attachConsole = true`（FR-25）。就绪时会打印一条 `java -cp … ServeConsoleAttach --port … --token …` 命令，**在另一个终端**运行它即可——那个终端就是服务端自己的控制台；`Ctrl+]` 断开附加（服务端继续运行），`Ctrl+C` 停服（同原版）。
  - 若日志出现「PTY 分配器不可用 / 探测失败」：说明 pty4j 原生后端（Windows ConPTY/WinPty 或 Unix PTY）加载/创建失败，附加控制台用不了，serve 自动退回「本终端行级补全」，不影响起服。
  - 开启后 `<key>.log` 记的是服务端的**终端流**（带 JLine 转义与提示符重绘，已去 ANSI）——这是服务端真拿到终端的必然结果；`grep`/`cat -v` 仍可读。控制台视图会自动去掉提示符残留。
  - 同一时刻只允许**一个**附加终端（两个终端抢同一个 pty 会互相踩）；后连的会被拒绝并在日志里说明。
  - attach 后终端显示错乱 / 卡住：按 `Ctrl+]` 退出即可（客户端会恢复终端设置）；若客户端被强杀导致终端留在原始模式，执行 `stty sane` 恢复。
- 详细排障随 `template/` 的 README 提供（针对具体场景）。

<a id="retention"></a>
### 查看并回收缓存和验收资料

在消费工程先执行只读盘点。传入相同参数即可先看预览再决定是否回收。

```bash
./gradlew previewE2eRetention
./gradlew previewE2eRetention -PmcTestkit.indexMaxAgeDays=30 -PmcTestkit.seedMaxAgeDays=60 -PmcTestkit.cacheMaxMiB=4096
./gradlew pruneE2eRetention -PmcTestkit.indexMaxAgeDays=30 -PmcTestkit.seedMaxAgeDays=60 -PmcTestkit.cacheMaxMiB=4096
```

盘点列出归属、文件名、逻辑字节、最后使用时间和保留原因或预计回收量。共享对象额外按实际 SHA-256 汇总唯一内容。最近使用取最后修改时间，对象和命中清单的时间刷新粒度为一小时。文件系统分配、写时复制和仍被进程打开的文件会影响实际腾出的空间。执行前会重新加锁盘点，最终列出本次完成回收的逻辑字节。失败中断后可以原参数重跑。

参数统一带 `-PmcTestkit.` 前缀。天数和容量为非负整数，未指定的类别保留。零天表示立即过期。执行回收至少要指定一项天数或容量。

| 参数 | 作用范围 |
| --- | --- |
| `cacheMaxAgeDays`、`cacheMaxMiB` | 共享库按最近使用时间优先清理无引用对象。受保护对象可能使容量仍超过上限 |
| `indexMaxAgeDays` | 当前子项目的运行库清单与对应匿名引用 |
| `seedMaxAgeDays` | 同一 Gradle 用户目录的全局基础种子，过期后新工程可能需要冷启动 |
| `temporaryMaxAgeDays` | 共享库和历史结果目录下由框架原子写入留下的临时文件 |
| `archiveResults=true` | 下次替换同场景的结果文件前，将旧文件复制到 `build/mc-testkit/history`。默认关闭，随 `clean` 清除 |
| `reportMaxAgeDays`、`keepRecentSuccesses` | 过期成功报告，每个场景最近成功记录默认保留一份。保留数可指定为零 |
| `failureMaxAgeDays` | 历史失败报告及带本工程隔离完成标记的中断现场，独立于成功报告 |
| `autoPrune=true` | 显式开启在本工程后端收尾后的维护，使用上述参数，默认关闭 |

需要长期保留某一项时，在项目清单、种子、对象、历史报告或中断目录同级创建同名加 `.keep` 的文件。中断目录内的 `.keep` 也有效。标记仅约束上述保留任务，无法阻止 Gradle 的 `clean`、旧的强制淘汰或手工删除。正式归档请另行保存。

回收跳过正在使用或状态不明的现场，保护仍被其它工程和保留种子引用的对象。旧版未登记对象、引用损坏、摘要不符和未知归属均保留。移走工作树前可在原项目运行 `purgeE2eRuntimeCache` 释放其清单和引用。不会搜索任意工作树，也不会清扫源码、工程 `.tmp`、其它工具的缓存、显式持久目录或当前场景结果。维护根有符号链接或与持久目录重叠时应先检查布局。历史报告可能包含业务信息，勿直接公开。
