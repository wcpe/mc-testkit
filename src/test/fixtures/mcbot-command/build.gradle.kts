import top.wcpe.mc.testkit.dsl.McTestkitExtension

buildscript {
    val metadata = java.util.Properties()
    val file = file("../../../../build/pluginUnderTestMetadata/plugin-under-test-metadata.properties")
    check(file.isFile) { "请先在根工程执行 pluginUnderTestMetadata" }
    file.inputStream().use { metadata.load(it) }
    dependencies { classpath(files(metadata.getProperty("implementation-classpath").split(File.pathSeparator))) }
}

plugins { java }
apply(plugin = "top.wcpe.mc-testkit")

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}
sourceSets.main { java.srcDir("src/main/java"); java.srcDir("../../../../harness-core/src/main/java") }
dependencies {
    val localApi = providers.environmentVariable("NATIVE_PROBE_API_DIR").orNull
    if (localApi != null) {
        compileOnly(fileTree(localApi) { include("**/*.jar") })
    } else {
        compileOnly("dev.folia:folia-api:1.20.1-R0.1-SNAPSHOT")
        compileOnly("net.kyori:adventure-text-serializer-plain:4.14.0")
    }
}
tasks.compileJava { options.encoding = "UTF-8"; options.release.set(17); options.compilerArgs.add("-proc:none") }

val target = providers.gradleProperty("target").orElse("folia").get()
val testPort = providers.gradleProperty("testPort").orNull?.toInt()
val binary = providers.environmentVariable("NATIVE_PROBE_BIN").orNull?.let { file(it) }
val fixedVersion = providers.gradleProperty("mcbotVersion").orElse("v0.36.1").get()
val template = providers.environmentVariable("NATIVE_PROBE_TEMPLATE").orNull
// 指定负例时必须由本轮服务端产生 FAIL，禁止用客户端异常代替业务证据。
val negative = providers.gradleProperty("commandNegative").orNull
require(negative == null || negative in setOf("unknown", "unauthorized", "missing"))
val probe = tasks.jar

configure<McTestkitExtension> {
    backend("server") {
        platform = if (target == "folia") folia else paper
        version = if (target == "folia") "1.20.1" else "1.21.1"
        javaVersion = if (target == "folia") 17 else 21
        port = testPort
        jvmArg("-XX:ActiveProcessorCount=2")
        if (template != null) templateDirectory(template)
    }
    scenario("exec-command-demo") {
        backend = "server"
        resultTimeoutSeconds = 100
        bot {
            username = "CommandBot"
            mcbot {
                version = fixedVersion
                executable = binary
                waitSpawn()
                waitReady()
                when (negative) {
                    "unknown" -> execCommands(listOf("missing_probe_command", "gamerule doDaylightCycle false"))
                    "unauthorized" -> {
                        registerChannel("mc-testkit:cmd")
                        sendPayload("mc-testkit:cmd", "E2E_CMD:invalid:demo:gamerule doDaylightCycle false".toByteArray())
                        waitPayload("mc-testkit:cmd", "E2E_CMD_DONE:demo:FAIL:command rejected: token mismatch".toByteArray())
                        unregisterChannel("mc-testkit:cmd")
                    }
                    "missing" -> chat("E2E_BOT_COMMAND_PASS")
                    else -> {
                        if (target == "paper") execCommand("list", expectedOutput = "CommandBot") else execCommand("list")
                        execCommands(listOf("gamerule doDaylightCycle true", "gamerule doDaylightCycle false"))
                    }
                }
                disconnectAfterMs = 0
            }
        }
    }
    dependencies { pluginUnderTest(from = probe) }
}
