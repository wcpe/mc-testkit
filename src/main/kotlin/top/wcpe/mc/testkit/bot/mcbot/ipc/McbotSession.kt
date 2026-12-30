package top.wcpe.mc.testkit.bot.mcbot.ipc

import top.wcpe.mc.testkit.bot.BotEvent
import top.wcpe.mc.testkit.bot.BotSession
import java.util.concurrent.CompletableFuture

/** 仅引用本次连接。重用同一个 id 时，旧会话的 close 不能关闭新角色。 */
internal class McbotSession(
    override val id: String,
    val generation: Long,
    requestId: String,
    private val disconnect: (McbotSession) -> Unit,
) : BotSession {
    @Volatile
    override var lifecycle = BotEvent.Connection(id, generation, requestId, 1L, BotEvent.Connection.State.SPAWNED)
        private set

    @Volatile
    var lastAction: BotEvent.Action? = null
        private set

    // 写入和断开命令入队在客户端同一临界区完成，等待回执不持锁。
    internal var disconnecting = false
    internal val ended = CompletableFuture<Unit>()

    internal fun respawn(round: Long) {
        lifecycle = lifecycle.copy(round = round, state = BotEvent.Connection.State.RESPAWNED)
    }

    internal fun action(requestId: String, action: String, status: BotEvent.Action.Status) {
        lastAction = BotEvent.Action(id, generation, requestId, action, status)
    }

    internal fun finish(cause: IllegalStateException? = null) {
        val state = if (cause == null) BotEvent.Connection.State.DISCONNECTED else BotEvent.Connection.State.PROCESS_ENDED
        lifecycle = lifecycle.copy(state = state)
        if (cause == null) ended.complete(Unit) else ended.completeExceptionally(cause)
    }

    override fun close() = disconnect(this)
}
