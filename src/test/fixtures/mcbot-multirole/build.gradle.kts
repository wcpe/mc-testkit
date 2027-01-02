import top.wcpe.mc.testkit.dsl.McTestkitExtension
import top.wcpe.mc.testkit.dsl.McbotFailurePolicy
import top.wcpe.mc.testkit.dsl.McbotScenario
import kotlin.concurrent.thread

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
val isolate = mode in setOf("isolate", "slow")
val parked = mode in setOf("cancel", "eof")
require(target in setOf("paper", "folia") && (isolate || parked || mode in setOf("normal", "timeout", "disconnect")))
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
    command("rolecheck $role 0")
    waitMessage("ROLE_SLOT:$role:0:$slot", timeoutMs = 20_000)
    awaitBarrier("phase")
    if (parked) {
        command("rolecheck $role park")
        waitMessage("NEVER_RELEASE", timeoutMs = 40_000)
    }
    if (isolate && role == "target") {
        failurePolicy = McbotFailurePolicy.ISOLATE
        if (mode == "slow") registerChannel("probe:burst")
        command("rolecheck target fault")
        if (mode == "slow") {
            // 先等整个突发结束，故意不取走队列中的插件消息。
            waitMessage("BURST_END")
            waitPayload("probe:burst")
        }
        waitMessage("NEVER_RELEASE", timeoutMs = 30_000)
        return@McbotScenario
    }
    if (isolate) waitMessage("TARGET_LEFT", timeoutMs = 20_000)
    command("rolecheck $role 1")
    waitMessage("ROLE_SLOT:$role:1:$slot", timeoutMs = 20_000)
    awaitBarrier(if (isolate) "survivors" else "phase")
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
        if (isolate) {
            barrier("survivors") { participants("admin", "worker-1", "worker-2", "worker-3") }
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

// 仅故障夹具使用。在所有玩家的命令均已到达服务端后，中断本次验证任务的实际等待线程。
if (parked) {
    val cancel = mode == "cancel"
    val marker = layout.buildDirectory.file("mc-testkit/results/roles-parked").get().asFile
    tasks.matching { it.name == "e2eMcbotMultirole" }.configureEach {
        doFirst {
            check(!marker.exists() || marker.delete())
            if (cancel) {
                val owner = Thread.currentThread()
                thread(isDaemon = true, name = "fixture-cancel") {
                    val deadline = System.nanoTime() + 90_000_000_000L
                    while (!marker.isFile && owner.isAlive && System.nanoTime() < deadline) Thread.sleep(50)
                    if (marker.isFile && owner.stackTrace.any { it.className == "top.wcpe.mc.testkit.task.McbotRoles" && it.methodName == "run" }) {
                        owner.interrupt()
                    }
                }
            }
        }
    }
}
