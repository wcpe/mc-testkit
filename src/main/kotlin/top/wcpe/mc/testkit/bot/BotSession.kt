package top.wcpe.mc.testkit.bot

/**
 * 一个执行期角色。脚本进程退出与玩家离场是不同的事件。
 * 事件仅保留关联字段，不保存命令、聊天或原始诊断内容。
 */
internal interface BotSession : AutoCloseable {
    val id: String
    val lifecycle: BotEvent.Lifecycle
}

internal sealed interface BotEvent {
    val id: String

    sealed interface Lifecycle : BotEvent

    /** 脚本自行控制连接，编排器只能确认对应进程是否仍在运行。 */
    data class Script(override val id: String, val running: Boolean) : Lifecycle

    /** 出生不带独立请求号，沿用本次发起连接的请求标识。 */
    data class Connection(
        override val id: String,
        val generation: Long,
        val requestId: String,
        val round: Long,
        val state: State,
    ) : Lifecycle {
        enum class State { SPAWNED, RESPAWNED, DISCONNECTED, PROCESS_ENDED }
    }

    data class Action(
        override val id: String,
        val generation: Long,
        val requestId: String,
        val action: String,
        val status: Status,
    ) : BotEvent {
        enum class Status { ACCEPTED, COMPLETED, FAILED, CANCELLED, TIMEOUT }
    }
}
