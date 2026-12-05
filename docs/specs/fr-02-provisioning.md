# 功能规格：内置服务端/代理下载与运行

> 状态：已交付@v0.1.0（`ServerLauncher` 的 thin jar 启动为未发布增强，见 §3）　·　关联 PRD：FR-02

## 1. 背景与目标

E2E 编排要先把真实「代理 + 后端」拉起来：下载对应平台 / 版本的服务端或代理 jar、缓存复用、以子进程运行。本规格落地这件事的下载与运行原语，属 FR-02。

**关键决策（ADR-0001：自实现下载/运行）**：mc-testkit **在插件内自实现**下载与运行，**不外挂第三方下载库**。原因：外部下载库未必覆盖 BungeeCord（无 BungeeCord 下载 API），而 P1 平台范围（ADR-0003）要 BungeeCord；自含下载避免依赖外部制品的发布 / 版本联动负担，可移植性（NFR）更强。下载核心由维护者自实现，落在 `provision/` 包的 `PaperDownloadsApi` / `BungeeCordJenkinsApi` / `Downloader` / `JarCache` / `JarProvisionService` / `ServerLauncher` 上（见 §3、ADR-0001）。

## 2. 需求（要什么）

- 范围内：
  - **下载 + 缓存**：Paper / Folia / Velocity / Waterfall 经 PaperMC 下载服务 Fill v3（`fill.papermc.io` / `fill-data.papermc.io`）；BungeeCord 经 SpigotMC Jenkins（`hub.spigotmc.org/jenkins`）；Spigot 经受控公共构件源（首源 GetBukkit、不可达时回退 GitHub 镜像）。按 平台 / 版本 / 构建号 缓存到持久缓存目录；hash 校验复用（PaperMC 给 sha256 则校验远端 hash，BungeeCord / Spigot 无远端校验则校验为结构合法 jar，Spigot 另把实际来源 / 版本 / 本地 hash 写入 `source.properties` 并在命中缓存时复核）。
  - **jar 解析**：给定 平台 + 版本，返回 jar `File`。解析优先级：**①** [McTestkitEnv] 的 `*_JAR` 覆盖——存在即直接返回该路径、**不发网络、也不求值 Maven 来源**（离线 / CI 逃生口；覆盖有无会作为配置缓存输入登记，确保起服任务不会在序列化阶段先解析被覆盖的坐标）；**②** Maven 坐标来源（`backend/proxy { mavenServer(...) }`，见 ADR-0016）——非快照坐标命中镜像直接复用，否则取坐标解析结果并镜像进 `<mc-testkit-jars>/maven/...`；`-SNAPSHOT` 坐标每次重新核对仓库并刷新镜像，不复用旧快照；**③** 内置下载，版本可由 `*_VERSION` 覆盖（缺省取 [McTestkitDefaults.MINECRAFT_VERSION] / 平台缺省）。
  - **启动助手（精简）**：给定 jar + 运行目录 + JVM 参数，以子进程启动 server / proxy，返回 `Process`；pid 落盘供收尾（复用 FR-06 `bot/` 的 pid 收尾思路，但**不改 `bot/` 包**）。启动命令按构件形态选路：自包含 jar（Paper / 代理）与 paperclip 引导件走 `java -jar`；运行目录带注入运行库目录（`server-libraries/`）的 thin jar 走 `java -cp <启动器 jar> <Main-Class>`，由启动器补齐运行库。
- 不做（范围外）：
  - **不外挂第三方下载库**（架构红线，ADR-0001）。
  - **不搬运**插件市场下载（Modrinth / Hangar / GitHub / Url）——依赖插件经 `mcTestkit { dependencies { } }` 注入，不需要（镀金红线）。
  - **不注册任何 Gradle 任务**（FR-04 整合器负责把本包接成 prepare / runServer / proxy / cluster 等任务并接线收尾）；尽量不改 `McTestkitPlugin`。
  - **不做** Bukkit / Sponge（不在项目计划内，见 ADR-0003 与取代它的 ADR-0013；Spigot 已纳入范围）。
  - 不做拓扑解析（FR-03）、环境契约写盘（FR-05）、机器人（FR-06）、结果判定（verify/）。
  - 真实下载 / 起服属 FR-08 实机维度，CI 单测不打网络。

## 3. 设计（怎么做）

落在新包 `top.wcpe.mc.testkit.provision`（ARCHITECTURE §2 的 `provision/` 条）。下载核心**由维护者自实现**，不引 Gradle BuildService / Jackson 等重型依赖，改为**纯 JDK**（`java.net.HttpURLConnection` / `MessageDigest` / `JarFile`）+ 手写极简 JSON 解析，保持最小依赖（不引第三方 JSON / HTTP 库），与 FR-06 同样 JDK-only 风格。

