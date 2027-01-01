plugins {
    id("top.wcpe.mc-testkit") version "0.30.0"
}

evaluationDependsOn(":harness")
val harnessJar = project(":harness").tasks.named<Jar>("jar")
val recoveryMode = providers.gradleProperty("recoveryMode").orElse("normal").get()
require(recoveryMode in setOf("normal", "reject", "timeout", "unavailable")) { "未知接管模式" }
val target = providers.gradleProperty("target").orElse("paper").get()
val runtime = providers.gradleProperty("runtime").orElse("mcbot").get()
val basePort = providers.gradleProperty("testPort").orElse("25680").get().toInt()
val serverFiles = providers.gradleProperty("serverFiles").orElse("server").get()
val localBot = providers.gradleProperty("mcbotBin").orNull?.let { file(it) }
val botVersion = providers.gradleProperty("mcbotVersion").orElse("v0.37.0").get()
require(target in setOf("folia", "paper") && runtime in setOf("mineflayer", "mcbot"))
require(basePort in 1..65533)

mcTestkit {
    for ((offset, node) in listOf("hub", "game").withIndex()) {
        backend(node) {
            platform = if (target == "folia") folia else paper
            version = if (target == "folia") "1.20.1" else "1.21.1"
            javaVersion = if (target == "folia") 17 else 21
            port = basePort + offset
            if (node == "game") env("KIT_RECOVERY_MODE", recoveryMode)
            jvmArg("-XX:ActiveProcessorCount=2")
            templateDirectory(serverFiles)
        }
    }
    proxy("gate") {
        platform = bungeecord
        routesTo("hub", "game")
        javaVersion = 17
        port = basePort + 2
        jvmArg("-XX:ActiveProcessorCount=2")
        templateDirectory("proxy")
    }
    scenario("quit-reconnect") {
        backend = "hub"
        resultTimeoutSeconds = 180
        bot {
            username = "KitReturn"
            if (runtime == "mineflayer") {
                mineflayer()
                action = "quit-reconnect"
            } else {
                mcbot {
                    version = botVersion
                    executable = localBot
                    waitSpawn()
                    waitReady()
                    reconnect(delayMs = 30_500, maxAttempts = 2)
                    chat("E2E_QUIT_RECONNECT_REJOINED")
                }
            }
        }
    }

    scenario("crash-takeover") {
        backends("hub", "game")
        via = "gate"
        expectBackendExit("hub", 70)
        resultTimeoutSeconds = if (recoveryMode == "normal") 90 else 25
        if (recoveryMode == "unavailable") {
            // 只从本轮代理的候选列表移除存活服，保留其进程，模拟无可用回退路由。
            beforeScenario {
                val config = File(checkNotNull(it.proxyRunDir), "config.yml")
                val yaml = org.yaml.snakeyaml.Yaml()
                val data = yaml.load<Map<String, Any>>(config.readText())
                val listener = (data["listeners"] as List<*>).single() as Map<*, *>
                val priorities = listener["priorities"] as MutableList<*>
                check(priorities == listOf("hub", "game"))
                priorities.removeAt(1)
                config.writeText(yaml.dump(data))
            }
        }
        bot {
            username = "KitRecovery"
            if (runtime == "mineflayer") {
                mineflayer()
                action = "crash-takeover"
            } else {
                mcbot {
                    version = botVersion
                    executable = localBot
                    waitSpawn()
                    waitMessage("KIT_READY:hub")
                    switchItem(2)
                    switchServer("game", "KIT_READY:game", command = "kitfailover", timeoutMs = 15_000)
                    switchItem(6)
                    command("kitrecover")
                    waitMessage("KIT_CHECKED:game")
                    disconnectAfterMs = 0
                }
            }
        }
    }

    scenario("cross-server") {
        backends("hub", "game")
        via = "gate"
        requireAllBackends = true
        resultTimeoutSeconds = 180
        bot {
            username = "KitTraveler"
            if (runtime == "mineflayer") {
                mineflayer()
                action = "cross-server"
            } else {
                mcbot {
                    version = botVersion
                    executable = localBot
                    waitSpawn()
                    waitMessage("KIT_VISIT:hub:1")
                    for (visit in 1..5) {
                        val node = if (visit % 2 == 0) "game" else "hub"
                        if (visit > 1) switchServer(node, "KIT_VISIT:$node:$visit", command = "kitroute $node")
                        switchItem(visit)
                        command("kitvisit $visit")
                        waitMessage("KIT_CHECKED:$node:$visit")
                    }
                    disconnectAfterMs = 0
                }
            }
        }
    }
    dependencies { pluginUnderTest(from = harnessJar) }
}
