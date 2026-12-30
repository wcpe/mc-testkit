package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.CAPABILITIES
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.READY
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.WAIT
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Timeout(15)
class McbotClientTest {
    @Test
    @DisplayName("按协议握手和出生后并发切槽、发命令，交错回执按请求和代次分别完成")
    fun routesInterleavedActions() = McbotPeer().use { peer ->
        peer.negotiate()
        peer.spawn()
        val change = peer.start { switchItem("b", 0, WAIT) }
        val slot = peer.request("switch_item")
        assertEquals(0L, slot["slot"])
        assertEquals("b", slot["id"])
        assertTrue(slot["timeout_ms"] as Long in 1..WAIT)
        assertFalse("generation" in slot)
        val text = """/say "测试" \ 示例"""
        val command = peer.start { command("b", text, WAIT) }
        val chat = peer.request("command")
        assertEquals(text, chat["text"])
        val first = slot["request_id"]
        val second = chat["request_id"]
        assertNotEquals(first, second)
        peer.action(first, "switch_item", "accepted")
        peer.action(second, "command", "accepted")
        peer.action(first, "switch_item", "failed", generation = 2)
        peer.action(first, "command", "failed")
        peer.action("unrelated", "switch_item", "failed")
        peer.action(second, "command", "completed")
        command.awaitSuccess()
        peer.action(first, "switch_item", "completed")
        change.awaitSuccess()
    }

    @Test
    @DisplayName("chat、look 和 move_to 使用正确字段并按动作回执完成")
    fun dispatchesBasicPlayerActions() = McbotPeer().use { peer ->
        peer.negotiate()
        peer.spawn(required = listOf("chat", "look", "move_to"))

        val chat = peer.start { peer.client.chat("b", "你好 世界", WAIT) }
        val chatFrame = peer.request("chat")
        assertEquals("你好 世界", chatFrame["message"])
        peer.action(chatFrame["request_id"], "chat", "accepted")
        peer.action(chatFrame["request_id"], "chat", "completed")
        chat.awaitSuccess()

        val look = peer.start { peer.client.look("b", 90.0, -15.0, WAIT) }
        val lookFrame = peer.request("look")
        assertEquals(90.0, lookFrame["yaw"])
        assertEquals(-15.0, lookFrame["pitch"])
        peer.action(lookFrame["request_id"], "look", "accepted")
        peer.action(lookFrame["request_id"], "look", "completed")
        look.awaitSuccess()

        val move = peer.start { peer.client.moveTo("b", 1.5, 64.0, -2.5, 0.8, WAIT) }
        val moveFrame = peer.request("move_to")
        assertEquals(1.5, moveFrame["x"])
        assertEquals(64.0, moveFrame["y"])
        assertEquals(-2.5, moveFrame["z"])
        assertEquals(0.8, moveFrame["radius"])
        peer.action(moveFrame["request_id"], "move_to", "accepted")
        peer.action(moveFrame["request_id"], "move_to", "completed")
        move.awaitSuccess()
    }

    @Test
    @DisplayName("登录、连接、旧代次出生和重生均不能代替本次首次出生")
    fun waitsForFirstSpawnOfCurrentGeneration() = McbotPeer().use { peer ->
        peer.negotiate()
        val (call, key) = peer.join(3)
        peer.send("""{"event":"spawned","id":"b","generation":2,"game_protocol":763,"spawn_round":1}""")
        peer.send("""{"event":"respawned","id":"b","generation":3,"game_protocol":763,"spawn_round":2}""")
        peer.send("""{"event":"disconnected","request_id":"$key","id":"b","generation":3,"terminal":true,"error_code":"CONNECT_ENDED"}""")
        assertTrue(call.failure().message.orEmpty().contains("CONNECT_ENDED"))
        peer.spawn(5)
        val action = peer.start { switchItem("b", 3, WAIT) }
        val request = peer.request("switch_item")["request_id"]
        peer.send("""{"event":"disconnected","request_id":"$key","id":"b","generation":3,"terminal":true}""")
        peer.action(request, "switch_item", "accepted", 5)
        peer.action(request, "switch_item", "completed", 5)
        action.awaitSuccess()
    }

    @Test
    @DisplayName("动作受理后仍须检查唯一终态，取消、超时、失败均不能算成功")
    fun rejectsFailedTerminals() = McbotPeer().use { peer ->
        peer.negotiate()
        peer.spawn()
        for (status in listOf("cancelled", "timeout", "failed")) {
            val call = peer.start { switchItem("b", 2, WAIT) }
            val request = peer.request("switch_item")["request_id"]
            peer.action(request, "switch_item", "accepted")
            peer.action(request, "switch_item", status)
            assertTrue(call.failure().message.orEmpty().contains(status))
        }
    }

