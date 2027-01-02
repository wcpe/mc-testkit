package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.testkit.dsl.McbotSpec
import top.wcpe.mc.testkit.task.McbotSteps
import java.util.Base64
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class McbotPayloadTest {
    @Test
    @DisplayName("插件消息能力预检要求 payload 事件和三个动作")
    fun payloadCapabilitiesAreRequired() {
        McbotPeer().use { old ->
            old.negotiate()
            val required = listOf("register_channel", "unregister_channel", "send_payload")
            val call = old.start {
                spawn("b", "DemoBot", "example.com:25565", 763, McbotPeer.WAIT, required = required.toSet())
            }
            old.capabilities(McbotPeer.CAPABILITIES, required = required)
            val failure = assertFailsWith<ExecutionException> { call.get(3, TimeUnit.SECONDS) }.cause
            assertTrue(
                failure?.message.orEmpty().contains("register_channel") ||
                    failure?.message.orEmpty().contains("payload"),
            )
        }
        McbotPeer().use { peer ->
            peer.negotiate()
            val required = listOf("register_channel", "unregister_channel", "send_payload")
            val call = peer.start {
                spawn("b", "DemoBot", "example.com:25565", 763, McbotPeer.WAIT, required = required.toSet())
            }
            peer.capabilities(payloadCapabilities(McbotPeer.CAPABILITIES), required = required)
            val spawn = peer.request("spawn")
            val key = spawn["request_id"] as String
            peer.send("""{"event":"login","id":"b","generation":1,"game_protocol":763,"request_id":"$key"}""")
            peer.send("""{"event":"connected","id":"b","generation":1,"game_protocol":763,"request_id":"$key"}""")
            peer.send("""{"event":"spawned","id":"b","generation":1,"game_protocol":763,"spawn_round":1}""")
            peer.connection(required = required, body = payloadCapabilities(McbotPeer.CONNECTION))
            call.awaitSuccess()
        }
    }

    @Test
    @DisplayName("插件消息按频道、代次和订阅标识传输原始字节")
    fun payloadRoundTripUsesBinaryFrames() {
        McbotPeer().use { peer ->
            peer.negotiate()
            val required = listOf("register_channel", "unregister_channel", "send_payload")
            val call = peer.start {
                spawn("b", "DemoBot", "example.com:25565", 763, McbotPeer.WAIT, required = required.toSet())
            }
            peer.capabilities(payloadCapabilities(McbotPeer.CAPABILITIES), required = required)
            val spawn = peer.request("spawn")
            val key = spawn["request_id"] as String
            peer.send("""{"event":"login","id":"b","generation":1,"game_protocol":763,"request_id":"$key"}""")
            peer.send("""{"event":"connected","id":"b","generation":1,"game_protocol":763,"request_id":"$key"}""")
            peer.send("""{"event":"spawned","id":"b","generation":1,"game_protocol":763,"spawn_round":1}""")
            peer.connection(required = required, body = payloadCapabilities(McbotPeer.CONNECTION))
            call.awaitSuccess()

            val register = peer.start { peer.client.registerChannel("b", "demo:req", McbotPeer.WAIT) }
            val registerRequest = peer.request("register_channel")
            assertEquals("demo:req", registerRequest["channel"])
            peer.action(registerRequest["request_id"], "register_channel", "accepted")
            peer.action(registerRequest["request_id"], "register_channel", "completed")
            register.awaitSuccess()

            val subscription = peer.start {
                val stream = peer.client.subscribePayload("b", "demo:req", McbotPeer.WAIT)
                val value = stream.await(McbotPeer.WAIT, "demo:req", byteArrayOf(0, 1, 2))
                assertEquals("demo:req", value.channel)
                assertContentEquals(byteArrayOf(0, 1, 2), value.data)
            }
            val subscribe = peer.request("subscribe")
            assertEquals("payload", subscribe["category"])
            peer.send(
                """{"event":"subscribed","id":"b","generation":1,"request_id":"${subscribe["request_id"]}","category":"payload","subscription_id":"${subscribe["subscription_id"]}"}""",
            )
            peer.send(
                """{"event":"payload","id":"b","generation":1,"category":"payload","subscription_id":"${subscribe["subscription_id"]}","channel":"demo:req","data_base64":"AAEC"}""",
            )
            subscription.awaitSuccess()

            val send = peer.start { peer.client.sendPayload("b", "demo:req", byteArrayOf(0, 1, 2), McbotPeer.WAIT) }
            val sendRequest = peer.request("send_payload")
            assertEquals("AAEC", sendRequest["data_base64"])
            peer.action(sendRequest["request_id"], "send_payload", "accepted")
            peer.action(sendRequest["request_id"], "send_payload", "completed")
            send.awaitSuccess()

            val unregister = peer.start { peer.client.unregisterChannel("b", "demo:req", McbotPeer.WAIT) }
            val unregisterRequest = peer.request("unregister_channel")
            peer.action(unregisterRequest["request_id"], "unregister_channel", "accepted")
            peer.action(unregisterRequest["request_id"], "unregister_channel", "completed")
            unregister.awaitSuccess()
            assertTrue(unregisterRequest["generation"] == 1L)
        }
    }

    @Test
    @DisplayName("二进制先到仍可读取，错误角色、连接、出生轮次、频道和订阅不影响等待")
    fun isolatesEarlyPayloads() {
        val stream = McbotPayloads("player", 2, 3, "listener", "demo:reply")
        val frame = payloadFrame()
        for (other in listOf(
            "id" to "other",
            "generation" to 1L,
            "spawn_round" to 1L,
            "subscription_id" to "old",
            "channel" to "demo:other",
            "category" to "message",
        )) {
            stream.receive(frame + other + ("data_base64" to "invalid"))
        }
        stream.receive(frame)
        stream.receive(frame + ("data_base64" to ""))
        assertContentEquals(byteArrayOf(0, -1, -128), stream.await(100, "demo:reply").data)
        assertContentEquals(byteArrayOf(), stream.await(100, "demo:reply").data)
        assertFailsWith<java.util.concurrent.TimeoutException> { stream.await(5, "demo:reply") }
    }

    @Test
    @DisplayName("拒绝损坏编码和超长帧，流量预算耗尽时终止等待且不暴露数据")
    fun reportsCorruptOrLostPayloads() {
        val frame = payloadFrame()
        for (bad in listOf("not-base64", "YQ", "YR==", "A".repeat(1_398_104))) {
            val stream = McbotPayloads("player", 2, 3, "listener", "demo:reply")
            stream.receive(frame + ("data_base64" to bad))
            val failure = assertFailsWith<IllegalStateException> { stream.await(100, "demo:reply") }
            assertTrue(bad !in failure.message.orEmpty())
        }
        val loss = McbotPayloads("player", 2, 3, "listener", "demo:reply")
        loss.receive(frame + ("dropped" to 1L))
        assertEquals("PAYLOAD_OVERFLOW", assertFailsWith<McbotRoleFailure> { loss.await(100, "demo:reply") }.code)
        val overflow = McbotPayloads("player", 2, 3, "listener", "demo:reply")
        repeat(33) { overflow.receive(frame) }
        assertEquals("PAYLOAD_OVERFLOW", assertFailsWith<McbotRoleFailure> { overflow.await(100, "demo:reply") }.code)
        overflow.close("已取消")
        assertFailsWith<McbotRoleFailure> { overflow.checkOverflow() }
        val max = ByteArray(1 shl 20) { -1 }
        val valid = McbotPayloads("player", 2, 3, "listener", "demo:reply")
        valid.receive(frame + ("data_base64" to java.util.Base64.getEncoder().encodeToString(max)))
        assertContentEquals(max, valid.await(100, "demo:reply").data)
    }

    @Test
    @DisplayName("取消订阅能唤醒长等待，关闭后不能消费残留数据")
    fun terminatesOnClose() {
        val stream = McbotPayloads("player", 2, 3, "listener", "demo:reply")
        val waiting = java.util.concurrent.FutureTask { stream.await(60_000, "demo:reply") }
        val worker = kotlin.concurrent.thread(isDaemon = true) { waiting.run() }
        try {
            stream.close("已取消")
            val err = assertFailsWith<ExecutionException> { waiting.get(3, TimeUnit.SECONDS) }
            assertTrue(err.cause is IllegalStateException)
            stream.receive(payloadFrame())
            assertFailsWith<IllegalStateException> { stream.await(100, "demo:reply") }
        } finally {
            worker.interrupt()
        }
    }

    private fun payloadFrame(): McbotFrame = mapOf(
        "event" to "payload",
        "id" to "player",
        "generation" to 2L,
        "spawn_round" to 3L,
        "subscription_id" to "listener",
        "channel" to "demo:reply",
        "category" to "payload",
        "data_base64" to "AP+A",
    )

    @Test
    @DisplayName("同角色可同时订阅不同频道，同频道重复订阅被拒绝，重生或断开立即终止等待")
    fun distinguishesChannelsAndStopsStaleListeners() {
        for (ending in listOf("respawned", "disconnected")) {
            McbotPeer().use { peer ->
                peer.negotiate()
                val required = listOf("register_channel", "unregister_channel", "send_payload")
                val join = peer.start {
                    spawn("b", "DemoBot", "example.com:25565", 763, McbotPeer.WAIT, required = required.toSet())
                }
                peer.capabilities(payloadCapabilities(McbotPeer.CAPABILITIES), required = required)
                val key = peer.request("spawn")["request_id"]
                peer.send("""{"event":"connected","id":"b","generation":1,"game_protocol":763,"request_id":"$key"}""")
                peer.send("""{"event":"spawned","id":"b","generation":1,"game_protocol":763,"spawn_round":1}""")
                peer.connection(required = required, body = payloadCapabilities(McbotPeer.CONNECTION))
                join.awaitSuccess()

                fun listen(channel: String): McbotPayloads {
                    lateinit var result: McbotPayloads
                    val task = peer.start { result = subscribePayload("b", channel, McbotPeer.WAIT) }
                    val req = peer.request("subscribe")
                    peer.send(
                        """{"event":"subscribed","id":"b","generation":1,"request_id":"${req["request_id"]}","category":"payload","subscription_id":"${req["subscription_id"]}"}""",
                    )
                    task.awaitSuccess()
                    return result
                }
                val first = listen("demo:one")
                val second = listen("demo:two")
                assertFailsWith<IllegalStateException> { peer.client.subscribePayload("b", "demo:two", 100) }
                val waiting = peer.start { first.await(30_000, "demo:one") }
                peer.send("""{"event":"$ending","id":"b","generation":1,"game_protocol":763,"spawn_round":2}""")
                val ex = assertFailsWith<ExecutionException> { waiting.get(3, TimeUnit.SECONDS) }
                assertTrue(ex.cause is IllegalStateException)
                assertFailsWith<IllegalStateException> { second.await(100, "demo:two") }
            }
        }
    }

    @Test
    @DisplayName("命令按序执行，回执早到可读取，错误身份、拒绝、迟到、重复或超时不得继续")
    fun checksConsoleReplyBeforeNextStep() {
        for (mode in listOf("pass", "denied", "unknown", "stale", "duplicate", "timeout", "mismatch")) {
            McbotPeer().use { peer ->
                peer.negotiate()
                val required = listOf("register_channel", "send_payload", "unregister_channel")
                val join = peer.start {
                    spawn("b", "DemoBot", "example.com:25565", 763, McbotPeer.WAIT, required = required.toSet())
                }
                peer.capabilities(payloadCapabilities(McbotPeer.CAPABILITIES), required = required)
                val key = peer.request("spawn")["request_id"]
                peer.send("""{"event":"connected","id":"b","generation":1,"game_protocol":763,"request_id":"$key"}""")
                peer.send("""{"event":"spawned","id":"b","generation":1,"game_protocol":763,"spawn_round":1}""")
                peer.connection(required = required, body = payloadCapabilities(McbotPeer.CONNECTION))
                join.awaitSuccess()
                val spec = McbotSpec().apply {
                    execCommand("list", expectedOutput = "sample-result", timeoutMs = if (mode in setOf("timeout", "stale")) 1500L else McbotPeer.WAIT)
                    execCommands(listOf("first", "second"))
                }
                val log = mutableListOf<String>()
                val run = peer.start {
                    McbotSteps(this, "example", spec.actions, commandToken = "sample-auth") { McbotPeer.WAIT }
                        .execute(session("b")) { log += it }
                }
                val sub = peer.request("subscribe")
                val subscription = sub["subscription_id"]
                fun streamReply(type: String, request: McbotFrame) {
                    peer.send(
                        """{"event":"$type","id":"b","generation":1,"request_id":"${request["request_id"]}","category":"payload","subscription_id":"$subscription","channel":"mc-testkit:cmd"}""",
                    )
                }
                fun finish(action: String, request: McbotFrame) {
                    peer.action(request["request_id"], action, "accepted")
                    peer.action(request["request_id"], action, "completed")
                }
                streamReply("subscribed", sub)
                finish("register_channel", peer.request("register_channel"))
                val ids = mutableListOf<String>()
                for (command in listOf("list", "first", "second")) {
                    val send = peer.request("send_payload")
                    val body = Base64.getDecoder().decode(send["data_base64"] as String).decodeToString()
                    val fields = body.split(':', limit = 4)
                    assertEquals("E2E_CMD", fields[0])
                    assertEquals("sample-auth", fields[1])
                    assertEquals(command, fields[3])
                    assertTrue(fields[2] !in ids)
                    ids += fields[2]
                    val id = if (mode == "duplicate") ids.first() else fields[2]
                    val text = when (mode) {
                        "denied" -> "FAIL:command rejected: sender not allowed"
                        "unknown" -> "FAIL:未知命令"
                        "mismatch" -> "PASS:unexpected"
                        else -> "PASS:sample-result"
                    }
                    val data = Base64.getEncoder().encodeToString("E2E_CMD_DONE:$id:$text".toByteArray())
                    if (mode != "timeout") {
                        val generation = if (mode == "stale") 2 else 1
                        peer.send(
                            """{"event":"payload","id":"b","generation":$generation,"category":"payload","subscription_id":"$subscription","channel":"mc-testkit:cmd","data_base64":"$data"}""",
                        )
                    }
                    finish("send_payload", send)
                    if (mode != "pass" && (mode != "duplicate" || command == "first")) break
                }
                finish("unregister_channel", peer.request("unregister_channel"))
                streamReply("unsubscribed", peer.request("unsubscribe"))
                if (mode == "pass") {
                    run.awaitSuccess()
                    assertEquals(3, log.size)
                } else {
                    val failure = assertFailsWith<ExecutionException> { run.get(3, TimeUnit.SECONDS) }
                    val chain = generateSequence(failure.cause) { it.cause }.toList()
                    if (mode in setOf("timeout", "stale")) assertTrue(chain.any { it is java.util.concurrent.TimeoutException })
                    assertTrue(chain.none { "sample-auth" in it.message.orEmpty() })
                }
                assertTrue(log.none { "sample-auth" in it || "sample-result" in it })
            }
        }
    }

    private fun payloadCapabilities(body: String): String {
        val available = if (body.contains("\"scope\":\"connection\"")) "true" else "false"
        val actions = """
            {"name":"register_channel","supports_async":true,"protocol_supported":true,"available":$available},
            {"name":"unregister_channel","supports_async":true,"protocol_supported":true,"available":$available},
            {"name":"send_payload","supports_async":true,"protocol_supported":true,"available":$available}
        """.trimIndent().replace("\n", "")
        return body
            .replace("\"actions\":[", "\"actions\":[$actions,")
            .replace("\"event_stream\":{\"categories\":[\"message\"]}", "\"event_stream\":{\"categories\":[\"message\",\"payload\"],\"payload_encoding\":\"base64\"}")
            .replace("\"events\":[\"login\"", "\"events\":[\"payload\",\"login\"")
    }
}
