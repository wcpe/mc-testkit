import top.wcpe.mc.testkit.dsl.McTestkitExtension
import top.wcpe.mc.testkit.dsl.McbotScenario

// 只消费本地待测插件，无需发布。
buildscript {
    val metadata = java.util.Properties()
    val file = file("../../../../build/pluginUnderTestMetadata/plugin-under-test-metadata.properties")
    check(file.isFile) { "请先在根工程执行 pluginUnderTestMetadata" }
    file.inputStream().use { metadata.load(it) }
    dependencies {
        classpath(files(metadata.getProperty("implementation-classpath").split(File.pathSeparator)))
    }
}

plugins {
    java
}

apply(plugin = "top.wcpe.mc-testkit")

val target = providers.gradleProperty("target").get()
val mode = providers.gradleProperty("mode").orElse("normal").get()
val driver = providers.gradleProperty("driver").orElse("mcbot").get()
require(driver in setOf("mcbot", "mineflayer"))
require(target in setOf("paper", "folia") && mode in setOf("normal", "missing-ready", "missing-action", "wrong-action"))
val testPort = providers.gradleProperty("testPort").orNull?.toInt()
val program = providers.environmentVariable("NATIVE_PROBE_BIN").orNull?.let { file(it) }
val template = providers.environmentVariable("NATIVE_PROBE_TEMPLATE").orNull
val probe = tasks.jar
layout.buildDirectory.set(file("../../../../.tmp/example-bot/$target"))

sourceSets.main {
    java.srcDir("../../../../harness-core/src/main/java")
}

dependencies {
    compileOnly(fileTree(providers.environmentVariable("NATIVE_PROBE_API_DIR").get()) { include("**/*.jar") })
}

tasks.compileJava {
    options.encoding = "UTF-8"
    options.release.set(if (target == "folia") 17 else 21)
    options.compilerArgs.add("-proc:none")
}

// 对照组只在选择 Mineflayer 时准备脚本和安装依赖。不要写入仓库中的模板目录。
if (driver == "mineflayer") {
    val prepareBot = tasks.register<Copy>("prepareExampleBot") {
        into("../../../../.tmp/example-bot/bot")
        from("../../../../template/bot") {
            include("package.json", "package-lock.json", "src/scenarios/exampleBot.js")
        }
        from("connectAndWait.js") { into("src") }
    }
    tasks.matching { it.name == "npmInstallE2eBot" }.configureEach { dependsOn(prepareBot) }
}

val example = McbotScenario {
    waitReady(timeoutMs = if (mode == "missing-ready") 3000 else 15_000)
    if (mode != "missing-action") {
        chat(if (mode == "wrong-action") "unexpected" else "mc-testkit example bot says hello")
        waitMessage("EXAMPLE_CHAT_RECEIVED")
    }
    disconnectAfterMs = 0
}

configure<McTestkitExtension> {
    backend(target) {
        platform = if (target == "folia") folia else paper
        version = if (target == "folia") "1.20.1" else "1.21.1"
        javaVersion = if (target == "folia") 17 else 21
        port = testPort
        env("EXAMPLE_MODE", mode)
        jvmArg("-XX:ActiveProcessorCount=2")
        templateDirectory(template ?: "server-template")
    }
    scenario("example-bot") {
        backend = target
        resultTimeoutSeconds = 80
        bot {
            username = "ExampleBot"
            if (driver == "mcbot") {
                mcbot {
                    executable = program
                    include(example)
                }
            } else {
                mineflayer()
                action = "example-bot"
                env("EXAMPLE_MODE", mode)
                env("MC_TESTKIT_E2E_BOT_VERSION", if (target == "folia") "1.20.1" else "1.21.1")
                env("MC_TESTKIT_E2E_BOT_READY_TIMEOUT_MS", if (mode == "missing-ready") "3000" else "15000")
            }
        }
    }
    dependencies { pluginUnderTest(from = probe) }
}