    @Test
    @DisplayName("应用版本缺失、传输或控制协议不匹配时拒绝启动")
    fun rejectsWrongReady() {
        for (frame in listOf(READY.replace("v0.35.0", ""), READY.replace("stdio-json", "other"), READY.replace("[1]", "[2]"))) {
            McbotPeer().use { peer ->
                peer.send(frame)
                assertFailsWith<IllegalStateException> { peer.client.negotiate(WAIT) }
            }
        }
    }

    @Test
    @DisplayName("协商前核对程序版本，探活只接受本次请求的回执")
    fun bindsVersionAndPingToThisProcess() {
        McbotPeer().use { peer ->
            peer.send(READY)
            assertFailsWith<IllegalStateException> { peer.client.negotiate(WAIT, "v0.34.0") }
        }
        McbotPeer().use { peer ->
            peer.negotiate()
            val ping = peer.start { ping(WAIT) }
            val request = peer.request("ping")
            peer.send("""{"event":"pong","request_id":"unrelated"}""")
            peer.send("""{"event":"pong","request_id":"${request["request_id"]}"}""")
            ping.awaitSuccess()
        }
    }

    @Test
    @DisplayName("应用版本取自首帧，协商和能力清单必须与首帧一致")
    fun tracksReportedVersion() {
        McbotPeer("v0.35.1").use { peer ->
            peer.negotiate()
            peer.spawn()
        }
        McbotPeer().use { peer ->
            peer.send(READY)
            val call = peer.start { negotiate(WAIT) }
            val key = peer.request("negotiate")["request_id"]
            val fields = McbotPeer.VERSION.replace("v0.35.0", "v0.35.1")
            peer.send("""{"event":"negotiated","request_id":"$key","ipc_version":1,$fields}""")
            call.failure()
        }
    }

    @Test
    @DisplayName("离线预检拒绝缺失出生事件、动作、异步支持或游戏协议不匹配")
    fun requiresCapabilities() = McbotPeer().use { peer ->
        peer.negotiate()
        for (bad in listOf(
            CAPABILITIES.replace("spawned", "other"),
            CAPABILITIES.replace("command", "other"),
            CAPABILITIES.replace("v0.35.0", "v0.35.1"),
            CAPABILITIES.replace("supports_async\":true", "supports_async\":false"),
            CAPABILITIES.replace("763", "767"),
        )) {
            val call = peer.start { spawn("b", "DemoBot", "example.com:25565", 763, WAIT) }
            peer.capabilities(bad)
            call.failure()
        }
    }

    @Test
    @DisplayName("无代次的连接失败和准入错误保留错误码，原始诊断不进入异常")
    fun reportsOnlyStableErrors() = McbotPeer().use { peer ->
        peer.negotiate()
        val join = peer.start { spawn("b", "DemoBot", "example.com:25565", 763, WAIT) }
        peer.capabilities()
        val spawn = peer.request("spawn")["request_id"]
        peer.send("""{"event":"connect_failed","id":"b","request_id":"$spawn","error_code":"INVALID_CONFIG","error":"sentinel"}""")
        val failure = join.failure()
        assertTrue("INVALID_CONFIG" in failure.message.orEmpty())
        assertFalse("sentinel" in failure.stackTraceToString())
        peer.spawn()
        val call = peer.start { command("b", "/say sentinel", WAIT) }
        val key = peer.request("command")["request_id"]
        peer.send("""{"event":"action_error","request_id":"$key","error_code":"ACTION_NOT_READY","error":"sentinel"}""")
        val error = call.failure()
        assertTrue("ACTION_NOT_READY" in error.message.orEmpty())
        assertFalse("sentinel" in error.stackTraceToString())
    }

    @Test
    @DisplayName("仅交付前明确可重试的连接失败提供重试信号，主控可用同一标识重新发起连接")
    fun exposesTemporaryFailures() = McbotPeer().use { peer ->
        peer.negotiate()
        for ((code, retryable) in listOf("CONNECT_FAILED" to true, "CONNECT_TIMEOUT" to true, "DUPLICATE_ID" to false, "CONNECT_FAILED" to false)) {
            val join = peer.start { spawn("b", "DemoBot", "example.com:25565", 763, WAIT) }
            peer.capabilities()
            val key = peer.request("spawn")["request_id"]
            val flag = retryable || code == "DUPLICATE_ID"
            peer.send("""{"event":"connect_failed","request_id":"$key","id":"b","error_code":"$code","retryable":$flag,"terminal":true}""")
            val failure = assertIs<McbotConnectException>(join.failure())
            assertEquals(code, failure.errorCode)
            assertEquals(retryable, failure.retryable)
        }
        val (join, key) = peer.join(7)
        peer.send("""{"event":"disconnected","id":"b","generation":7,"request_id":"$key","error_code":"CONNECT_ENDED","terminal":true}""")
        assertFalse(join.failure() is McbotConnectException)
        peer.spawn(8)
        Unit
    }

