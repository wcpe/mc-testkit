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
tasks.compileJava { options.encoding = "UTF-8"; options.release.set(if (providers.gradleProperty("target").get() == "folia") 17 else 21); options.compilerArgs.add("-proc:none") }

val target = providers.gradleProperty("target").get()
val mode = providers.gradleProperty("mode").get()
require(target in setOf("paper", "folia") && mode in setOf("respawn", "reconnect", "transfer"))
val portBase = providers.gradleProperty("testPort").orElse("25763").get().toInt()
val proxyMode = mode == "transfer"
val staleOnly = providers.gradleProperty("staleOnly").orElse("false").get().toBooleanStrict()
val binary = providers.environmentVariable("NATIVE_PROBE_BIN").orNull?.let { file(it) }
val template = providers.environmentVariable("NATIVE_PROBE_TEMPLATE").orNull
val probe = tasks.jar
layout.buildDirectory.set(file("../../../../.tmp/accept/$target-$mode"))

configure<McTestkitExtension> {
    val names = if (proxyMode) listOf("first", "second") else listOf("first")
    for ((index, name) in names.withIndex()) {
        backend(name) {
            platform = if (target == "folia") folia else paper
            version = if (target == "folia") "1.20.1" else "1.21.1"
            javaVersion = if (target == "folia") 17 else 21
            port = portBase + index
            jvmArg("-XX:ActiveProcessorCount=2")
            env("RECOVERY_MODE", mode)
            env("RECOVERY_STALE_ONLY", staleOnly.toString())
            if (template != null) templateDirectory(template)
        }
    }
    if (proxyMode) {
        proxy("gate") {
            platform = bungeecord
            templateDirectory("../../../../template/proxy")
            routesTo("first", "second")
            port = portBase + 2
            javaVersion = 17
            jvmArg("-XX:ActiveProcessorCount=2")
        }
    }
    scenario("recovery") {
        if (proxyMode) {
            backends("first", "second")
            via = "gate"
            requireAllBackends = true
        } else {
            backend = "first"
        }
        resultTimeoutSeconds = 200
        barrier("checked") {
            participants("traveler", "observer")
            timeoutMs = 60_000
        }
        bot("observer") {
            username = "Observer"
            mcbot {
                executable = binary
                waitReady(60_000)
                repeat(3) { index ->
                    awaitBarrier("checked")
                    switchItem(6)
                    command("recover observer ${index + 1}")
                    waitMessage("OBS:${index + 1}")
                }
                disconnectAfterMs = 0
            }
        }
        bot("traveler") {
            username = "Traveler"
            mcbot {
                executable = binary
                waitReady(60_000)
                for (round in 1..3) {
                    registerChannel("probe:target")
                    waitStateAt(7.5, 160.0, 7.5, radius = 1.0)
                    switchItem(2)
                    sendPayload("probe:target", byteArrayOf(2, round.toByte()))
                    waitInventory {
                        synced()
                        slot(36, round)
                    }
                    sendPayload("probe:target", byteArrayOf(3, round.toByte()))
                    waitInventory {
                        openWindow()
                        slot(0, 10 + round)
                    }
                    sendPayload("probe:target", byteArrayOf(4, round.toByte()))
                    interactEntityFromPayload("probe:target", byteArrayOf(1, round.toByte()))
                    waitMessage("TOUCHED:$round")
                    command("recover block $round")
                    waitBlockChange(9, 160, 7, 1)
                    moveTo(8.5, 160.0, 7.5, radius = 0.4)
                    waitMessage("ARRIVED:$round")
                    command("recover verify $round")
                    waitMessage("VERIFIED:$round")
                    unregisterChannel("probe:target")
                    awaitBarrier("checked")
                    if (round < 3) {
                        when (mode) {
                            "respawn" -> {
                                command("recover die $round")
                                waitMessage("DIED:$round")
                                respawn("NEW:${round + 1}")
                            }
                            "reconnect" -> reconnect(delayMs = 3500, maxAttempts = 1, timeoutMs = 60_000)
                            "transfer" -> switchServer(
                                if (round == 1) "second" else "first",
                                "NEW:${round + 1}",
                                "recover transfer $round",
                            )
                        }
                    }
                }
                disconnectAfterMs = 0
            }
        }
    }
    dependencies { pluginUnderTest(from = probe) }
}
