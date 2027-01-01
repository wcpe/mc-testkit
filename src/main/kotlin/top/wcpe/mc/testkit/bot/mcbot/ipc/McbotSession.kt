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

    private var transition: CompletableFuture<Long>? = null

    @Synchronized
    fun expectTransfer(): CompletableFuture<Long> {
        check(!ended.isDone && transition == null) { "连接已关闭或已有切换" }
        return CompletableFuture<Long>().also { transition = it }
    }

    @Synchronized
    fun cancelTransfer(pending: CompletableFuture<Long>) {
        if (transition === pending) transition = null
    }

    @Synchronized
    internal fun respawn(round: Long, reason: String? = null) {
        val prior = lifecycle.round
        if (round <= prior) return
        lifecycle = lifecycle.copy(round = round, state = BotEvent.Connection.State.RESPAWNED)
        val signal = transition ?: return
        transition = null
        if (round == prior + 1 && reason in setOf("transfer", "reconfiguration")) {
            signal.complete(round)
        } else {
            signal.completeExceptionally(IllegalStateException("目标世界没有有效切服事件"))
        }
    }

    internal fun action(requestId: String, action: String, status: BotEvent.Action.Status) {
        lastAction = BotEvent.Action(id, generation, requestId, action, status)
    }

    @Synchronized
    internal fun finish(cause: IllegalStateException? = null) {
        transition?.completeExceptionally(cause ?: IllegalStateException("切服期间连接已断开"))
        transition = null
        val state = if (cause == null) BotEvent.Connection.State.DISCONNECTED else BotEvent.Connection.State.PROCESS_ENDED
        lifecycle = lifecycle.copy(state = state)
        if (cause == null) ended.complete(Unit) else ended.completeExceptionally(cause)
    }

    override fun close() = disconnect(this)
}
