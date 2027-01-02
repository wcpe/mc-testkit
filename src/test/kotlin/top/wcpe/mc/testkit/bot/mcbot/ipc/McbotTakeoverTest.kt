package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.WAIT
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Timeout(20)
class McbotTakeoverTest {
    @Test
    @DisplayName("代理断开时只重建一次同身份连接，新代次重新预检并等候存活服就绪")
    fun reconnectsOnceWithoutReplayingTrigger() = McbotPeer().use { peer ->
        peer.negotiate()
        peer.spawn(messages = true)
        fun caps(body: String) = body
            .replace("\"events\":[", "\"events\":[\"telemetry\",")
            .replace("\"categories\":[", "\"categories\":[\"state\",")
        val requirements = McbotPeer.actions(true).toSet() + "state"
        val attempts = AtomicInteger()
        val call = peer.start {
            val current = switchServer(session("b"), "kitfailover", "KIT_READY:game", WAIT) { timeout ->
                attempts.incrementAndGet()
                spawn("b", "DemoBot", "example.com:25565", 763, timeout, required = requirements)
            }
            assertEquals(2L, current.generation)
        }
        val key = peer.request("command")["request_id"]
        peer.action(key, "command", "accepted")
        peer.action(key, "command", "completed")
        peer.send("""{"event":"disconnected","id":"b","generation":1}""")
        // 接管回调已发起创建请求，对端只响应这一份，不能用 spawn 辅助方法再创建一次。
        peer.capabilities(body = caps(McbotPeer.CAPABILITIES), messages = true)
        val retry = peer.request("spawn")
        assertEquals("b", retry["id"])
        assertEquals("DemoBot", retry["username"])
        val identity = """"id":"b","generation":2,"game_protocol":763"""
        peer.send("""{"event":"connected",$identity,"request_id":"${retry["request_id"]}"}""")
        peer.send("""{"event":"spawned",$identity,"spawn_round":1}""")
        peer.connection(generation = 2, required = McbotPeer.actions(true), body = caps(McbotPeer.CONNECTION))
        val snapshot = peer.request("state")
        val state = """{"status":"ready","ready":true,"spawn_round":1,"position":{"x":1,"y":70,"z":2}}"""
        peer.send("""{"event":"state",$identity,"request_id":"${snapshot["request_id"]}","state":$state}""")
        fun subscription(cmd: String) {
            val frame = peer.request(cmd)
            assertEquals(2L, frame["generation"])
            val fields = """"request_id":"${frame["request_id"]}","category":"message","subscription_id":"${frame["subscription_id"]}""""
            peer.send("""{"event":"${cmd}d","id":"b","generation":2,$fields}""")
        }
        subscription("subscribe")
        val query = peer.request("wait_message")
        assertEquals(2L, query["generation"])
        assertEquals("KIT_READY:game", query["text"])
        val id = query["request_id"]
        peer.action(id, "wait_message", "accepted", generation = 2)
        val msg = """{"cursor":1,"spawn_round":1,"kind":"system","text":"KIT_READY:game","literal":true}"""
        val fields = """"request_id":"$id","action":"wait_message","status":"completed","terminal":true,"message":$msg"""
        peer.send("""{"event":"action","id":"b","generation":1,$fields}""")
        assertFalse(call.isDone)
        peer.send("""{"event":"action","id":"b","generation":2,$fields}""")
        subscription("unsubscribe")
        call.awaitSuccess()
        assertEquals(1, attempts.get())
    }

    @Test
    @DisplayName("普通切服、进程异常和取消均不允许登记后续重连")
    fun refusesUnexpectedRecovery() {
        val failed = McbotSession("b", 1, "spawn") {}
        val pending = failed.expectTransfer(allowDisconnect = true)
        failed.finish(IllegalStateException("进程退出"))
        assertFailsWith<ExecutionException> { pending.get(1, TimeUnit.SECONDS) }
        assertFalse(failed.disconnecting)
        val cancelled = McbotSession("b", 1, "spawn") {}
        val late = cancelled.expectTransfer(allowDisconnect = true)
        cancelled.cancelTransfer(late)
        cancelled.finish()
        assertFalse(late.isDone)
        assertFalse(cancelled.disconnecting)
        val current = McbotSession("b", 1, "spawn") {}
        val same = current.expectTransfer(allowDisconnect = true)
        current.respawn(2, "transfer")
        assertEquals(2L, same.get(1, TimeUnit.SECONDS))
        current.finish()
        assertTrue(current.ended.isDone)
        assertFalse(current.disconnecting)
    }
}