- **平台映射** `ProvisionPlatform`（内部）：六平台 → PaperMC project 名（`paper`/`folia`/`velocity`/`waterfall`）、BungeeCord 标记（SpigotMC Jenkins）或 Spigot 的受控公共构件源（`downloadUrls(version)` 给首源 + 回退镜像，按顺序尝试，全部失败抛中文错误）+ env 名（`*_JAR`/`*_VERSION`）。**不新增对外平台枚举**（DSL 已有 `dsl/Platforms`，本包内部用）。
- **JSON 解析** `JsonLite`（自实现，免引 Jackson）：手写递归下降解析器，够解析 PaperMC / Jenkins 的小响应（对象 / 数组 / 字符串 / 数 / 布尔 / null）。纯函数、可喂固定文本穷举单测。
- **PaperMC API** `PaperDownloadsApi`（自实现）：解析 `projects/<p>/versions/<v>/builds/latest` 返回对象的 `id` 取最新构建号、`projects/<p>/versions/<v>/builds/<b>` 取 `server:default` 下载名 + sha256 + 对象存储 URL；Waterfall 启动前还会读取同一响应里的 `module:*` 下载项并预置到代理运行目录 `modules/`，避免 Waterfall 运行期模块自下载继续请求旧 v2 API。HTTP 取文本与解析分离，解析逻辑纯函数可单测。
- **Jenkins API** `BungeeCordJenkinsApi`（自实现）：取 `lastSuccessfulBuild` 构建号、拼 artifact 下载 URL。
- **下载工具** `Downloader`（自实现）+ `Hashing`（自实现）：HTTP 下载到临时文件、sha256 校验。
- **缓存键 / 路径** `JarCache`（自实现缓存布局）：`<cacheRoot>/<platform>/<version>/<build>.jar` 路径推导（纯函数）；命中且 hash 一致即复用，否则下载。
- **jar 解析** `ServerJarProvisioner`：编排「env `*_JAR` 覆盖 → 直接返回；否则 Maven 坐标来源（命中镜像复用 / 解析后镜像）；否则 env `*_VERSION` / 缺省定版本 → 经对应 API 解析构建 → 缓存命中复用 / 下载」。env 取值经注入的 `(name)->String?` 取值器（纯函数边界，便于「设了 `*_JAR` 就不发网络」单测），不耦合 Gradle `Project`。Maven 来源经 [MavenServerJarSource] 惰性接口传入（实现持 Gradle `FileCollection`，不可用 lambda——Kotlin lambda 非 `Serializable`，配置缓存会拒）；快照坐标的 changing-module 缓存关闭，镜像只作最近一次解析的落盘副本。
- **启动助手** `ServerLauncher`（自实现，用 `ProcessBuilder`）：用 `java.home` 的 `java` 可执行 + JVM 参数 + jar 在运行目录后台启动，返回 `Process`；pid 落盘（复用 FR-06 同款 pid 文件思路，本包自带 `provisionPidFile`，不改 `bot/`）。启动命令按构件形态选路：自包含 jar（Paper / 代理）与 paperclip 引导件走 `-jar`；运行目录下带注入运行库目录（`server-libraries/`）的 thin jar 走 `-cp <启动器 jar> <Main-Class>`，启动器只含一份 `Class-Path` 清单（服务端 jar 在前、运行库按相对路径升序，条目按 UTF-8 百分号编码），该目录缺失 / 读不出 `Main-Class` 时退回 `-jar`。两条路径的 jar 都**相对运行目录**给出（子进程 cwd 即运行目录）：Windows 下 Java 向子进程传参会把非 ASCII 字符换成 `?`（实测 `-D<key>=空格 中文` 到子进程变成 `?? ??`），绝对路径里的中文（项目目录 / 用户目录很常见）会让 jar 直接找不到、报「找不到主类」；相对形式在与运行目录共享前缀时天然不含中文，跨盘符等无法相对化时才退回绝对路径。paperclip 引导件按包前缀 `io.papermc.paperclip.` 识别，覆盖实测两个入口名（1.8.8–1.17.1 `Paperclip`、1.18.2+ `Main`）。**注入运行库目录刻意与 paperclip 自有的 `libraries/` 分离**：后者是 paperclip 运行期下载目标且跨轮保留，扫它会把上一轮下载的服务端库接进下一轮 classpath（实测 1.16.5 因 snakeyaml 2.6 报 `NoSuchMethodError` 启动即崩）。

依赖方向：本包只依赖 `contract/`（env 名 / 缺省版本）与 JDK；不反依赖消费项目 / `template/`；不外挂第三方下载库、不引第三方 JSON / HTTP。下载 / 运行核心全部由维护者自实现，整包随 mc-testkit 本体以 MIT 发布。

## 4. 任务拆分

