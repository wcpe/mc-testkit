# mcbot 场景能力预检

[原生 Bot 的适用范围](fr-37-native-bot.md)由编排层校验。直连按下表精确匹配后端版本。原生代理只接受 BungeeCord、相同平台和版本的 Paper 1.21.1 或 Folia 1.20.1 单服或双服。其他代理或未覆盖版本在配置期拒绝。控制端不根据程序版本猜测游戏协议，也不会在缺少能力时自动切换驱动。

## Paper 直连

下表的直连基线使用 mcbot v0.37.0 和离线模式。当前默认版本为 v0.38.1，插件仍按已验证的协议清单选择后端。下表列出逐版验证的服务端构建，范围限于这些版本和下文列出的动作。1.20、1.21 仍分别映射到 763、767，未单独列入真服验收。

| Minecraft | 协议 | Paper 构建 | Java |
| --- | ---: | --- | ---: |
| 1.20.1 | 763 | 196 | 17 |
| 1.20.2 | 764 | 318 | 17 |
| 1.20.4 | 765 | 499 | 17 |
| 1.20.6 | 766 | 151 | 21 |
| 1.21.1 | 767 | 133 | 21 |
| 1.21.5 | 770 | 114（ALPHA） | 21 |
| 1.21.8 | 772 | 60 | 21 |

### 接入玩家场景

新增五个版本需使用含此变更的插件源码或后续发布版本。插件 0.31.0 只提供 763、767 的映射。TabooLib 等消费工程可沿用[原生场景](fr-37-native-bot.md)并设置后端的 `version` 和 `javaVersion`。不要把协议号填进 `mcbot.version`，该字段指定程序发行版。

以下片段放在已有的 `mcTestkit { }` 块中。配套的[服务端桩](../../src/test/fixtures/mcbot/src/main/java/probe/NativeProbe.java)须由消费方注入。用自己的桩时，将命令、消息和服务端断言一起换成业务契约。

~~~kotlin
backend("server") {
    platform = paper
    version = "1.21.8"
    javaVersion = 21
    env("NATIVE_PROBE_MODE", "matrix")
    env("NATIVE_PROBE_VERSION", version)
}
scenario("native-probe") {
    backend = "server"
    bot {
        username = "NativeBot"
        mcbot {
            waitSpawn()
            waitReady()
            switchItem(5)
            command("nativecheck")
            waitMessage("NATIVE_SLOT:5", kind = top.wcpe.mc.testkit.dsl.McbotMessageKind.ACTION_BAR)
            waitMessage("NATIVE_SLOT:5")
            switchItem(6)
            disconnectAfterMs = 2200L
        }
    }
}
~~~

### 复验

在仓库根目录用 JDK 17 运行 Gradle。配置 `MC_TESTKIT_JAVA_HOME_17` 与 `MC_TESTKIT_JAVA_HOME_21`。使用内置下载时不要设置固定的 `MC_TESTKIT_E2E_PAPER_JAR`。离线复验时逐版将该变量指向对应 Paper 构建，并按[独立消费工程说明](fr-37-native-bot.md)准备依赖和模板。仅在已接受服务端使用条款的受控测试环境运行。

~~~sh
./gradlew pluginUnderTestMetadata --rerun-tasks --no-build-cache
for v in 1.20.2 1.20.4 1.20.6 1.21.5 1.21.8 1.20.1 1.21.1; do
  ./gradlew -p src/test/fixtures/mcbot e2eNativeProbeWithBot \
    -Ptarget=paper -PpaperVersion="$v" -Pmode=matrix --no-build-cache || exit 1
  cat src/test/fixtures/mcbot/build/mc-testkit/results/native-probe.properties
done
~~~

PowerShell 中请给含版本号的整个参数加引号，例如 `"-PpaperVersion=1.21.8"`，避免小数点拆分参数。桩在启动时核对运行中的版本。若指定的 Paper JAR 与声明不符，桩会写出 FAIL。

- 每轮核对新生成的 `native-probe.properties`。要求 `status=PASS`、实际 `version` 与目标一致，`joined`、`readySent`、`actionBarSent` 和 `quit` 均为 true。服务端执行一次命令（`commands=1`），命令时 `heldSlot=5`，离场时 `finalSlot=6`。下一轮会清理同名文件，需保留时先复制。
- 将 `-Pmode=matrix` 换成 `-Pmode=no-bar`，桩只发同文系统回执，等待动作栏应超时，离场时仍为槽 5。换成 `-Pmode=no-ready`，仅发送相似的系统通知与同文动作栏，命令次数应为 0。两种反例都应构建失败且由桩写出 FAIL。
- 逐版验证的动作是系统就绪、按来源等待动作栏与系统回执、切槽、命令和离场。新增版本没有逐版验证聊天、视角、移动、背包、插件消息、重连、跨服或压测。窗口交易和复杂交互也不在此次支持范围。不要依据登录成功推断这些能力。

## 动作与事件

内部客户端的 `spawn` 接受本次场景的 `required` 动作集合。重复动作只检查一次。显式传入空集合表示只等待出生。省略集合的旧调用沿用切槽和命令，`messages = true` 时再加消息等待。

| 场景步骤 | 所需动作 | 额外要求 |
| --- | --- | --- |
| 等待出生 | 无 | 登录、连接、出生、重生和断开事件 |
| 切换物品 | `switch_item` | 异步动作回执 |
| 玩家命令 | `command` | 异步动作回执，服务端仍按玩家权限判定 |
| 等待业务就绪或消息 | `wait_message` | 异步动作回执、消息订阅与取消事件、消息历史 |
| 插件频道注册 | `register_channel` | `payload` 事件、二进制订阅能力 |
| 插件频道注销 | `unregister_channel` | 连接代次和频道状态有效 |
| 发送插件消息 | `send_payload` | 原始字节 Base64 编码、长度校验和异步动作回执 |

## 判定顺序

1. `ready` 和 `negotiate` 校验程序版本、标准输入输出传输及 IPC v1。无共同控制协议时停止。
2. 启动服务端前按全部角色所需动作的并集预检。登录前按角色和目标游戏协议查询离线能力。检查事件、所需动作的协议支持和异步支持。此时动作的 `available` 可以为假。旧版缺少消息能力时仍可运行只依赖其已有动作的场景。
3. `connected` 绑定连接代次。收到本代首次 `spawned` 后按角色重新查询能力。核对请求号、角色、代次、程序版本、IPC 版本、游戏协议、连接状态、`session_ready` 和各项动作的 `available`。两次检查与出生等待共用时限。重连后重新检查，重生只更新轮次。
4. 两次预检均通过才允许相应动作。拒绝或取消连接预检时请求断开，不重放动作。业务就绪仍需场景声明的消息，验收仍由服务端桩判定。

插件消息场景还必须通过 `payload` 事件和订阅类别预检。旧版 `v0.35.0` 不包含这三项动作，使用它执行插件消息步骤会在业务步骤前失败。默认使用 v0.38.1。可显式选用 v0.35.0 执行基础场景，程序不会自动换版。

诊断区分离线与连接预检，指出缺少的事件或动作。`ACTION_UNSUPPORTED` 表示缺少动作能力，`ACTION_NOT_CONNECTED` 表示连接已失效，`ACTION_NOT_READY` 表示会话或动作暂未就绪。对端返回动作下标时只从本地声明定位，忽略未知错误码和对端原文。
