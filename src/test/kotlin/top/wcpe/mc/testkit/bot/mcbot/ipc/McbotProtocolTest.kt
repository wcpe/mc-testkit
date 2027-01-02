package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.CAPABILITIES
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.CONNECTION
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.READY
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
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Timeout(20)
class McbotProtocolTest {
    @Test
    @DisplayName("直连逐协议核对进程和连接两次能力清单，创建连接沿用预检的协议号")
    fun checksDirectProtocolAtBothStages() {
        val required = linkedSetOf("wait_message", "switch_item", "command")
        for (protocol in listOf(764, 765, 766, 770, 772)) {
            McbotPeer("v0.38.1").use { peer ->
                peer.negotiate()
                val join = peer.start { spawn("b", "Demo", "example.invalid:25565", protocol, WAIT, required = required) }
                fun caps(body: String) = body.replace("763", protocol.toString())
                peer.capabilities(caps(CAPABILITIES), required = required.toList(), protocol = protocol.toLong())
                val frame = peer.request("spawn")
                assertEquals(protocol.toLong(), frame["game_protocol"], "创建时应沿用预检协议")
                val key = frame["request_id"]
                val identity = """"id":"b","generation":1,"game_protocol":$protocol"""
                peer.send("""{"event":"connected",$identity,"request_id":"$key"}""")
                peer.send("""{"event":"spawned",$identity,"spawn_round":1}""")
                peer.connection(body = caps(CONNECTION), required = required.toList(), protocol = protocol.toLong())
                join.awaitSuccess()
            }
        }
    }

    @Test
    @DisplayName("直连预检拒绝协议不符、缺少切槽能力和超时，迟到的预检回执不得发起连接")
    fun rejectsInvalidDirectPreflight() = McbotPeer().use { peer ->
        peer.negotiate()
        val actions = listOf("wait_message", "switch_item", "command")
        fun attempt(timeout: Long) = peer.start {
            spawn("b", "Demo", "example.invalid:25565", 772, timeout, required = actions.toSet())
        }
        val mismatch = attempt(WAIT)
        peer.capabilities(CAPABILITIES, required = actions, protocol = 772)
        mismatch.rejected("772")
        val missing = attempt(WAIT)
        val caps = CAPABILITIES.replace("763", "772")
        peer.capabilities(caps.replace("switch_item", "other"), required = actions, protocol = 772)
        missing.rejected("switch_item")
        val expired = attempt(500)
        val query = peer.request("capabilities")
        val error = assertFailsWith<ExecutionException> { expired.get(3, TimeUnit.SECONDS) }
        assertIs<TimeoutException>(error.cause, "无回执时预检必须有界退出")
        peer.reply(query, caps, """"game_protocol":772""")
        peer.barrier()
    }

    @Test
    @DisplayName("旧版只需命令时按后端协议完成两次预检，忽略未知字段并拦截未声明的动作")
    fun checksOnlyRequestedActions() = McbotPeer("v0.34.0").use { peer ->
        fun legacy(body: String) = body.replace("763", "767")
            .replace("switch_item", "other").replace("wait_message", "other")
            .replace("message_history", "extra").replace("\"message\"", "\"other\"")

        peer.negotiate()
        val required = linkedSetOf("command")
        val call = peer.start { spawn("b", "DemoBot", "example.com:25565", 767, WAIT, required = required) }
        peer.capabilities(legacy(CAPABILITIES), required = listOf("command"), protocol = 767)
        required.add("switch_item")
        val spawn = peer.request("spawn")
        assertEquals(767L, spawn["game_protocol"])
        peer.send("""{"event":"connected","request_id":"${spawn["request_id"]}","id":"b","generation":1,"game_protocol":767}""")
        peer.send("""{"event":"spawned","id":"b","generation":1,"game_protocol":767,"spawn_round":1}""")
        peer.connection(required = listOf("command"), protocol = 767, body = legacy(CONNECTION))
        call.awaitSuccess()
        assertFailsWith<IllegalStateException> { peer.client.switchItem("b", 0, WAIT) }
        assertFailsWith<IllegalStateException> { peer.client.subscribeMessages("b", WAIT) }
        val action = peer.start { command("b", "list", WAIT) }
        val key = peer.request("command")["request_id"]
        peer.action(key, "command", "accepted")
        peer.action(key, "command", "completed")
        action.awaitSuccess()
    }

