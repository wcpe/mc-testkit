package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.CAPABILITIES
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.WAIT
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Timeout(20)
class McbotMessagesTest {
    @Test
    @DisplayName("按场景预检消息扩展，旧进程缺少任一能力都在登录前拒绝")
    fun requiresMessageCapabilitiesOnlyWhenUsed() = McbotPeer().use { peer ->
        peer.negotiate()
        for (key in listOf("message_history", "categories", "wait_message", "unsubscribed")) {
            val join = peer.start { spawn("b", "DemoBot", "example.com:25565", 763, WAIT, messages = true) }
            peer.capabilities(CAPABILITIES.replace(key, "other"), messages = true)
            assertIs<IllegalStateException>(join.failure())
        }
        peer.spawn()
        Unit
    }

    @Test
    @DisplayName("按订阅和连接代次分流，早到消息通过历史命中，实时帧与退出回执独立")
    fun distinguishesHistoryAndLiveFeed() = McbotPeer().use { peer ->
        val stream = peer.open()
        val first = peer.start { assertEquals(2L, waitMessage(stream, McbotMatch("E2E_READY:demo"), 0L, WAIT)) }
        val request = peer.request("wait_message")
        assertEquals("system", request["message_kind"])
        assertEquals(true, request["literal_only"])
        assertEquals("E2E_READY:demo", request["text"])
        assertEquals(1L, request["generation"])
        assertEquals(1L, request["spawn_round"])
        assertEquals(0L, request["after_cursor"])
        val key = request["request_id"]
        peer.action(key, "wait_message", "accepted")
        peer.complete(key, 2L, "E2E_READY:demo")
        first.awaitSuccess()

        val next = peer.start { assertEquals(4L, waitMessage(stream, McbotMatch("完成", contains = true), 2L, WAIT)) }
        val second = peer.request("wait_message")
        assertEquals(2L, second["after_cursor"])
        assertEquals("完成", second["contains"])
        assertFalse("text" in second)
        val token = second["request_id"]
        peer.action(token, "wait_message", "accepted")
        val feed = """{"event":"message","id":"b","generation":1,"subscription_id":"${stream.subscription}","category":"message","message":{"cursor":4,"spawn_round":1,"kind":"system","text":"已完成","literal":true}}"""
        peer.send(feed.replace("\"b\"", "\"other\"").replace(":4", ":9"))
        peer.send(feed.replace("generation\":1", "generation\":7").replace(":4", ":9"))
        peer.send(feed.replace("spawn_round\":1", "spawn_round\":2").replace(":4", ":9"))
        peer.send(feed.replace(stream.subscription, "other").replace(":4", ":9"))
        peer.send(feed)
        peer.send(feed)
        peer.complete(token, 4L, "已完成", id = "other")
        peer.complete(token, 4L, "已完成", generation = 7)
        assertFalse(next.isDone)
        peer.complete(token, 4L, "已完成")
        next.awaitSuccess()
        val stop = peer.start { unsubscribeMessages(stream, WAIT) }
        val off = peer.request("unsubscribe")
        assertEquals(stream.subscription, off["subscription_id"])
        assertFalse("category" in off)
        peer.send("""{"event":"unsubscribed","id":"b","generation":1,"subscription_id":"${stream.subscription}","category":"message","request_id":"${off["request_id"]}","dropped":3}""")
        stop.awaitSuccess()
        assertEquals(1L, stream.delivered)
        assertEquals(3L, stream.dropped)
        val inbox = checkNotNull(stream.inbox)
        val message = checkNotNull(inbox.poll())
        assertEquals("已完成", message.text)
        assertEquals(4L, message.cursor)
        assertTrue(message.literal)
        assertEquals("system", message.kind)
        assertEquals(null, inbox.poll())
        assertFailsWith<IllegalStateException> { peer.client.waitMessage(stream, McbotMatch("完成"), 4L, WAIT) }
        Unit
    }

