import org.yaml.snakeyaml.Yaml
import top.wcpe.mc.testkit.dsl.McbotScenario

plugins {
    kotlin("jvm") version "1.9.25"
    id("top.wcpe.mc-testkit") version "0.33.0"
}

repositories {
    maven("https://maven.wcpe.top/repository/maven-releases/") {
        content { includeGroup("top.wcpe.mc") }
    }
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:1.20.1-R0.1-SNAPSHOT")
    implementation("top.wcpe.mc:harness-core:0.5.1")
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin { jvmToolchain(17) }
tasks.test { useJUnitPlatform() }

val observer = tasks.named<Jar>("jar") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) })
}

val runtime = providers.gradleProperty("runtime").orElse("mcbot").get()
val target = providers.gradleProperty("target").orElse("paper").get()
val fault = providers.gradleProperty("fault").orElse("none").get()
val basePort = providers.gradleProperty("testPort").orElse("25690").get().toInt()
val serverFiles = providers.gradleProperty("serverFiles").orElse("../server").get()
val localBot = providers.gradleProperty("mcbotBin").orNull?.let { file(it) }
require(runtime in setOf("mcbot", "mineflayer") && target in setOf("paper", "folia"))
require(fault in setOf("none", "drop", "channel", "digest", "missing"))
require(basePort in 1..65534)

// 只发送公开的合成样本。确认每轮采集边界后才离场，发送成功本身不能证明对端收到。
val traffic = McbotScenario {
    val channel = "serverprobe:test"
    waitSpawn()
    waitReady()
    registerChannel(channel)
    sendPayload(channel, byteArrayOf(1))
    command("traceend")
    waitMessage("TRACE_ENDED:1")
    unregisterChannel(channel)
    reconnect(delayMs = 3000, maxAttempts = 1, timeoutMs = 45_000)

    // 新连接重新注册，reconnect 已经等待本代 E2E_READY。
    registerChannel(channel)
    val largeChannel = if (fault == "channel") "serverprobe:other" else channel
    if (largeChannel != channel) registerChannel(largeChannel)
    repeat(24) { index ->
        if (fault != "drop" || index != 12) sendPayload(channel, ByteArray(1024) { index.toByte() })
    }
    val large = ByteArray(24 * 1024) { 0x5a }
    if (fault == "digest") large[large.lastIndex] = 0
    sendPayload(largeChannel, large)
    command("traceend")
    waitMessage("TRACE_ENDED:2")
    if (largeChannel != channel) unregisterChannel(largeChannel)
    unregisterChannel(channel)
    disconnectAfterMs = 0
}

mcTestkit {
    backend("server") {
        platform = if (target == "folia") folia else paper
        version = if (target == "folia") "1.20.1" else "1.21.1"
        javaVersion = if (target == "folia") 17 else 21
        port = basePort
        templateDirectory(serverFiles)
        jvmArg("-XX:ActiveProcessorCount=2")
        // 由编排端标注本轮配置，供对照脚本排除同驱动或跨后端的两份结果。
        env("TRACE_RUNTIME", runtime)
        env("TRACE_TARGET", target)
        // 缺采集反例仅关闭第二条连接的采集，驱动仍会发出全部样本。
        env("TRACE_SKIP_SECOND", (fault == "missing").toString())
    }
    proxy("gate") {
        platform = bungeecord
        routesTo("server")
        port = basePort + 1
        javaVersion = 17
        templateDirectory("../proxy")
        jvmArg("-XX:ActiveProcessorCount=2")
    }
    scenario("network-forensics") {
        backend = "server"
        via = "gate"
        resultTimeoutSeconds = 180
        // 两种驱动均只允许回环监听，限本轮生成的单入口代理。
        beforeScenario { context ->
            context.proxyRunDir?.let { dir ->
                val config = File(dir, "config.yml")
                val yaml = Yaml()
                val data = yaml.load<Map<String, Any>>(config.readText())
                val listener = (data["listeners"] as List<*>).single() as Map<*, *>
                val host = listener["host"] as String
                check(host.substringBeforeLast(':') in setOf("0.0.0.0", "127.0.0.1"))
                val bound = listener.entries.associate { it.key.toString() to it.value }.toMutableMap()
                bound["host"] = "127.0.0.1:" + host.substringAfterLast(':')
                config.writeText(yaml.dump(data + ("listeners" to listOf(bound))))
            }
        }
        bot {
            username = "TraceBot"
            if (runtime == "mineflayer") {
                mineflayer()
                action = "network-forensics"
                env("TRACE_OBSERVER_MODE", fault)
            } else {
                mcbot {
                    version = "v0.38.1"
                    executable = localBot
                    include(traffic)
                }
            }
        }
    }
    dependencies { pluginUnderTest(from = observer) }
}

// 0.33.0 的经代理入口不会自动安装脚本依赖，纯 Kotlin 运行不触发此任务。
if (runtime == "mineflayer") {
    tasks.matching { it.name == "e2eNetworkForensicsViaGate" }.configureEach { dependsOn("npmInstallE2eBot") }
}