- [x] 测试先行：JSON 解析（喂固定 PaperMC / Jenkins 响应文本）——`JsonLiteTest`。
- [x] 测试先行：PaperMC 构建解析 / 下载 URL 拼接、Jenkins 构建解析 / URL（喂固定文本，不打网络）——`PaperDownloadsApiTest` / `BungeeCordJenkinsApiTest`。
- [x] 测试先行：缓存键 / 路径推导（纯函数）——`JarCacheTest`。
- [x] 测试先行：jar 解析——设 `*_JAR` 时返回覆盖路径且**不发网络**；`*_VERSION` 覆盖被采纳——`ServerJarProvisionerTest`。
- [x] 实现 `provision/`（平台映射 / JSON / 两 API / 下载 / 缓存 / jar 解析 / 启动助手）。
- [x] 文档同步：ARCHITECTURE `provision/` 条核对、CHANGELOG 未发布段追加一行。
- [x] 启动助手按构件形态选路（thin jar 经启动器 jar 传 classpath、自包含 / paperclip 走 `-jar`）——`ServerLauncherTest`。
- [x] 启动路径相对化：`-jar` / `-cp` 相对运行目录给出、命令行参数不含非 ASCII 字符（空格 / 中文运行目录可拉起）——`ServerLauncherTest`。

## 5. 验收标准

- 新增单测红 → 绿；`./gradlew build` 全绿（validatePlugins + 全部测试，FR-01/03/06 既有测试不回归）。
- 启动选路：运行目录带注入运行库目录（`server-libraries/`）的 thin jar 经启动器 jar 拉起，`Class-Path` 含服务端 jar 与全部注入运行库且按相对路径升序；路径含空格 / 中文时按 UTF-8 百分号编码，条目不被截断（子进程能加载到入口类）。自包含 jar、paperclip 主入口（含 1.8.8–1.17.1 的 `io.papermc.paperclip.Paperclip`）、读不出 `Main-Class` 三种情况退回 `-jar`；**paperclip 自有的 `libraries/` 不参与 classpath**（跨轮残留不得进入下一轮）；启动前清理上一轮残留的启动器 jar。`-jar` / `-cp` 传的是相对运行目录的路径，且命令行参数不含非 ASCII 字符（运行目录与运行库名含空格 / 中文时可正常拉起，见 `ServerLauncherTest`）。
- Spigot 供应：按版本下载受控公共构件（首源失败回退镜像），下载后校验结构合法 jar 并把实际来源 / 版本 / 本地 SHA-256 写入缓存目录 `source.properties`；命中缓存时复核这三项与当前文件哈希；全部源不可达抛中文错误；设 `MC_TESTKIT_E2E_SPIGOT_JAR` 时全程不发网络。
- jar 解析：设某 `*_JAR` 环境变量时返回该覆盖路径且**全程不发网络**；`*_VERSION` 覆盖被采纳；Maven 坐标来源命中镜像时**不创建解析配置、不触仓库**（配置缓存可存储），未命中时解析后镜像、镜像内容与来源逐字节一致。
- JSON / 构建 / URL 解析：对固定样本文本解析出正确构建号 / 下载名 / sha256 / 下载 URL。
- 缓存路径：按 平台 / 版本 / 构建号推导稳定、不写死本机绝对路径（缓存根由调用方注入）。
- **实机维度（需用户在 FR-08 备齐网络 / JDK 环境确认）**：真实经 PaperMC / Jenkins / 受控公共构件源下载六个平台的 jar、缓存复用、子进程起服 / 起代理成功——单测不打网络、不替代，标「待 FR-08 实机验」。

## 6. 风险 / 待定

- PaperMC Fill v3 对 User-Agent 与响应结构有契约要求；适配集中在 `PaperDownloadsApi` / `Downloader`，后续下载服务变更时只需改本包一处。
- BungeeCord Jenkins 无远端 sha256 与下载产物匹配，只能校验"结构合法 jar"+ 记录本地 hash 防本地损坏（本包既定取舍）。
- 启动助手只提供「起一个进程返回 Process + pid 落盘」与按构件形态选路；前台被测后端自停驱动后台收尾、就绪时序、集群批量回收等编排与收尾接线属 FR-04，本包不做。
- Windows 下**命令行参数无法承载非 ASCII 字符**（Java 传参时替换为 `?`）：本包的相对路径消法规避了「路径里的中文」，但用户自带的中文 `jvmArgs` / `serverArgs`，以及无法相对化的跨盘符中文路径，仍会踩到该平台限制——属平台行为，本包不代偿。
- thin jar 的启动器 jar（`.mc-testkit-<key>-classpath.jar`）随运行目录重建，清单里的运行库是**启动时刻**的快照：运行库在运行期被改动需重启才会生效。注入运行库目录不在 clean 的保留集合内，每轮由消费方 prepare 重建。
- Spigot 构件**不是官方一手产物**且无远端 sha256：只能校验「下载到的是合法 jar 且之后未被本地改动」，无法保证上游构件未被替换；来源可用性也不由本项目控制，多源回退与溯源只是对冲（取舍见 ADR-0013）。
- 真实下载 / 起服只能 FR-08 实机验，单测不打网络（诚实标注）。
