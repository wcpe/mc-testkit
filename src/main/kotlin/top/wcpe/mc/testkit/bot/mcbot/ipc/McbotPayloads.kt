package top.wcpe.mc.testkit.bot.mcbot.ipc

import java.util.Arrays
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** 插件频道订阅与一次出生、连接代次绑定。只在执行期保存原始字节。 */
internal class McbotPayloads(
    override val id: String,
    override val generation: Long,
    override val round: Long,
    override val subscription: String,
    override val category: String = "payload",
) : McbotStream {
    private val queue = ArrayBlockingQueue<McbotPayload>(32)

    @Volatile
    var dropped: Long = 0
        private set

    override fun matches(event: McbotFrame): Boolean =
        event["id"] == id && event["generation"] == generation &&
            event["subscription_id"] == subscription && event["category"] == category

    override fun receive(event: McbotFrame) {
        if (!matches(event)) return
        dropped = maxOf(dropped, event["dropped_payloads"] as? Long ?: event["dropped"] as? Long ?: 0L)
        val channel = event["channel"] as? String ?: error("mcbot 插件消息缺少频道")
        val encoded = event["data_base64"] as? String ?: error("mcbot 插件消息缺少二进制数据")
        val data = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            error("mcbot 插件消息 Base64 无效")
        }
        if (!queue.offer(McbotPayload(channel, data))) dropped++
    }

    fun await(timeoutMs: Long, channel: String, expected: ByteArray? = null): McbotPayload {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw java.util.concurrent.TimeoutException("mcbot 插件消息等待超时")
            val value = queue.poll(remaining, TimeUnit.NANOSECONDS)
                ?: throw java.util.concurrent.TimeoutException("mcbot 插件消息等待超时")
            if (value.channel != channel) continue
            if (expected == null || Arrays.equals(value.data, expected)) return value
        }
    }
}

internal interface McbotStream {
    val id: String
    val generation: Long
    val round: Long
    val subscription: String
    val category: String
    fun matches(event: McbotFrame): Boolean
    fun receive(event: McbotFrame)
}

internal class McbotPayload(
    val channel: String,
    val data: ByteArray,
)