    @Test
    @DisplayName("空动作场景仅核对生命周期和会话，缺少动作列表及回执事件仍能出生")
    fun allowsSpawnOnly() = McbotPeer().use { peer ->
        peer.negotiate()
        fun withoutActions(body: String) = body.replace("\"actions\"", "\"extra\"").replace("\"action\"", "\"other\"")
        val call = peer.start { spawn("b", "DemoBot", "example.com:25565", 763, WAIT, messages = true, required = emptySet()) }
        peer.capabilities(withoutActions(CAPABILITIES), required = emptyList())
        val key = peer.request("spawn")["request_id"]
        peer.send("""{"event":"connected","request_id":"$key","id":"b","generation":1,"game_protocol":763}""")
        peer.born()
        peer.connection(required = emptyList(), body = withoutActions(CONNECTION))
        call.awaitSuccess()
        assertFailsWith<IllegalStateException> { peer.client.command("b", "list", WAIT) }
        peer.barrier()
    }

    @Test
    @DisplayName("有等待动作时才要求消息事件和历史，缺事件、缺动作和控制协议无交集分别诊断")
    fun distinguishesMissingCapabilities() {
        McbotPeer().use { peer ->
            peer.send(READY.replace("[1]", "[2]"))
            val failure = assertFailsWith<IllegalStateException> { peer.client.negotiate(WAIT) }
            assertTrue("IPC" in failure.message.orEmpty())
        }
        McbotPeer().use { peer ->
            peer.negotiate()
            for (missing in listOf("connected", "disconnected", "action", "message", "wait_message", "message_history")) {
                val call = peer.start { spawn("b", "DemoBot", "example.com:25565", 763, WAIT, required = setOf("wait_message")) }
                peer.capabilities(CAPABILITIES.replace("\"$missing\"", "\"other\""), required = listOf("wait_message"))
                val expected = when (missing) {
                    "wait_message" -> "动作"
                    "message_history" -> "历史"
                    else -> "事件 $missing"
                }
                call.rejected(expected)
            }
            peer.barrier()
        }
    }

    @Test
    @DisplayName("出生后预检通过前不交付连接，重复出生不重发查询，暂未就绪时禁止动作和订阅")
    fun gatesActionsUntilReady() = McbotPeer().use { peer ->
        peer.negotiate()
        val (call, key) = peer.join(messages = true)
        peer.barrier()
        assertFalse(call.isDone)
        peer.born()
        val query = peer.request("capabilities")
        assertNotEquals(key, query["request_id"])
        peer.born()
        peer.barrier()
        assertFalse(call.isDone)
        assertFailsWith<IllegalStateException> { peer.client.command("b", "list", WAIT) }
        assertFailsWith<IllegalStateException> { peer.client.subscribeMessages("b", WAIT) }
        val body = CONNECTION.replace("\"session_ready\":true", "\"session_ready\":false")
        peer.reply(query, body)
        call.rejected("ACTION_NOT_READY")
        assertEquals("b", peer.request("disconnect")["id"])
        assertFailsWith<IllegalStateException> { peer.client.switchItem("b", 1, WAIT) }
        peer.barrier()
    }

    @Test
    @DisplayName("角色、代次、版本、协议、会话或动作可用性异常均拒绝本次连接且不泄露原文")
    fun verifiesConnectionSnapshot() = McbotPeer().use { peer ->
        peer.negotiate()
        val identity = """"id":"b","generation":1,"game_protocol":763"""
        val unavailable = CONNECTION.replace("\"available\":true", "\"available\":false,\"unavailable_reason\":\"sentinel\"")
        for ((fields, body, expected) in listOf(
            Triple(identity.replace("\"b\"", "\"sentinel\""), CONNECTION, "标识"),
            Triple(identity.replace(":1,", ":2,"), CONNECTION, "代次"),
            Triple(identity.replace("763", "767"), CONNECTION, "游戏协议"),
            Triple(identity, CONNECTION.replace("763", "767"), "游戏协议"),
            Triple(identity, CONNECTION.replace("v0.35.0", "sentinel"), "应用版本"),
            Triple(identity, CONNECTION.replace("\"ipc_version\":1", "\"ipc_version\":2"), "IPC"),
            Triple(identity, CAPABILITIES, "范围"),
            Triple(identity, CONNECTION.replace("\"connected\"", "\"disconnected\""), "ACTION_NOT_CONNECTED"),
            Triple(identity, CONNECTION.replace("session_ready", "other"), "ACTION_NOT_READY"),
            Triple(identity, unavailable, "不可用"),
            Triple(identity, unavailable.replace("sentinel", "ACTION_NOT_READY"), "ACTION_NOT_READY"),
            Triple(identity, CONNECTION.replace("command", "other"), "command"),
            Triple(identity, CONNECTION.replace("message_history", "other"), "历史"),
        )) {
            val (call) = peer.join(messages = true)
            peer.born()
            peer.reply(peer.request("capabilities"), body, fields)
            call.rejected(expected)
            peer.request("disconnect")
        }
        peer.barrier()
    }

