# mcbot 固定版本分发验收

适用于 [FR-37 原生 Bot](fr-37-native-bot.md) 的[分发解析器](../../src/main/kotlin/top/wcpe/mc/testkit/bot/mcbot/distribution/McbotBinaryResolver.kt)，对应 [#64](https://github.com/wcpe/mc-testkit/issues/64) 和 [ADR-0032](../adr/0032-kotlin-mcbot-runtime.md)。以下步骤只验证取件、缓存和进程启动。游戏登录、动作和服务端结果文件由原生 Bot 场景独立验收。

## 受控下载源

在仓库根目录使用 JDK 17，准备好 Wrapper 和离线构建依赖后运行以下专项。Windows 使用 `gradlew.bat`。

```bash
export JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=2
./gradlew --offline --max-workers=1 --no-build-cache test --rerun \
  --tests 'top.wcpe.mc.testkit.bot.mcbot.distribution.*'
```

[解析器单测](../../src/test/kotlin/top/wcpe/mc/testkit/bot/mcbot/distribution/McbotBinaryResolverTest.kt)以临时目录模拟下载源，覆盖并发发布、半成品不可见、中断清理、长度及摘要不符、清单缺项、未知平台、只读热缓存、在线修复和版本隔离。清单异常须在获取程序前拒绝。可信缓存的版本探测失败时，在线和离线都不能改用其他来源。

## Linux 正式制品

在允许执行工作树内文件的 Linux 环境中，使用上述命令编译当前树的主类和测试类。要求 Bash、JDK 17 或更高、可用的 `unshare --user --map-root-user --net` 和可访问 GitHub Releases 的网络。将 `GRADLE_HOME` 指向与 Wrapper 同版本、包含 `lib/` 的 Gradle 安装目录。可直接使用 Wrapper 已解压的发行目录。

```bash
bash src/test/fixtures/mcbot-distribution/verify-linux.sh
```

[脚本](../../src/test/fixtures/mcbot-distribution/verify-linux.sh)在 `.tmp/` 下创建独占缓存，退出时删除。它用两个独立 JVM 运行[验收入口](../../src/test/kotlin/top/wcpe/mc/testkit/bot/mcbot/distribution/McbotReleaseProbe.kt)，直接调用插件的 `McbotBinaryResolver.resolve` 和 `McbotClient`。常规 Gradle 测试不触发正式下载。脚本冷下载阶段显式允许解析器联网，离线阶段同时设置 `offline=true` 并隔离网络。若无法隔离网络，脚本失败。

| 输入与操作 | 必须观察到的结果 |
|---|---|
| 空缓存依次请求 [v0.35.0](https://github.com/wcpe/mcbot/releases/tag/v0.35.0) 和 [v0.34.0](https://github.com/wcpe/mcbot/releases/tag/v0.34.0) | 各版本首次离线访问均失败且不创建版本目录。联网后分目录交付，每个版本只有本平台可执行文件、`manifest.json` 和 `checksums.txt`，无暂存目录。 |
| 对照发行资产与运行结果 | 验收入口固定两版 GitHub Release API 中 `checksums.txt` 的 SHA-256，复核清单和程序摘要。解析器校验全部平台清单、程序长度与摘要，执行 `version --json` 核对版本、平台、修订及协议。 |
| 新 JVM 断网后按同一顺序复用 | 两版均命中。冷、热两阶段分别从最终路径启动 `-ipc`，核对版本协商、`ping` 和 `quit` 回执及退出码 0。当前版还逐个预检[直连协议](mcbot-capabilities.md#paper-直连)的等待消息、切槽和命令能力。 |
| 已缓存正确版本却显式指定另一版程序 | 本地程序版本错误，禁止回退到正确缓存。 |
| 对已确认可复用的副本先删除校验文件，再恢复并翻转程序末字节 | 缺项及同长度、仍具执行权限的损坏副本均在离线模式下失败。 |

平台映射应与两份正式清单一致。只有实际执行的架构能计作运行验收。

| 平台 | 发行文件 |
|---|---|
| Linux x64 / arm64 | `mcbot-linux-amd64` / `mcbot-linux-arm64` |
| Windows x64 | `mcbot-windows-amd64.exe` |
| macOS x64 / arm64 | `mcbot-darwin-amd64` / `mcbot-darwin-arm64` |
