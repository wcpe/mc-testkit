package top.wcpe.mc.testkit.bot.mcbot.ipc

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** 由 mcbot 公开的服务端确认遥测，不填充本地预测值。 */
internal class McbotTelemetry(
    override val id: String,
    override val generation: Long,
    override val round: Long,
    override val subscription: String,
    override val category: String,
) : McbotStream {
    private val queue = ArrayBlockingQueue<McbotTelemetryEvent>(32)

    override fun matches(event: McbotFrame): Boolean =
        event["id"] == id && event["generation"] == generation &&
            event["subscription_id"] == subscription && event["category"] == category

    override fun receive(event: McbotFrame) {
        if (!matches(event)) return
        val sequence = event["sequence"] as? Long ?: 0L
        val payload = when (category) {
            "position_correction" -> {
                val value = event["position"] as? Map<*, *> ?: error("mcbot 位置校正缺少状态")
                McbotTelemetryEvent.PositionCorrection(
                    sequence,
                    value["x"] as? Double ?: error("mcbot 位置校正缺少 x"),
                    value["y"] as? Double ?: error("mcbot 位置校正缺少 y"),
                    value["z"] as? Double ?: error("mcbot 位置校正缺少 z"),
                    value["yaw"] as? Double ?: error("mcbot 位置校正缺少 yaw"),
                    value["pitch"] as? Double ?: error("mcbot 位置校正缺少 pitch"),
                )
            }
            "block_change" -> {
                val value = event["block"] as? Map<*, *> ?: error("mcbot 方块变化缺少状态")
                McbotTelemetryEvent.BlockChange(
                    sequence,
                    value["x"] as? Long ?: error("mcbot 方块变化缺少 x"),
                    value["y"] as? Long ?: error("mcbot 方块变化缺少 y"),
                    value["z"] as? Long ?: error("mcbot 方块变化缺少 z"),
                    value["state_id"] as? Long ?: error("mcbot 方块变化缺少 state_id"),
                )
            }
            else -> error("mcbot 不支持的遥测类别")
        }
        queue.offer(payload)
    }

    fun await(timeoutMs: Long): McbotTelemetryEvent =
        queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
            ?: throw java.util.concurrent.TimeoutException("mcbot 遥测等待超时")
}

internal sealed interface McbotTelemetryEvent {
    val sequence: Long

    data class PositionCorrection(
        override val sequence: Long,
        val x: Double,
        val y: Double,
        val z: Double,
        val yaw: Double,
        val pitch: Double,
    ) : McbotTelemetryEvent

    data class BlockChange(
        override val sequence: Long,
        val x: Long,
        val y: Long,
        val z: Long,
        val stateId: Long,
    ) : McbotTelemetryEvent
}
