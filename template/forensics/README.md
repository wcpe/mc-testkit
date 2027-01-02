# 重连前后的插件消息取证

这个独立消费工程使用 mc-testkit 0.33.0、harness-core 0.5.1 和 BungeeCord。Kotlin 通过普通 IPC 控制 mcbot v0.37.0，Mineflayer 作为对照。两个驱动使用同一个独立后端观察插件。无需把 `network-forensics` 加入通用业务桩的场景枚举，也不需要部署生产探针或数据库。

## 运行

从仓库根目录运行。准备 JDK 17 运行 Gradle 和代理，按目标配置 `MC_TESTKIT_JAVA_HOME_17` 或 `MC_TESTKIT_JAVA_HOME_21`。只在已经接受服务端条款的隔离环境中使用。默认使用回环地址，后端端口为 25690，代理端口为其后一个端口，可用 `-PtestPort` 更改首个端口。使用同一工作目录时请逐轮执行。

| 参数 | 后端 | Java | 实测构建 |
|---|---|---:|---|
| `-Ptarget=paper`（默认） | Paper 1.21.1 | 21 | 133 |
| `-Ptarget=folia` | Folia 1.20.1 | 17 | 17 |

BungeeCord 验证构建为 2104。可用 `MC_TESTKIT_E2E_BUNGEECORD_JAR` 和对应的 `MC_TESTKIT_E2E_PAPER_JAR` 或 `MC_TESTKIT_E2E_FOLIA_JAR` 指定可信的本地服务端。`-PmcbotBin` 只接受与固定版本相符的本地程序。默认的 Kotlin 路径不需要 Node.js、npm 或 Go。运行脚本对照时需要 Node.js、npm 及相邻的 `bot/` 目录。

~~~sh
./gradlew -p template/forensics test
./gradlew -p template/forensics e2eNetworkForensicsViaGate -Ptarget=paper
~~~

复制模板后可改在模板根目录用 `sh harness/gradlew -p forensics` 或 `.\harness\gradlew.bat -p forensics` 运行相同任务。请保留 `server/` 和 `proxy/` 两个相邻目录。

下例使用 PowerShell 7.2 或更新版本，先保存本次结果，再切换运行时。每次构建都要检查退出码，旧文件不可用作新证据。

~~~powershell
$dir = 'template/forensics/build'
foreach ($runtime in 'mcbot', 'mineflayer') {
    .\gradlew.bat -p template/forensics e2eNetworkForensicsViaGate "-Pruntime=$runtime" -Ptarget=paper
    if ($LASTEXITCODE) { throw "取证任务失败 $runtime" }
    Copy-Item -LiteralPath "$dir/mc-testkit/results/network-forensics.properties" -Destination "$dir/$runtime.properties"
}
.\template\forensics\compare.ps1 -Mcbot "$dir/mcbot.properties" -Mineflayer "$dir/mineflayer.properties"
~~~

可用这两份实测报告回归对照脚本。以下命令会在构建目录内生成临时副本，检查驱动对调、重复报告、后端不一致和大载荷摘要错误是否都被拒绝，原始结果保持不变。

~~~powershell
.\template\forensics\src\test\powershell\CompareTest.ps1 -Mcbot "$dir/mcbot.properties" -Mineflayer "$dir/mineflayer.properties"
~~~

## 观察边界

1. 后端注册测试频道，玩家加入后发送系统就绪。第一条连接只发送 `serverprobe:test` 上的一字节 `0x01`。
2. 驱动发送 `/traceend`，等观察端关闭当前采集窗口，再主动离场。该回执只协调时序。观察端收到退出事件后才验证本轮。
3. 同身份重新登录，必须是新的玩家连接。原生路径重新等待就绪并注册频道。接着连续发送 24 帧，每帧 1024 字节，依次填充 0 到 23，最后一帧为 24576 字节的 `0x5a`。再次结束采集并离场。
4. 仅当两轮都完整且顺序正确时，观察端才在 `build/mc-testkit/results/network-forensics.properties` 写出 `status=PASS`。检查 `completedConnections=2`、`connection.1.count=1` 和 `connection.2.count=25`。帧从 1 编号，每帧只保留 `channel`、`bytes` 与全长 `sha256`。例如 `connection.2.frame.25.sha256` 包括大载荷的最后一个字节。
5. 观察端用 `fixture.runtime` 和 `fixture.target` 记录本轮配置的驱动和后端。[结果对照脚本](compare.ps1)先确认两份结果分别来自同一后端配置下的 mcbot 和 Mineflayer，再按固定样本独立计算 26 个摘要。两个结果即使相同，若缺帧、摘要错误或未通过服务端判定，仍会报错。

这是后端收到的测试频道数据，不包含原始载荷、玩家标识、代理内部数据或抓包文件。频道注册与注销控制帧不计入 26 帧。脚本的独立观察模式由工程显式启用，原有外部观察端未设置 `TRACE_OBSERVER_MODE` 时保留原来的管线等待和发送逻辑。

## 反例

在任一驱动的命令末尾追加一个参数。所有反例均要求构建失败并核对结果中的 `reason`。服务端根本没有写出结果时也不能判为通过。

| 参数 | 注入位置 | 预期原因 |
|---|---|---|
| `-Pfault=drop` | 发送方省去第二轮第 13 个短帧 | `count` |
| `-Pfault=channel` | 大载荷改投另一个受控测试频道 | `channel` |
| `-Pfault=digest` | 只修改大载荷最后一个字节，长度和前缀不变 | `digest` |
| `-Pfault=missing` | 发送方照常发出全部消息，观察端跳过第二轮采集 | `missing` |
