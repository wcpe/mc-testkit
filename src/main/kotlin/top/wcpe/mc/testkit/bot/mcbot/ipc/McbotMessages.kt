package top.wcpe.mc.testkit.bot.mcbot.ipc

import java.util.concurrent.ArrayBlockingQueue

/** 不使用自动生成的 toString，避免把正文带进异常诊断。 */
internal class McbotMessage(val cursor: Long, val kind: String, val text: String?, val literal: Boolean)

/** 可选的实时消费入口。慢消费者限存 8 条，每条正文受上游 64 KiB 限制，不能堵住控制管道。 */
internal class McbotInbox {
    private val messages = ArrayBlockingQueue<McbotMessage>(8)

    @Volatile
    var overflow = 0L
        private set

    fun poll(): McbotMessage? = messages.poll()

    internal fun clear() = messages.clear()

    internal fun offer(cursor: Long, message: Map<*, *>) {
        val kind = message["kind"] as? String ?: error("mcbot 订阅消息缺少来源")
        val text = (message["text"] as? String)?.takeIf { message["text_omitted"] != true && it.toByteArray().size <= 64 * 1024 }
        if (!messages.offer(McbotMessage(cursor, kind, text, message["literal"] == true))) overflow++
    }
}

/** 订阅与某一次出生绑定。未请求实时正文时只保留统计，历史和原子匹配由 mcbot 维护。 */
internal class McbotMessages(
    override val id: String,
    override val generation: Long,
    override val round: Long,
    override val subscription: String,
    val inbox: McbotInbox?,
) : McbotStream {
    override val category: String = "message"
    private var lastCursor = 0L
    var delivered = 0L
        private set
    var dropped = 0L
        private set

    override fun matches(event: McbotFrame): Boolean =
        event["id"] == id && event["generation"] == generation &&
            event["subscription_id"] == subscription && event["category"] == "message"

    override fun receive(event: McbotFrame) {
        if (!matches(event)) return
        recordDrops(event)
        val message = event["message"] as? Map<*, *> ?: error("mcbot 订阅消息缺少内容")
        if (message["spawn_round"] != round) return
        val cursor = message["cursor"] as? Long ?: error("mcbot 订阅消息缺少游标")
        if (cursor <= lastCursor) return
        lastCursor = cursor
        delivered++
        inbox?.offer(cursor, message)
    }

    override fun close(cause: IllegalStateException) {
        inbox?.clear()
    }

    fun recordDrops(event: McbotFrame) {
        dropped = maxOf(dropped, event["dropped"] as? Long ?: 0L)
    }

    fun snapshotCursor(event: McbotFrame): Long {
        val caps = event["capabilities"] as? Map<*, *>
        val history = caps?.get("message_history") as? Map<*, *>
        val cursor = history?.get("cursor") as? Long
        check(
            event["id"] == id && event["generation"] == generation && event["ipc_version"] == IPC_VERSION &&
                caps?.get("scope") == "connection" && caps["connection_state"] == "connected" &&
                cursor != null && cursor >= 0,
        ) { "mcbot 连接消息游标无效" }
        return cursor
    }
}

/** 同时检查子进程回执，拒绝把同文动作栏、旧游标或非字面组件当成等待结果。 */
internal class McbotMatch(val text: String, val kind: String = "system", val contains: Boolean = false) {
    fun fields(round: Long, afterCursor: Long): McbotFrame = mapOf(
        "spawn_round" to round,
        "after_cursor" to afterCursor,
        "message_kind" to kind,
        "literal_only" to true,
        (if (contains) "contains" else "text") to text,
    )

    fun matchedCursor(event: McbotFrame, round: Long, afterCursor: Long): Long {
        val msg = event["message"] as? Map<*, *> ?: error("mcbot 等待回执缺少消息")
        val cursor = msg["cursor"] as? Long
        val body = msg["text"] as? String
        check(
            cursor != null && cursor > afterCursor && msg["spawn_round"] == round && msg["kind"] == kind &&
                msg["literal"] == true && msg["text_omitted"] != true && body != null &&
                (if (contains) text in body else text == body),
        ) { "mcbot 等待回执与消息条件不符" }
        return cursor
    }
}
