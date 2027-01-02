package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.WAIT
import top.wcpe.mc.testkit.dsl.McbotInventory
import top.wcpe.mc.testkit.dsl.McbotSpec
import top.wcpe.mc.testkit.task.requiredMcbotActions
import java.util.concurrent.ExecutionException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 用独立 IPC 对端控制响应顺序。所有响应都使用实际发出的请求号。 */
@Timeout(25)
class McbotWorldTest {
    private val identity = """"id":"b","generation":1"""
    private val commands = listOf("command", "move_to", "wait_message", "respawn", "register_channel", "interact_entity")

    private fun caps(body: String): String {
        val online = body.contains(""""scope":"connection"""")
        val extra = commands.takeLast(3).joinToString(",") {
            """{"name":"$it","supports_async":true,"protocol_supported":true,"available":$online}"""
        }
        return body.replace("\"actions\":[", "\"actions\":[$extra,")
            .replace("\"events\":[", "\"events\":[\"telemetry\",\"inventory\",\"payload\",")
            .replace(
                "\"categories\":[",
                "\"payload_encoding\":\"base64\",\"categories\":[\"inventory\",\"state\",\"block_change\",\"payload\",",
            )
    }

    private fun McbotPeer.begin(): McbotSession {
        negotiate()
        val required = (commands + listOf("inventory", "state", "telemetry:block_change")).toSet()
        val join = start { spawn("b", "DemoBot", "example.invalid:25565", 763, WAIT, required = required) }
        capabilities(caps(McbotPeer.CAPABILITIES), required = commands)
        val key = request("spawn")["request_id"]
        send("""{"event":"connected",$identity,"request_id":"$key","game_protocol":763}""")
        send("""{"event":"spawned",$identity,"spawn_round":1,"game_protocol":763}""")
        connection(required = commands, body = caps(McbotPeer.CONNECTION))
        join.awaitSuccess()
        return client.session("b")
    }

    private fun McbotPeer.change(round: Int, reason: String = "death") {
        send("""{"event":"respawned",$identity,"spawn_round":$round,"reason":"$reason","game_protocol":763}""")
    }

    private fun McbotPeer.sync() {
        val call = start { ping(WAIT) }
        val key = request("ping")["request_id"]
        send("""{"event":"pong","request_id":"$key"}""")
        call.awaitSuccess()
    }

    private fun McbotPeer.ack(cmd: String, category: String): String {
        val req = request(cmd)
        val id = req["subscription_id"] as String
        assertEquals("b", req["id"])
        send("""{"event":"${cmd}d",$identity,"category":"$category","subscription_id":"$id","request_id":"${req["request_id"]}"}""")
        return id
    }

    private fun McbotPeer.state(key: Any?, round: Int, ready: Boolean) {
        val fields = """"state":{"status":"ready","ready":$ready,"spawn_round":$round,"position":{"x":2,"y":70.0,"z":3}}"""
        send("""{"event":"state",$identity,"request_id":"$key","spawn_round":$round,$fields}""")
    }

    @Test
    @DisplayName("切服与重生只接受新世界的权威位置和系统回执，旧引用不能向同一连接发动作")
    fun waitsForNewStateAndNewReady() {
        for (reason in listOf("death", "respawn", "transfer", "reconfiguration")) {
            McbotPeer().use { p ->
                val original = p.begin()
                val direct = reason == "death" || reason == "respawn"
                val task = p.start {
                    val current = if (direct) respawn(original, "NEW", WAIT) else switchServer(original, "world", "NEW", WAIT)
                    assertNotSame(original, current)
                    assertEquals(2L, current.lifecycle.round)
                    assertEquals("wait_message", current.lastAction?.action)
                    original.close()
                    command("b", "after", WAIT, owner = current)
                }
                val trigger = if (direct) "respawn" else "command"
                val key = p.request(trigger)["request_id"]
                p.action(key, trigger, "accepted")
                p.change(2, reason)
                p.action(key, trigger, "completed")
                p.connection(required = commands, body = caps(McbotPeer.CONNECTION))
                val stale = p.request("state")["request_id"]
                assertFailsWith<IllegalStateException> { p.client.session("b") }
                assertFailsWith<IllegalStateException> { p.client.command("b", "early", WAIT) }
                p.state(stale, 1, true)
                val pending = p.request("state")["request_id"]
                p.state(pending, 2, false)
                val fresh = p.request("state")["request_id"]
                p.state(stale, 2, true)
                p.sync()
                assertFalse(task.isDone)
                p.state(fresh, 2, true)
                val stream = p.ack("subscribe", "message")
                val wait = p.request("wait_message")
                assertFailsWith<IllegalStateException> { p.client.session("b") }
                assertEquals(2L, wait["spawn_round"])
                val fields = """"request_id":"${wait["request_id"]}","action":"wait_message""""
                p.action(wait["request_id"], "wait_message", "accepted")
                val hit = """{"cursor":1,"kind":"system","literal":true,"text":"NEW","spawn_round":2}"""
                p.send("""{"event":"action",$identity,$fields,"terminal":true,"status":"completed","message":$hit}""")
                assertEquals(stream, p.ack("unsubscribe", "message"))
                if (task.isDone) task.awaitSuccess()
                val next = p.request("command")
                assertEquals("after", next["text"])
                val late = """"request_id":"${next["request_id"]}","action":"command","spawn_round":1"""
                p.send("""{"event":"action",$identity,$late,"terminal":true,"status":"completed"}""")
                p.sync()
                assertFalse(task.isDone)
                p.action(next["request_id"], "command", "accepted")
                p.action(next["request_id"], "command", "completed")
                task.awaitSuccess()
                assertFailsWith<IllegalStateException> { p.client.command("b", "old", WAIT, owner = original) }
                p.sync()
                assertEquals(McbotResources(1, 0, 0), p.client.resourceCounts())
            }
        }
    }

    @Test
    @DisplayName("移动和位置查询没有订阅时也被旧世界撤销，迟到回执不能完成新请求")
    fun cancelsUnsubscribedActions() = McbotPeer().use { p ->
        val old = p.begin()
        val moving = p.start { moveTo("b", 2.0, 70.0, 3.0, 0.5, WAIT, owner = old) }
        val move = p.request("move_to")["request_id"]
        p.action(move, "move_to", "accepted")
        val poll = p.start { waitStateAt("b", 2.0, 70.0, 3.0, 0.5, WAIT, owner = old) }
        val prior = p.request("state")["request_id"]
        p.change(2)
        assertEquals(move, p.request("cancel")["target_request_id"])
        for (call in listOf(moving, poll)) {
            val error = assertFailsWith<ExecutionException> { call.awaitSuccess() }
            assertTrue("轮次" in error.cause?.message.orEmpty())
        }
        val current = p.client.session("b")
        val check = p.start { waitStateAt("b", 2.0, 70.0, 3.0, 0.5, WAIT, owner = current) }
        val key = p.request("state")["request_id"]
        p.action(move, "move_to", "completed")
        p.state(prior, 1, true)
        p.sync()
        assertFalse(check.isDone)
        assertNull(current.lastAction)
        p.state(key, 2, true)
        check.awaitSuccess()
        assertEquals(McbotResources(1, 0, 0), p.client.resourceCounts())
    }

    @Test
    @DisplayName("同一个实体编号和方块坐标不能复用旧频道或旧订阅，连续换轮不积累监听")
    fun expiresTargetsAndTelemetry() = McbotPeer().use { p ->
        var session = p.begin()
        repeat(4) { index ->
            val round = index + 1
            lateinit var payload: McbotPayloads
            lateinit var blocks: McbotTelemetry
            val attach = p.start {
                payload = subscribePayload("b", "demo:target", WAIT, session)
                blocks = subscribeTelemetry("b", "block_change", WAIT, session)
            }
            val channel = p.ack("subscribe", "payload")
            val block = p.ack("subscribe", "block_change")
            attach.awaitSuccess()
            val frame = """"category":"payload","channel":"demo:target","data_base64":"AQAAAAAq""""
            p.send("""{"event":"payload",$identity,$frame,"subscription_id":"$channel","spawn_round":$round}""")
            val change = """"category":"block_change","block":{"x":1,"y":70,"z":3,"state_id":1}"""
            p.send("""{"event":"telemetry",$identity,$change,"subscription_id":"$block"}""")
            p.change(round + 1)
            assertEquals(setOf(channel, block), List(2) { p.request("unsubscribe")["subscription_id"] }.toSet())
            p.sync()
            assertFailsWith<IllegalStateException> { payload.awaitTarget(100, byteArrayOf(1, 0)) }
            assertFailsWith<IllegalStateException> { blocks.await(100) }
            session = p.client.session("b")
            assertFailsWith<IllegalStateException> { p.client.interactEntity(session, payload, 42, WAIT) }
            p.send("""{"event":"telemetry",$identity,$change,"subscription_id":"$block"}""")
            p.sync()
            assertEquals(McbotResources(1, 0, 0), p.client.resourceCounts())
        }
    }

    private fun McbotPeer.window(key: Any?, number: Int, count: Int) {
        val item = """{"slot":0,"item":{"status":"item","count":$count,"item_id":1}}"""
        val fields = """"kind":"snapshot","window_id":$number,"active_window_id":1,"revision":1,"complete":true"""
        send("""{"event":"inventory",$identity,"request_id":"$key","inventory":{$fields,"slots":[$item],"cursor":{"status":"empty"}}}""")
    }

    @Test
    @DisplayName("重生后容器复用窗口号和修订号，迟到的旧查询不能完成本轮背包验证")
    fun reusedWindowRequiresNewRequest() = McbotPeer().use { p ->
        val old = p.begin()
        val expected = McbotInventory().apply {
            openWindow()
            slot(0, 3)
        }
        val call = p.start { inventory(old, expected, false, WAIT) }
        val sid = p.ack("subscribe", "inventory")
        p.window(p.request("inventory")["request_id"], 0, 1)
        val prior = p.request("inventory")
        assertEquals(1L, prior["window_id"])
        p.change(2)
        assertEquals(sid, p.request("unsubscribe")["subscription_id"])
        assertFailsWith<ExecutionException> { call.awaitSuccess() }
        val fresh = p.start { inventory(session("b"), expected, false, WAIT) }
        val next = p.ack("subscribe", "inventory")
        assertFalse(next == sid)
        p.window(p.request("inventory")["request_id"], 0, 1)
        val current = p.request("inventory")
        p.window(prior["request_id"], 1, 3)
        p.sync()
        assertFalse(fresh.isDone)
        p.window(current["request_id"], 1, 3)
        p.ack("unsubscribe", "inventory")
        fresh.awaitSuccess()
        assertEquals(McbotResources(1, 0, 0), p.client.resourceCounts())
    }

    @Test
    @DisplayName("等待权威快照时取消不得重新开放动作或重发重生请求")
    fun cancellingSnapshotKeepsWorldClosed() = McbotPeer().use { p ->
        val old = p.begin()
        val job = p.start { respawn(old, "READY", WAIT) }
        val trigger = p.request("respawn")["request_id"]
        p.action(trigger, "respawn", "accepted")
        p.action(trigger, "respawn", "completed")
        p.change(2)
        p.connection(required = commands, body = caps(McbotPeer.CONNECTION))
        val key = p.request("state")["request_id"]
        assertTrue(job.cancel(true))
        p.state(key, 2, true)
        p.sync()
        assertFailsWith<IllegalStateException> { p.client.session("b") }
        assertFailsWith<IllegalStateException> { p.client.command("b", "early", WAIT) }
        p.client.close()
        assertEquals(McbotResources(0, 0, 0), p.client.resourceCounts())
    }

    @Test
    @DisplayName("目标前缀过滤复用同一编号的旧轮次，长度和前缀均须精确匹配")
    fun rejectsStaleEntityNotice() {
        val stream = McbotPayloads("b", 1, 2, "current", "demo:entity")
        fun notice(epoch: Byte, id: Int) {
            val data = java.nio.ByteBuffer.allocate(5).put(epoch).putInt(id).array()
            stream.receive(
                mapOf(
                    "event" to "payload",
                    "id" to "b",
                    "generation" to 1L,
                    "category" to "payload",
                    "channel" to "demo:entity",
                    "subscription_id" to "current",
                    "data_base64" to java.util.Base64.getEncoder().encodeToString(data),
                ),
            )
        }
        notice(1, 42)
        assertFailsWith<java.util.concurrent.TimeoutException> { stream.awaitTarget(30, byteArrayOf(2)) }
        notice(2, 42)
        assertEquals(42, stream.awaitTarget(500, byteArrayOf(2)))
    }

    @Test
    @DisplayName("拒绝无效的实体目标前缀和缺失的重生就绪条件")
    fun validatesWorldSteps() {
        val spec = McbotSpec()
        assertFailsWith<IllegalArgumentException> { spec.respawn("") }
        assertFailsWith<IllegalArgumentException> { spec.interactEntityFromPayload("demo:target", byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { spec.waitBlockChange(0, 0, 0, -1) }
        spec.waitInventory {
            openWindow()
            slot(50, 7)
        }
        assertFailsWith<IllegalArgumentException> {
            spec.waitInventory {
                openWindow()
                selectedSlot(1)
            }
        }
        spec.respawn("TEST")
        assertEquals(setOf("state", "respawn", "wait_message", "inventory"), requiredMcbotActions(spec.actions))
    }
}
