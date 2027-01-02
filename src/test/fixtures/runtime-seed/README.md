# 实服验证运行库种子

本夹具验证 [FR-38](../../../../docs/specs/fr-38-runtime-cache.md)。在仓库根执行，使用 Linux、Python 3.11+、Git、GNU coreutils、Gradle 8.9 和 JDK 17、21。仅在接受 Minecraft EULA 的环境运行。每轮创建独立 Gradle 用户目录、两个工程和两个临时 Git 工作树。两个工作树从第一个消费工程检出，使用不同端口。服务端仅监听回环地址。禁止传入运行中的实例目录。

## 本地输入

以下文件和目录变量均用绝对路径。构件通过本地文件加载，消费工程使用 Gradle 离线模式。

| 变量 | 含义 |
|---|---|
| `GRADLE_HOME`、`JAVA_HOME`、`JAVA21_HOME` | Gradle 发行目录、JDK 17 和 21 的根目录 |
| `PAPER_JAR`、`FOLIA_JAR`、`VANILLA` | Paper 1.20.1 build 196、Folia 1.20.1 build 17、对应官方原版包 |
| `PAPER21`、`VANILLA21` | Paper 1.21.1 build 133 及原版包 |
| `PAPER_API_CP` | 编译桩的类路径，含 Paper API 1.20.1、Adventure API 与 Key、Examination |
| `REFLEX_CP` | 带 `serializeDeterministicToBytes` 的 Reflex 与 analyser、ASM 9.6 系列及 commons-lang3。用冒号分隔 JAR，测试桩将这些依赖打包 |
| `CONTROL_JAR`、`CANDIDATE_JAR` | 仅有项目清单的旧版插件和包含种子的候选插件。两者文件名均应以 `mc-testkit-` 开头 |
| `FIRST_PORT` | 本机空闲端口区间的起点，使用相邻两端口 |
| `SEED_BULK` | 可选的大容量临时目录父路径，默认放在本轮目录内。可用 tmpfs，记录所用文件系统 |

## 执行

先构建插件及测试元数据。默认使用相同运行依赖比较两份构件。消费工程会核对类路径 JAR 的 SHA-256 和种子类是否可用，避免版本字面相同时串包。

```bash
./gradlew jar pluginUnderTestMetadata
export CANDIDATE_JAR="$PWD/build/libs/mc-testkit-$(cat VERSION).jar"
export KIT_DEPS="$(sed 's/\\:/:/g' build/pluginUnderTestMetadata/plugin-under-test-metadata.properties | cut -d: -f4-)"
export PROBE_DIR="$PWD/.tmp/seed-probes"
export SEED_WORK="$PWD/.tmp/seed-measure"
fixture=src/test/fixtures/runtime-seed
python3 "$fixture/build-probes.py"
python3 "$fixture/verify.py"
```

`SEED_WORK` 必须尚不存在，所在文件系统需允许执行脚本。对照组与候选共用本次专用用户目录，切组时移走本轮的 v1 对象库并重新创建消费工程。两组都在独立的 Loom 目录提供同一原版包。脚本退出时停止该专用用户目录的 Gradle 守护进程。检查结果后仅删除本轮目录及 `data` 链接指向的临时目录。原始日志可能带有本机路径和进程信息，留在本地。

## 读数

- 每次执行 `e2eSmoke`，以桩的 `smoke.properties` 和 Gradle 退出码判定。中断负控要求任务失败且没有结果，缺项、换包和切换版本要求整套冷启动，随后重新验证恢复。另有一轮故意传入错误的扫描预期，要求桩写出 FAIL 且任务非零退出，再按正确预期重试。新工程不得获得其他工程的扫描结果或插件私有数据。
- `measurements.jsonl` 每个启动请求记录来源、逐文件复核后的恢复数及逻辑字节。原版包和显式模板单列验证。旧版在铺模板前恢复的同内容文件被再次覆盖，计入复制量 `copied`，从保留量 `restored` 中扣除。准备时间从 prepare 任务动作到启动包装脚本，服务端时间从执行 Java 到桩收到启动事件。中间的校验和并发等待不计入两段。
- 每组记录唯一对象逻辑字节、对象库和项目清单实际分配、运行库四棵目录和完整运行目录的采样峰值、停机留存及隔离现场。峰值是约每 200 ms 采样得到的下界。按 `st_blocks × 512` 统计，写时复制文件系统可能重复计算共享块。并发峰值在同一轮采样中求和。全程不按逻辑引用量推算物理节省。
- 扫描文件只在同输入项目清单命中时复用。桩读取并反序列化实际文件，再与本轮两个插件类的确定性序列化结果比对。复核本身会触发扫描，耗时不能外推为真实插件的冷、热启动收益。
