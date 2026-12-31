package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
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

    private fun payloadCapabilities(body: String): String {
        val available = if (body.contains("\"scope\":\"connection\"")) "true" else "false"
        val actions = """
            {"name":"register_channel","supports_async":true,"protocol_supported":true,"available":$available},
            {"name":"unregister_channel","supports_async":true,"protocol_supported":true,"available":$available},
            {"name":"send_payload","supports_async":true,"protocol_supported":true,"available":$available}
        """.trimIndent().replace("\n", "")
        return body
            .replace("\"actions\":[", "\"actions\":[$actions,")
            .replace("\"event_stream\":{\"categories\":[\"message\"]}", "\"event_stream\":{\"categories\":[\"message\",\"payload\"]}")
            .replace("\"events\":[\"login\"", "\"events\":[\"payload\",\"login\"")
    }
}
