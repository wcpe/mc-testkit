plugins {
    id("top.wcpe.mc-testkit") version "0.30.0"
}

evaluationDependsOn(":harness")
val harnessJar = project(":harness").tasks.named<Jar>("jar")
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