    @Test
    @DisplayName("拒绝陈旧游标、假就绪和跨轮回执，诊断不泄露正文")
    fun rejectsMismatchedCompletion() {
        val match = McbotMatch("E2E_READY:demo")
        val msg = mapOf("cursor" to 2L, "spawn_round" to 1L, "literal" to true, "text" to "E2E_READY:demo", "kind" to "system")
        for (invalid in listOf(
            "cursor" to 1L,
            "spawn_round" to 2L,
            "literal" to false,
            "text" to "E2E_READY:demo-private",
            "text_omitted" to true,
            "kind" to "action_bar",
        )) {
            val failure = assertFailsWith<IllegalStateException> { match.matchedCursor(mapOf("message" to msg + invalid), 1L, 1L) }
            assertFalse(failure.stackTraceToString().contains("E2E_READY"))
        }
    }

    @Test
    @DisplayName("并发等待可分别取消，携带本代请求号，迟到终态不影响同名等待")
    fun cancelsOnlySelectedWaiter() = McbotPeer().use { peer ->
        val stream = peer.open()
        val match = McbotMatch("完成")
        val first = peer.start { waitMessage(stream, match, 0, WAIT) }
        val key = peer.accept()
        val second = peer.start { assertEquals(4L, waitMessage(stream, match, 0, WAIT)) }
        val other = peer.accept()
        first.cancel(true)
        val cancel = peer.request("cancel")
        assertEquals(key, cancel["target_request_id"])
        assertEquals(1L, cancel["generation"])
        peer.complete(key, 3L, "完成")
        peer.complete(other, 4L, "完成")
        second.awaitSuccess()
    }

    @Test
    @DisplayName("超时、历史淘汰、等待上限和取消保留独立错误码，断线重连不复用旧订阅")
    fun recognizesTerminalAndDisconnectErrors() = McbotPeer().use { peer ->
        val stream = peer.open()
        val match = McbotMatch("完成")
        for ((status, code) in listOf(
            "timeout" to "ACTION_TIMEOUT",
            "failed" to "MESSAGE_CURSOR_EXPIRED",
            "failed" to "MESSAGE_CURSOR_INVALID",
            "failed" to "MESSAGE_WAIT_LIMIT",
            "cancelled" to "ACTION_CANCELLED",
        )) {
            val task = peer.start { waitMessage(stream, match, 0, WAIT) }
            val key = peer.accept()
            peer.send("""{"event":"action","id":"b","generation":1,"request_id":"$key","action":"wait_message","status":"$status","terminal":true,"error_code":"$code","error":"private"}""")
            val error = task.failure()
            assertTrue(code in error.message.orEmpty())
            assertFalse("private" in error.stackTraceToString())
        }
        val timed = peer.start { waitMessage(stream, match, 0, 300L) }
        val key = peer.accept()
        assertIs<TimeoutException>(timed.failure())
        assertEquals(key, peer.request("cancel")["target_request_id"])
        val pending = peer.start { waitMessage(stream, match, 0, WAIT) }
        peer.accept()
        peer.send("""{"event":"disconnected","id":"b","generation":1,"error_code":"CONNECT_ENDED"}""")
        assertTrue("disconnected" in pending.failure().message.orEmpty())
        peer.spawn(2, messages = true)
        assertFailsWith<IllegalStateException> { peer.client.waitMessage(stream, match, 0, WAIT) }
        Unit
    }

    @Test
    @DisplayName("位置校正不重启步骤，重生中止上一轮等待并向进程取消")
    fun respawnInvalidatesOldRound() = McbotPeer().use { peer ->
        val stream = peer.open()
        val waiting = peer.start { waitMessage(stream, McbotMatch("完成"), 0, WAIT) }
        val key = peer.accept()
        peer.send("""{"event":"telemetry","category":"position_correction","id":"b","generation":1}""")
        peer.send("""{"event":"respawned","id":"b","generation":1,"spawn_round":2,"game_protocol":763}""")
        assertTrue("轮次" in waiting.failure().message.orEmpty())
        assertEquals(key, peer.request("cancel")["target_request_id"])
        assertFailsWith<IllegalStateException> { peer.client.messageCursor(stream, WAIT) }
        assertFailsWith<IllegalStateException> { peer.client.switchItem("b", 6, WAIT, stream) }
        Unit
    }