    @Test
    @DisplayName("本地超时和调用方中断都使用新请求取消目标动作，迟到终态不影响下次请求")
    fun cancelsOutstandingActions() = McbotPeer().use { peer ->
        peer.negotiate()
        peer.spawn()
        for (interrupt in listOf(false, true)) {
            val call = peer.start { switchItem("b", 1, if (interrupt) WAIT else 400) }
            val key = peer.request("switch_item")["request_id"]
            peer.action(key, "switch_item", "accepted")
            if (interrupt) {
                assertTrue(call.cancel(true))
            } else {
                assertIs<TimeoutException>(assertFailsWith<ExecutionException> { call.get() }.cause)
            }
            val cancel = peer.request("cancel")
            assertEquals(key, cancel["target_request_id"])
            assertNotEquals(key, cancel["request_id"])
            peer.action(key, "switch_item", "completed")
        }
        val call = peer.start { switchItem("b", 2, WAIT) }
        val key = peer.request("switch_item")["request_id"]
        peer.action(key, "switch_item", "accepted")
        peer.action(key, "switch_item", "completed")
        call.awaitSuccess()
    }

    @Test
    @DisplayName("退出按请求确认并持续排空管道，重复关闭安全")
    fun drainsThroughQuit() = McbotPeer().use { peer ->
        peer.negotiate()
        val call = peer.start { quit(WAIT) }
        val key = peer.request("quit")["request_id"]
        peer.send("""{"event":"exiting","request_id":"$key","reason":"quit"}""")
        call.awaitSuccess()
        peer.events.write(ByteArray(64 * 1024))
        peer.events.close()
        peer.client.close()
        peer.client.close()
        assertFailsWith<IllegalStateException> { peer.client.negotiate(WAIT) }
        Unit
    }

    @Test
    @DisplayName("致命帧、管道结束和主动关闭都唤醒等待中的动作")
    fun abortsWaiters() {
        for (reason in listOf("fatal", "eof", "close")) {
            McbotPeer().use { peer ->
                peer.negotiate()
                peer.spawn()
                val call = peer.start { command("b", "/list", WAIT) }
                peer.request("command")
                when (reason) {
                    "fatal" -> peer.send("""{"event":"action_error","fatal":true,"error_code":"input_error"}""")
                    "eof" -> peer.events.close()
                    "close" -> peer.client.close()
                }
                call.failure()
            }
        }
    }

    @Test
    @DisplayName("标准输入写入被阻塞时调用仍按时超时，关闭可唤醒写线程")
    fun boundsBlockedWrites() = McbotPeer().use { peer ->
        peer.negotiate()
        peer.spawn()
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        peer.beforeFlush = {
            writing.countDown()
            release.await()
        }
        try {
            val call = peer.start { command("b", "/list", 500) }
            assertTrue(writing.await(2, TimeUnit.SECONDS))
            assertIs<TimeoutException>(assertFailsWith<ExecutionException> { call.get(2, TimeUnit.SECONDS) }.cause)
            peer.client.close()
            assertTrue(peer.stdinClosed.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
    }

    @Test
    @DisplayName("中断出生等待后主动断开，旧代次迟到事件不能完成新连接")
    fun abandonsCancelledSpawn() = McbotPeer().use { peer ->
        peer.negotiate()
        val (join, firstKey) = peer.join()
        assertTrue(join.cancel(true))
        assertEquals("b", peer.request("disconnect")["id"])
        val (second, key) = peer.join(2)
        peer.send("""{"event":"spawned","id":"b","generation":1,"game_protocol":763,"spawn_round":1}""")
        peer.send("""{"event":"disconnected","id":"b","request_id":"$firstKey","generation":1,"terminal":true}""")
        peer.send("""{"event":"disconnected","id":"b","request_id":"$key","generation":2,"terminal":true}""")
        second.failure()
        Unit
    }

    @Test
    @DisplayName("协议错误按请求归因，切槽期间断线立即失败并禁止继续发动作")
    fun failsDisconnectedGeneration() = McbotPeer().use { peer ->
        peer.negotiate()
        val join = peer.spawn()
        val rejected = peer.start { command("b", "/list", WAIT) }
        val key = peer.request("command")["request_id"]
        peer.send("""{"event":"protocol_error","request_id":"$key","error_code":"ipc_invalid_field"}""")
        assertTrue("ipc_invalid_field" in rejected.failure().message.orEmpty())
        val call = peer.start { switchItem("b", 2, WAIT) }
        peer.request("switch_item")
        peer.send("""{"event":"disconnected","id":"b","request_id":"$join","generation":1,"terminal":true}""")
        call.failure()
        assertFailsWith<IllegalStateException> { peer.client.command("b", "/list", WAIT) }
        Unit
    }

    private fun FutureTask<Unit>.failure(): IllegalStateException =
        assertIs<IllegalStateException>(assertFailsWith<ExecutionException> { get(2, TimeUnit.SECONDS) }.cause)
}
