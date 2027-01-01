package top.wcpe.mc.testkit.bot.mcbot.ipc

/** 同一个控制请求可能有多次拨号。只接纳明确离场后按序到达的下一代连接与首次出生。 */
internal class ReconnectAttempt(private val former: McbotSession) {
    private var attempt = 0L
    private var generation = former.generation
    private var waiting = false
    private var spawned = false
    private var complete = false
    var connected: Long? = null
        private set

    /** 只在成功终态返回一次 true，随后仍需连接级能力预检。 */
    fun receive(event: McbotFrame, protocol: Long?): Boolean {
        val gen = event["generation"] as? Long
        when (event["event"]) {
            "connected" -> if (gen == generation && gen > former.generation && !waiting && event["game_protocol"] == protocol) {
                connected = gen
            }
            "spawned" -> if (connected != null && gen == connected && event["spawn_round"] == 1L && event["game_protocol"] == protocol) {
                spawned = true
            }
            "connect_failed", "disconnected" -> if (gen == generation) {
                check(!complete) { "重连预检期间已断开" }
                connected = null
                spawned = false
            }
            "reconnect" -> {
                val number = event["attempt"] as? Long
                when (event["status"]) {
                    "waiting" -> {
                        check(former.ended.isDone && gen == generation && number == attempt + 1 && !complete) { "重连等待次序错误" }
                        attempt++
                        waiting = true
                    }
                    "connecting" -> {
                        check(waiting && number == attempt && gen != null && gen > generation) { "重连拨号代次无效" }
                        generation = gen
                        waiting = false
                        connected = null
                        spawned = false
                    }
                    "completed" -> {
                        check(
                            event["terminal"] == true && event["reason"] == "spawned" && number == attempt &&
                                connected == gen && spawned && !complete,
                        ) { "重连缺少本代出生确认" }
                        complete = true
                        return true
                    }
                    "cancelled", "failed" -> throw event.failure("重连 ${event["status"]}")
                    else -> error("无效重连状态")
                }
            }
        }
        return false
    }
}