    @Test
    @DisplayName("暂停读取实时收件箱时控制请求仍能完成，超出容量单独计数")
    fun boundsUnreadMessages() = McbotPeer().use { peer ->
        val stream = peer.open()
        val call = peer.start { assertEquals(11L, messageCursor(stream, WAIT)) }
        val query = peer.request("capabilities")
        assertEquals("b", query["id"])
        assertFalse("generation" in query)
        for (cursor in 1..11) {
            peer.send("""{"event":"message","id":"b","generation":1,"subscription_id":"${stream.subscription}","category":"message","message":{"cursor":$cursor,"spawn_round":1,"kind":"chat","literal":true,"text":"示例"}}""")
        }
        peer.send("""{"event":"capabilities","ipc_version":1,"request_id":"${query["request_id"]}","id":"b","generation":1,"capabilities":{"scope":"connection","connection_state":"connected","message_history":{"cursor":11}}}""")
        call.awaitSuccess()
        val inbox = checkNotNull(stream.inbox)
        assertEquals(3L, inbox.overflow)
        assertEquals(0L, stream.dropped)
        assertEquals((1L..8L).toList(), generateSequence(inbox::poll).map { it.cursor }.toList())
    }

    @Test
    @DisplayName("同进程两名角色订阅同一文本，交错的推送、等待和断开互不串线")
    fun isolatesConcurrentBots() = McbotPeer().use { peer ->
        val b = peer.open()
        val spawn = peer.start { spawn("a", "DemoAlpha", "example.com:25565", 763, WAIT, messages = true) }
        peer.capabilities(messages = true)
        val key = peer.request("spawn")["request_id"]
        peer.send("""{"event":"connected","request_id":"$key","id":"a","generation":1,"game_protocol":763}""")
        peer.send("""{"event":"spawned","id":"a","generation":1,"spawn_round":1,"game_protocol":763}""")
        peer.connection(id = "a", required = McbotPeer.actions(true))
        spawn.awaitSuccess()
        val a = peer.subscribe("a")
        val match = McbotMatch("通知")
        val taskA = peer.start { waitMessage(a, match, 0L, WAIT) }
        val requestA = peer.request("wait_message")["request_id"]
        peer.send("""{"event":"action","id":"a","generation":1,"request_id":"$requestA","action":"wait_message","status":"accepted"}""")
        val taskB = peer.start { assertEquals(2L, waitMessage(b, match, 0L, WAIT)) }
        val requestB = peer.accept()
        peer.send("""{"event":"message","id":"a","generation":1,"subscription_id":"${a.subscription}","category":"message","message":{"cursor":1,"spawn_round":1,"kind":"system","literal":true,"text":"通知"}}""")
        peer.complete(requestB, 1L, "通知", id = "a")
        peer.send("""{"event":"disconnected","id":"a","generation":1}""")
        assertTrue("disconnected" in taskA.failure().message.orEmpty())
        peer.complete(requestB, 2L, "通知")
        taskB.awaitSuccess()
        assertEquals(1L, a.delivered)
        assertEquals(0L, b.delivered)
    }

    private fun McbotPeer.open(): McbotMessages {
        negotiate()
        spawn(messages = true)
        return subscribe("b")
    }

    private fun McbotPeer.subscribe(id: String): McbotMessages {
        lateinit var stream: McbotMessages
        val call = start { stream = subscribeMessages(id, WAIT, capture = true) }
        val sub = request("subscribe")
        assertEquals("message", sub["category"])
        assertEquals(1L, sub["generation"])
        assertFalse("include_component" in sub)
        send("""{"event":"subscribed","id":"$id","generation":1,"request_id":"${sub["request_id"]}","category":"message","subscription_id":"${sub["subscription_id"]}"}""")
        call.awaitSuccess()
        return stream
    }

    private fun McbotPeer.accept(): String {
        val key = request("wait_message")["request_id"] as String
        action(key, "wait_message", "accepted")
        return key
    }

    private fun McbotPeer.complete(key: Any?, cursor: Long, text: String, id: String = "b", generation: Long = 1) {
        send("""{"event":"action","id":"$id","generation":$generation,"request_id":"$key","action":"wait_message","status":"completed","terminal":true,"message":{"cursor":$cursor,"spawn_round":1,"kind":"system","text":"$text","literal":true}}""")
    }

    private fun FutureTask<Unit>.failure(): Throwable =
        checkNotNull(assertFailsWith<ExecutionException> { get(3, TimeUnit.SECONDS) }.cause)
}
