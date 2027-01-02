package com.example.forensics

import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.messaging.PluginMessageListener
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin

/** 独立后端观察端，只接收本夹具的两个合成测试频道。 */
class NetworkTraceObserver : McTestkitHarnessPlugin(), PluginMessageListener {
    private val trace = TrafficCapture()
    private val runtime = System.getenv("TRACE_RUNTIME").orEmpty()
    private val target = System.getenv("TRACE_TARGET").orEmpty()
    private val skipSecond = System.getenv("TRACE_SKIP_SECOND") == "true"
    private var connections = 0

    override fun onHarnessEnabled() {
        if (scenarioId != "network-forensics") {
            fail("观察端只用于独立网络取证任务")
            return
        }
        if (runtime !in setOf("mcbot", "mineflayer") || target !in setOf("paper", "folia")) {
            fail("缺少有效的取证驱动或后端配置")
            return
        }
        for (channel in listOf(TrafficCapture.CHANNEL, TrafficCapture.OTHER)) {
            server.messenger.registerIncomingPluginChannel(this, channel, this)
        }
        runLater(1800L) { observe { error("timeout") } }
    }

    // 来源字段只标注编排配置，采集结果与业务判定始终来自服务端事件。
    private fun receipt() = trace.facts() + mapOf("fixture.runtime" to runtime, "fixture.target" to target)

    // Folia 不同玩家及全局超时可能来自不同线程。日志不输出任何原始消息或身份。
    @Synchronized
    private fun observe(block: () -> Unit) {
        if (isFinished()) return
        try {
            block()
        } catch (invalid: IllegalStateException) {
            val reason = invalid.message?.takeIf { it in REASONS } ?: "invalid"
            fail("网络取证未通过", receipt() + ("reason" to reason))
        }
    }

    @EventHandler
    fun join(event: PlayerJoinEvent) = observe {
        val player = event.player
        check(player.name == "TraceBot") { "identity" }
        trace.join(player, player.uniqueId)
        connections++
        sendReady(player)
    }

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) = observe {
        if (!skipSecond || connections != 2) trace.capture(player, channel, message)
    }

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (command.name != "traceend" || sender !is Player || args.isNotEmpty()) return false
        observe {
            val round = trace.seal(sender)
            sendControlMessage(sender, "TRACE_ENDED:$round")
        }
        return true
    }

    @EventHandler
    fun quit(event: PlayerQuitEvent) = observe {
        if (trace.quit(event.player)) {
            pass("观察端核对了同一身份两次独立连接的频道、顺序、长度与完整摘要", receipt())
        }
    }

    private companion object {
        val REASONS = setOf(
            "unexpected-connection", "identity", "stale-frame", "invalid-end", "incomplete", "missing",
            "count", "channel", "length", "digest", "timeout",
        )
    }
}
