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
    val channel: String,
) : McbotStream {
    override val category = "payload"
    private val queue = ArrayBlockingQueue<McbotPayload>(32)
    private val terminal = McbotPayload("", ByteArray(0))

    @Volatile
    private var failure: IllegalStateException? = null

    override fun matches(event: McbotFrame): Boolean =
        event["id"] == id && event["generation"] == generation &&
            event["subscription_id"] == subscription && event["category"] == category &&
            (event["channel"] == channel || event["event"] != "payload" && "channel" !in event) &&
            ("spawn_round" !in event || event["spawn_round"] == round)

    // 由协议读线程在客户端锁内交付，不能因某个消费端停读阻塞其他角色。
    override fun receive(event: McbotFrame) {
        if (!matches(event) || failure != null) return
        if ((event["dropped"] as? Long ?: 0L) > 0) {
            overflow("订阅发生丢帧")
            return
        }
        val encoded = event["data_base64"] as? String
        if (encoded == null || encoded.length > MAX_ENCODED || encoded.length % 4 != 0) {
            close("编码长度无效")
            return
        }
        val data = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            close("Base64 无效")
            return
        }
        if (data.size > MAX_INBOUND || Base64.getEncoder().encodeToString(data) != encoded) {
            close("数据超限或编码不规范")
        } else if (!queue.offer(McbotPayload(channel, data))) {
            overflow("接收队列已满")
        }
    }

    private fun overflow(reason: String) {
        close(McbotRoleFailure("PAYLOAD_OVERFLOW", "mcbot 插件消息$reason"))
    }

    fun checkOverflow() {
        (failure as? McbotRoleFailure)?.let { throw it }
    }

    fun close(reason: String) = close(IllegalStateException("mcbot 插件消息$reason"))

    override fun close(cause: IllegalStateException) {
        if (failure != null) return
        failure = cause
        queue.clear()
        queue.offer(terminal)
    }

    fun awaitTarget(timeoutMs: Long, prefix: ByteArray): Int {
        val data = next(timeoutMs) { bytes ->
            bytes.size == prefix.size + Int.SIZE_BYTES && prefix.indices.all { prefix[it] == bytes[it] }
        }.data
        return java.nio.ByteBuffer.wrap(data, prefix.size, Int.SIZE_BYTES).int
    }

    fun await(timeoutMs: Long, channel: String, expected: ByteArray? = null): McbotPayload {
        require(channel == this.channel) { "插件消息等待频道与订阅不符" }
        return next(timeoutMs) { expected == null || Arrays.equals(it, expected) }
    }

    private fun next(timeoutMs: Long, matches: (ByteArray) -> Boolean): McbotPayload {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            failure?.let { throw it }
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw java.util.concurrent.TimeoutException("mcbot 插件消息等待超时")
            val value = queue.poll(remaining, TimeUnit.NANOSECONDS)
                ?: throw java.util.concurrent.TimeoutException("mcbot 插件消息等待超时")
            failure?.let { throw it }
            if (matches(value.data)) return value
        }
    }

    private companion object {
        const val MAX_INBOUND = 1024 * 1024
        const val MAX_ENCODED = (MAX_INBOUND + 2) / 3 * 4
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

    /** 仅有本地等待队列的订阅需要唤醒消费者。远端等待通过在途请求结束。 */
    fun close(cause: IllegalStateException) = Unit
}

internal class McbotPayload(
    val channel: String,
    val data: ByteArray,
)
