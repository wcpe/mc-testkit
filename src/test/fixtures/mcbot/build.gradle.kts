import top.wcpe.mc.testkit.dsl.McTestkitExtension
import top.wcpe.mc.testkit.dsl.McbotMessageKind
import top.wcpe.mc.testkit.dsl.McbotScenario

// 用当前检出的插件和 Harness 做独立消费验证，无需发布到任何仓库。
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

sourceSets.main {
    java.srcDir("../../../../harness-core/src/main/java")
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    val localApi = providers.environmentVariable("NATIVE_PROBE_API_DIR").orNull
    if (localApi != null) {
        compileOnly(fileTree(localApi) { include("**/*.jar") })
    } else {
        compileOnly("dev.folia:folia-api:1.20.1-R0.1-SNAPSHOT")
        compileOnly("net.kyori:adventure-text-serializer-plain:4.14.0")
    }
}

tasks.compileJava {
    options.encoding = "UTF-8"
    options.release.set(17)
    options.compilerArgs.add("-proc:none")
}

val target = providers.gradleProperty("target").orElse("paper").get()
val mode = providers.gradleProperty("mode").orElse("normal").get()
require(target in setOf("paper", "folia")) { "target 仅支持 paper 或 folia" }
require(mode in setOf("normal", "missing", "wrong", "silent", "delayed", "no-ready", "stale", "basic", "matrix", "no-bar")) {
    "验收模式无效"
}
val requestedPaper = providers.gradleProperty("paperVersion").orNull
require(target == "paper" || requestedPaper == null) { "paperVersion 仅适用于 Paper" }
val gameVersion = if (target == "folia") "1.20.1" else requestedPaper ?: "1.21.1"
val testPort = providers.gradleProperty("testPort").orNull?.toInt()
val localBinary = providers.environmentVariable("NATIVE_PROBE_BIN").orNull?.let { file(it) }
val fixedVersion = providers.gradleProperty("mcbotVersion").orNull
val messages = mode != "basic"
val localTemplate = providers.environmentVariable("NATIVE_PROBE_TEMPLATE").orNull
val probe = tasks.jar

// 同一片段在命令前后各使用一次，不把配置回调带入执行期。
val selectSlot = McbotScenario { role ->
    switchItem(role.intParameter("slot"), timeoutMs = 5000L)
}

configure<McTestkitExtension> {
    backend("server") {
        platform = if (target == "folia") folia else paper
        version = gameVersion
        javaVersion = if (gameVersion in setOf("1.20", "1.20.1", "1.20.2", "1.20.4")) 17 else 21
        env("NATIVE_PROBE_VERSION", gameVersion)
        port = testPort
        env("NATIVE_PROBE_MODE", mode)
        jvmArg("-XX:ActiveProcessorCount=2")
        if (localTemplate != null) templateDirectory(localTemplate)
    }
    scenario("native-probe") {
        backend = "server"
        resultTimeoutSeconds = 80
        bot {
            username = if (mode == "wrong") "WrongBot" else "NativeBot"
            mcbot {
                if (fixedVersion != null) version = fixedVersion
                executable = localBinary
                waitSpawn()
                if (messages) waitReady(timeoutMs = if (mode == "no-ready") 2500L else 10_000L)
                if (mode != "missing") include(selectSlot, mapOf("slot" to "5"))
                if (mode != "silent") command("nativecheck")
                if (messages && mode !in setOf("missing", "silent")) {
                    // 同文的系统回执不能替代动作栏，两个游标必须依次推进。
                    if (mode == "matrix" || mode == "no-bar") {
                        waitMessage("NATIVE_SLOT:5", timeoutMs = 5000L, kind = McbotMessageKind.ACTION_BAR)
                    }
                    waitMessage("NATIVE_SLOT:5", timeoutMs = 3000L)
                    include(selectSlot, mapOf("slot" to "6"))
                }
                disconnectAfterMs = 2200L
            }
        }
    }
    dependencies { pluginUnderTest(from = probe) }
}
