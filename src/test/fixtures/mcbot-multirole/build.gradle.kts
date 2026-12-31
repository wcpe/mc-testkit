import top.wcpe.mc.testkit.dsl.McTestkitExtension
import top.wcpe.mc.testkit.dsl.McbotScenario

// 与单人夹具一样，直接加载当前工作树生成的插件测试类路径。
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
require(target in setOf("paper", "folia") && mode in setOf("normal", "timeout", "disconnect"))
val testPort = providers.gradleProperty("testPort").orNull?.toInt()
val program = providers.environmentVariable("NATIVE_PROBE_BIN").orNull?.let { file(it) }
val template = providers.environmentVariable("NATIVE_PROBE_TEMPLATE").orNull
val probe = tasks.jar
layout.buildDirectory.set(file("../../../../.tmp/multirole/$target"))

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

val play = McbotScenario { ctx ->
    val role = ctx.role
    val slot = ctx.intParameter("slot")
    waitReady(15_000)
    switchItem(slot)
    repeat(2) { round ->
        command("rolecheck $role $round")
        waitMessage("ROLE_SLOT:$role:$round:$slot", timeoutMs = 20_000)
        awaitBarrier("phase")
    }
    chat("$role-ready")
    waitMessage("ROLE_CHAT:$role")
    disconnectAfterMs = 0
}

configure<McTestkitExtension> {
    backend(target) {
        platform = if (target == "folia") folia else paper
        version = if (target == "folia") "1.20.1" else "1.21.1"
        javaVersion = if (target == "folia") 17 else 21
        port = testPort
        env("PROBE_MODE", mode)
        jvmArg("-XX:ActiveProcessorCount=2")
        if (template != null) templateDirectory(template)
    }
    scenario("mcbot-multirole") {
        backend = target
        resultTimeoutSeconds = 80
        barrier("phase") {
            participants("admin", "target", "worker-1", "worker-2", "worker-3")
            timeoutMs = if (mode == "timeout") 3500 else 15_000
        }
        listOf("admin", "target", "worker").forEachIndexed { index, role ->
            bot(role) {
                username = role.replaceFirstChar { it.uppercaseChar() }
                count = if (role == "worker") 3 else 1
                mcbot {
                    executable = program
                    include(play, mapOf("slot" to (index + 1).toString()))
                }
            }
        }
    }
    dependencies { pluginUnderTest(from = probe) }
}
