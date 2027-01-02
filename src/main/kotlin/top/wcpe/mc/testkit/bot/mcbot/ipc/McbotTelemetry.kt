package top.wcpe.mc.testkit.bot.mcbot.ipc

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** JSON 的整数与小数都可以表示坐标和角度。缺失、非数字及非有限值绝不补零。 */
internal fun Map<*, *>.positionNumber(field: String): Double? =
    (get(field) as? Number)?.toDouble()?.takeIf { it.isFinite() }

/** 由 mcbot 公开的服务端确认遥测，不填充本地预测值。 */
internal class McbotTelemetry(
    override val id: String,
    override val generation: Long,
    override val round: Long,
    override val subscription: String,
    override val category: String,
) : McbotStream {
    private val queue = ArrayBlockingQueue<McbotTelemetryEvent>(32)

    @Volatile private var failure: IllegalStateException? = null

    override fun close(cause: IllegalStateException) {
        if (failure != null) return
        failure = cause
        queue.clear()
        queue.offer(McbotTelemetryEvent.Closed)
    }

    override fun matches(event: McbotFrame): Boolean =
        event["id"] == id && event["generation"] == generation &&
            event["subscription_id"] == subscription && event["category"] == category &&
            ("spawn_round" !in event || event["spawn_round"] == round)

    override fun receive(event: McbotFrame) {
        if (failure != null || !matches(event)) return
        val sequence = event["sequence"] as? Long ?: 0L
        val payload = when (category) {
            "position_correction" -> {
                val value = event["position"] as? Map<*, *> ?: error("mcbot 位置校正缺少状态")
                McbotTelemetryEvent.PositionCorrection(
                    sequence,
                    value.positionNumber("x") ?: error("mcbot 位置校正缺少 x"),
                    value.positionNumber("y") ?: error("mcbot 位置校正缺少 y"),
                    value.positionNumber("z") ?: error("mcbot 位置校正缺少 z"),
                    value.positionNumber("yaw") ?: error("mcbot 位置校正缺少 yaw"),
                    value.positionNumber("pitch") ?: error("mcbot 位置校正缺少 pitch"),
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

    fun await(timeoutMs: Long): McbotTelemetryEvent {
        failure?.let { throw it }
        val event = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        failure?.let { throw it }
        return event ?: throw java.util.concurrent.TimeoutException("mcbot 遥测等待超时")
    }
}

internal sealed interface McbotTelemetryEvent {
    val sequence: Long

    object Closed : McbotTelemetryEvent {
        override val sequence = -1L
    }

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
