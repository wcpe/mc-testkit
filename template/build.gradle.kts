plugins {
    id("top.wcpe.mc-testkit") version "0.30.0"
}

evaluationDependsOn(":harness")
val harnessJar = project(":harness").tasks.named<Jar>("jar")
val target = providers.gradleProperty("target").orElse("paper").get()
val runtime = providers.gradleProperty("runtime").orElse("mcbot").get()
val profile = providers.gradleProperty("profile").orElse("roles").get()
require(target in setOf("paper", "folia"))
require(runtime in setOf("mcbot", "mineflayer"))
require(profile in setOf("roles", "trio"))
val slots = if (profile == "trio") {
    mapOf("P1" to 1, "P2" to 1, "P3" to 1)
} else {
    mapOf("Admin" to 1, "Target" to 2, "Observer" to 3)
}
val serverFiles = providers.gradleProperty("serverFiles").orElse("server").get()
val testPort = providers.gradleProperty("testPort").orNull?.toInt()
val localBot = providers.gradleProperty("mcbotBin").orNull?.let { file(it) }
val botVersion = providers.gradleProperty("mcbotVersion").orElse("v0.37.0").get()

mcTestkit {
    backend(target) {
        platform = if (target == "folia") folia else paper
        version = if (target == "folia") "1.20.1" else "1.21.1"
        javaVersion = if (target == "folia") 17 else 21
        port = testPort
        jvmArg("-XX:ActiveProcessorCount=2")
        templateDirectory(serverFiles)
        env("MULTI_BOT_SLOTS", slots.entries.joinToString(",") { "${it.key}=${it.value}" })
    }
    scenario("example-bot") {
        backend = target
        resultTimeoutSeconds = 180
        bot {
            username = "ExampleBot"
            if (runtime == "mineflayer") {
                mineflayer()
                action = "example-bot"
            } else {
                mcbot {
                    version = botVersion
                    executable = localBot
                    waitSpawn()
                    waitReady()
                    chat("mc-testkit example bot says hello")
                }
            }
        }
    }

    scenario("multi-bot") {
        backend = target
        resultTimeoutSeconds = 180
        slots.forEach { (player, slot) ->
            bot(player.lowercase()) {
                username = player
                if (runtime == "mineflayer") {
                    mineflayer()
                    action = "multi-bot"
                    env("MULTI_BOT_SLOT", slot.toString())
                } else {
                    mcbot {
                        version = botVersion
                        executable = localBot
                        waitSpawn()
                        waitReady()
                        waitMessage("MULTI_READY:$player")
                        switchItem(slot)
                        command("kitcheckin")
                        waitMessage("MULTI_CHECKED:$player", timeoutMs = 60_000)
                        waitMessage("MULTI_EXIT:$player", timeoutMs = 65_000)
                        disconnectAfterMs = 0
                    }
                }
            }
        }
    }
    scenario("plugin-payload") {
        backend = target
        resultTimeoutSeconds = 180
        bot {
            username = "KitPayload"
            if (runtime == "mineflayer") {
                mineflayer()
                action = "plugin-payload"
            } else {
                mcbot {
                    version = botVersion
                    executable = localBot
                    waitSpawn()
                    waitReady()
                    registerChannel("mc-testkit:payload")
                    sendPayload("mc-testkit:payload", byteArrayOf(0, 1, 2))
                    waitPayload("mc-testkit:payload", byteArrayOf(3, 4, 5))
                    sendPayload("mc-testkit:payload", byteArrayOf(5, 0, -1))
                    waitPayload("mc-testkit:payload", byteArrayOf(-128, 0, 7))
                    unregisterChannel("mc-testkit:payload")
                    waitMessage("PAYLOAD_UNREGISTERED")
                    disconnectAfterMs = 0
                }
            }
        }
    }

    // 两种驱动共用同一组玩家、OP 名单和服务端业务断言。
    for (example in listOf("exec-command-demo", "bot-command")) {
        scenario(example) {
            backend = target
            resultTimeoutSeconds = 180
            val names = if (example == "bot-command") listOf("KitAdmin", "KitGuest") else listOf("KitDemo")
            for (player in names) {
                bot(player.lowercase()) {
                    username = player
                    op = player == "KitAdmin"
                    if (runtime == "mineflayer") {
                        mineflayer()
                        action = example
                    } else {
                        mcbot {
                            version = botVersion
                            executable = localBot
                            waitSpawn()
                            waitReady()
                            execCommand("kitcontrol $player open")
                            execCommands(listOf("kitcontrol $player grant", "kitcontrol $player spend"))
                            if (example == "bot-command") {
                                command("kitpermission")
                                waitMessage("KIT_ALLOWED:${player == "KitAdmin"}")
                            }
                            disconnectAfterMs = 0
                        }
                    }
                }
            }
        }
    }
    dependencies { pluginUnderTest(from = harnessJar) }
}
