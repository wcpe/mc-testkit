package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.testkit.dsl.McbotInventory
import top.wcpe.mc.testkit.dsl.McbotSpec
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class McbotInventoryTest {
    private fun snapshot(status: String, revision: Long = 4L): InventorySnapshot {
        val item = if (status == "item") {
            mapOf("status" to "item", "item_id" to 0L, "count" to 7L)
        } else {
            mapOf("status" to status)
        }
        return mapOf(
            "inventory" to mapOf(
                "kind" to "snapshot",
                "revision" to revision,
                "complete" to true,
                "window_id" to 0L,
                "selected_slot" to 0L,
                "cursor" to mapOf("status" to "empty"),
                "slots" to listOf(mapOf("slot" to 36L, "item" to item)),
            ),
        ).inventorySnapshot()
    }

    @Test
    @DisplayName("未知槽不能满足空槽，快照中的光标和选中槽须同时匹配")
    fun distinguishesUnknownAndEmpty() {
        val empty = McbotInventory().apply { slot(36, 0) }
        assertFalse(snapshot("unknown").matches(empty))
        assertFalse(snapshot("unknown_item").matches(empty))
        assertTrue(snapshot("empty").matches(empty))
        val expected = McbotInventory().apply {
            synced()
            selectedSlot(0)
            slot(36, 7, 0)
            cursor(0)
        }
        assertTrue(snapshot("item").matches(expected))
        assertFalse(snapshot("empty").matches(expected))
        assertFalse(snapshot("item").matches(McbotInventory().apply { slot(37, 7) }))
        assertFailsWith<IllegalArgumentException> { McbotSpec().waitInventory { slot(46, 1) } }
        assertFailsWith<IllegalArgumentException> { McbotSpec().checkInventory { selectedSlot(-1) } }
        assertFailsWith<IllegalArgumentException> { McbotSpec().waitInventory { cursor(-1) } }
        assertFailsWith<IllegalArgumentException> { McbotSpec().waitInventory {} }
    }

    @Test
    @DisplayName("旧代或错角色不能推进修订，重置后拒绝旧快照")
    fun invalidatesOldRevisions() {
        val stream = McbotInventoryStream("p", 2L, 3L, "watch")
        val event = mapOf(
            "category" to "inventory",
            "generation" to 2L,
            "id" to "p",
            "subscription_id" to "watch",
            "inventory" to mapOf("revision" to 9L, "kind" to "slot"),
        )
        stream.receive(event + ("generation" to 1L))
        stream.receive(event + ("id" to "other"))
        stream.receive(event + ("subscription_id" to "other"))
        stream.receive(event + ("spawn_round" to 2L))
        assertTrue(stream.current(snapshot("item")))
        stream.receive(event)
        assertFalse(stream.current(snapshot("item")))
        assertTrue(stream.current(snapshot("empty", 10L)))
        stream.receive(event + ("inventory" to mapOf("revision" to 11L, "kind" to "reset")))
        assertFailsWith<IllegalStateException> { stream.current(snapshot("item", 12L)) }
    }

    @Test
    @DisplayName("背包等待剩余时间不足一毫秒且没有变更时直接退订")
    fun exhaustedBudgetDoesNotRequestAnotherSnapshot() {
        val stream = McbotInventoryStream("b", 1, 1, "inventory")
        assertFalse(stream.awaitChange(500_000L))
    }

    @Test
    @DisplayName("增量与丢失推送均能触发重读，旧代回复不推进，超时或重生终止等待")
    fun routesSubscriptionAndQuery() {
        for (mode in listOf("items", "fallback", "timeout", "respawn", "disconnect", "cancel")) {
            McbotPeer().use { peer ->
                peer.negotiate()
                fun caps(body: String) = body
                    .replace("\"categories\":[\"message\"]", "\"categories\":[\"message\",\"inventory\"]")
                    .replace("\"events\":[\"login\"", "\"events\":[\"inventory\",\"login\"")
                val join = peer.start { spawn("b", "Test", "example.invalid:25565", 763, McbotPeer.WAIT, required = setOf("inventory")) }
                peer.capabilities(caps(McbotPeer.CAPABILITIES), required = emptyList())
                val key = peer.request("spawn")["request_id"]
                peer.send("""{"event":"connected","id":"b","generation":1,"game_protocol":763,"request_id":"$key"}""")
                peer.send("""{"event":"spawned","id":"b","generation":1,"game_protocol":763,"spawn_round":1}""")
                peer.connection(required = emptyList(), body = caps(McbotPeer.CONNECTION))
                join.get(3, TimeUnit.SECONDS)
                val call = peer.start {
                    val expect = McbotInventory().apply { slot(36, 7) }
                    val result = inventory(session("b"), expect, true, if (mode == "timeout") 350L else 10_000L)
                    assertEquals(4L, result.revision)
                }
                val sub = peer.request("subscribe")
                val sid = sub["subscription_id"]
                val stream = """"id":"b","category":"inventory","generation":1,"subscription_id":"$sid""""
                peer.send("""{"event":"subscribed",$stream,"request_id":"${sub["request_id"]}"}""")
                fun reply(id: Any?, gen: Int, value: String, rev: Int) {
                    val item = """{"slot":36,"item":$value}"""
                    val prefix = """{"event":"inventory","id":"b","generation":$gen,"request_id":"$id","inventory":"""
                    val fields = """"revision":$rev,"kind":"snapshot","window_id":0,"complete":true,"cursor":{"status":"empty"}"""
                    peer.send(prefix + """{$fields,"slots":[$item]}}""")
                }
                val query = peer.request("inventory")
                assertEquals(1L, query["generation"])
                val item = """{"status":"item","item_id":5,"count":7}"""
                reply(query["request_id"], 2, item, 1)
                reply(query["request_id"], 1, """{"status":"empty"}""", 2)
                when (mode) {
                    "items" -> {
                        peer.send("""{"event":"inventory",$stream,"inventory":{"kind":"items","revision":4}}""")
                        reply(peer.request("inventory")["request_id"], 1, item, 4)
                    }
                    // 不发增量，等补查请求后再给出满足条件的快照。
                    "fallback" -> reply(peer.request("inventory")["request_id"], 1, item, 4)
                    "respawn" -> peer.send("""{"event":"respawned","id":"b","generation":1,"game_protocol":763,"spawn_round":2}""")
                    "disconnect" -> peer.send("""{"event":"disconnected","id":"b","generation":1}""")
                    "cancel" -> call.cancel(true)
                }
                if (mode != "disconnect") {
                    val off = peer.request("unsubscribe")
                    assertEquals(sid, off["subscription_id"])
                    peer.send("""{"event":"unsubscribed",$stream,"request_id":"${off["request_id"]}"}""")
                }
                when (mode) {
                    "items", "fallback" -> call.get(3, TimeUnit.SECONDS)
                    "cancel" -> assertTrue(call.isCancelled)
                    else -> {
                        val cause = assertFailsWith<ExecutionException> { call.get(3, TimeUnit.SECONDS) }.cause
                        if (mode == "timeout") assertTrue(cause is TimeoutException) else assertTrue(cause is IllegalStateException)
                    }
                }
            }
        }
    }
}
