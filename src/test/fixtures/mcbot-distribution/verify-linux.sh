#!/usr/bin/env bash
# 仅在显式调用时访问固定的正式发行版。先由根工程的 testClasses 编译待验代码。
set -euo pipefail
cd "$(dirname "$0")/../../../.."
: "${GRADLE_HOME:?请指定与仓库 Wrapper 同版本的 Gradle 安装目录}"
classes=build/classes/kotlin
probe=top.wcpe.mc.testkit.bot.mcbot.distribution.McbotReleaseProbe
runner=(java -XX:ActiveProcessorCount=2 -cp "$classes/main:$classes/test:$GRADLE_HOME/lib/*" "$probe")

# 只操作本次新建的目录，离线阶段在独立网络命名空间内重启 JVM。
mkdir -p .tmp
cache=$(mktemp -d ".tmp/mcbot-release.XXXXXXXX")
trap 'rm -rf -- "$cache"' EXIT
"${runner[@]}" cold "$cache"
unshare --user --map-root-user --net -- "${runner[@]}" offline "$cache"
echo "mcbot 正式版的冷下载、断网复用、版本隔离与失败路径验收通过。"