    @Test
    @DisplayName("对端拒绝预检时仅用本地动作序号和已知错误码定位，不回显未知输入")
    fun sanitizesPreflightErrors() = McbotPeer("v0.34.0").use { peer ->
        peer.negotiate()
        val denied = assertFailsWith<IllegalArgumentException> {
            peer.client.spawn("b", "DemoBot", "example.com:25565", 763, WAIT, required = setOf("sentinel"))
        }
        assertFalse("sentinel" in denied.stackTraceToString())
        val join = peer.start { spawn("b", "DemoBot", "example.com:25565", 763, WAIT, messages = true) }
        val offline = peer.request("capabilities")["request_id"]
        peer.send("""{"event":"action_error","request_id":"$offline","error_code":"ACTION_UNSUPPORTED","required_action_index":2,"action":"sentinel","error":"sentinel"}""")
        assertTrue("chat" in join.rejected("ACTION_UNSUPPORTED"))
        val (call) = peer.join()
        peer.born()
        val key = peer.request("capabilities")["request_id"]
        peer.send("""{"event":"protocol_error","id":"b","request_id":"$key","error_code":"sentinel","required_action_index":999,"reason":"sentinel"}""")
        call.rejected("连接")
        peer.request("disconnect")
        peer.barrier()
    }

    @Test
    @DisplayName("预检期间可按原出生请求断开，下一代重查能力且不接受上一代迟到回执")
    fun rechecksEveryGeneration() = McbotPeer().use { peer ->
        peer.negotiate()
        val (first, spawnKey) = peer.join()
        peer.born()
        val old = peer.request("capabilities")
        peer.send("""{"event":"disconnected","request_id":"$spawnKey","id":"b","generation":1,"error_code":"CONNECT_ENDED"}""")
        first.rejected("CONNECT_ENDED")
        val (second) = peer.join(2)
        peer.born(2)
        val query = peer.request("capabilities")
        peer.reply(old, CONNECTION)
        peer.barrier()
        assertFalse(second.isDone)
        val key = query["request_id"]
        peer.send("""{"event":"action_error","request_id":"$key","id":"b","generation":2,"error_code":"ACTION_NOT_READY","required_action_index":0}""")
        assertTrue("switch_item" in second.rejected("ACTION_NOT_READY"))
        peer.request("disconnect")
        peer.spawn(3)
        peer.barrier()
    }

    @Test
    @DisplayName("连接预检期间发生重生时只更新出生轮次，不再次触发连接预检")
    fun retainsRespawnDuringPreflight() = McbotPeer().use { peer ->
        peer.negotiate()
        val (join) = peer.join(messages = true)
        peer.born()
        val query = peer.request("capabilities")
        peer.send("""{"event":"respawned","id":"b","generation":1,"spawn_round":2,"game_protocol":763}""")
        peer.reply(query, CONNECTION)
        join.awaitSuccess()
        val subscribe = peer.start { assertEquals(2L, subscribeMessages("b", WAIT).round) }
        val sub = peer.request("subscribe")
        peer.send("""{"event":"subscribed","id":"b","generation":1,"request_id":"${sub["request_id"]}","category":"message","subscription_id":"${sub["subscription_id"]}"}""")
        subscribe.awaitSuccess()
    }

    @Test
    @DisplayName("中断连接预检会断开本代，迟到的成功清单不能恢复动作权限")
    fun cancelsPendingCheck() = McbotPeer().use { peer ->
        peer.negotiate()
        val (join) = peer.join()
        peer.born()
        val query = peer.request("capabilities")
        assertTrue(join.cancel(true))
        peer.request("disconnect")
        peer.reply(query, CONNECTION)
        peer.barrier()
        assertFailsWith<IllegalStateException> { peer.client.command("b", "list", WAIT) }
        peer.barrier()
    }

    private fun McbotPeer.born(generation: Long = 1) {
        send("""{"event":"spawned","id":"b","generation":$generation,"game_protocol":763,"spawn_round":1}""")
    }

    private fun McbotPeer.reply(
        query: McbotFrame,
        body: String,
        identity: String = """"id":"b","generation":1,"game_protocol":763""",
    ) {
        send("""{"event":"capabilities","ipc_version":1,"request_id":"${query["request_id"]}",$identity,"capabilities":$body}""")
    }

    // 等待前序帧处理完毕，同时确认客户端没有发送被拒动作。
    private fun McbotPeer.barrier() {
        val call = start { ping(WAIT) }
        val key = request("ping")["request_id"]
        send("""{"event":"pong","request_id":"$key"}""")
        call.awaitSuccess()
    }

    private fun FutureTask<Unit>.rejected(expected: String): String {
        val cause = assertIs<IllegalStateException>(assertFailsWith<ExecutionException> { get(3, TimeUnit.SECONDS) }.cause)
        val message = cause.message.orEmpty()
        assertFalse("sentinel" in cause.stackTraceToString())
        assertTrue(expected in message, "应提示 $expected，实际为 $message")
        return message
    }
}
