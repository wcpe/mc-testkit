package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.testkit.dsl.McbotSpec
import top.wcpe.mc.testkit.dsl.McbotStep
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class McbotReconnectTest {
    @Test
    @DisplayName("声明受控离场时限制次数与时间，自动等待新连接的业务就绪")
    fun validatesPolicy() {
        assertFailsWith<IllegalArgumentException> { McbotSpec().reconnect(-1) }
        assertFailsWith<IllegalArgumentException> { McbotSpec().reconnect(1000, 0) }
        assertFailsWith<IllegalArgumentException> { McbotSpec().reconnect(1000, 11) }
        assertFailsWith<IllegalArgumentException> { McbotSpec().reconnect(1000, 1, 999) }
        val spec = McbotSpec().apply { reconnect() }
        assertTrue(spec.actions.last() is McbotStep.WaitReady)
    }

    @Test
    @DisplayName("只接受新代次出生和重连终态，重查能力后才交付，错误与取消不会后台重连")
    fun checksReconnection() {
        for (mode in listOf("success", "cancel", "rejected", "exhausted", "missing")) {
            McbotPeer().use { p ->
                p.negotiate()
                fun caps(text: String) = text
                    .replace("\"events\":[", "\"events\":[\"reconnect\",\"telemetry\",")
                    .replace("\"categories\":[", "\"categories\":[\"state\",")
                val join = p.start { spawn("b", "Demo", "example.invalid:25565", 763, McbotPeer.WAIT, required = setOf("reconnect", "state")) }
                p.capabilities(caps(McbotPeer.CAPABILITIES), required = emptyList())
                val key = p.request("spawn")["request_id"]
                p.send("""{"event":"connected","id":"b","generation":1,"request_id":"$key","game_protocol":763}""")
                p.send("""{"event":"spawned","id":"b","generation":1,"game_protocol":763,"spawn_round":1}""")
                p.connection(body = caps(McbotPeer.CONNECTION), required = emptyList())
                join.get(3, TimeUnit.SECONDS)
                val old = p.client.session("b")
                val result = p.start {
                    val new = reconnect(old, 30_000, 1, 90_000)
                    assertEquals(2L, new.generation)
                    assertEquals(1L, new.lifecycle.round)
                    old.close()
                    assertTrue(session("b") === new)
                }
                val request = p.request("disconnect")
                assertEquals(1L, request["generation"])
                assertEquals(30_000L, (request["reconnect"] as Map<*, *>)["delay_ms"])
                val id = request["request_id"]
                val base = """"request_id":"$id","id":"b","attempt":1"""
                p.send("""{"event":"disconnected","request_id":"$key","id":"b","generation":1,"reason":"disconnect"}""")
                p.send("""{"event":"reconnect",$base,"generation":1,"status":"waiting"}""")
                if (mode == "cancel") {
                    result.cancel(true)
                    assertTrue("reconnect" !in p.request("disconnect"))
                    return@use
                }
                p.send("""{"event":"reconnect",$base,"generation":2,"status":"connecting"}""")
                val phase = """"id":"b","request_id":"$id","game_protocol":763,"generation":2"""
                if (mode == "rejected" || mode == "exhausted") {
                    val code = if (mode == "exhausted") "RECONNECT_EXHAUSTED" else "CONNECT_FAILED"
                    p.send("""{"event":"connect_failed",$phase,"error_code":"CONNECT_FAILED"}""")
                    p.send("""{"event":"reconnect",$base,"generation":2,"status":"failed","terminal":true,"error_code":"$code"}""")
                    val failure = assertFailsWith<ExecutionException> { result.get(3, TimeUnit.SECONDS) }
                    assertTrue(code in failure.cause?.message.orEmpty())
                } else {
                    p.send("""{"event":"connected",$phase}""")
                    p.send("""{"event":"spawned","id":"b","generation":1,"game_protocol":763,"spawn_round":1}""")
                    if (mode != "missing") {
                        p.send("""{"event":"spawned","id":"b","generation":2,"game_protocol":763,"spawn_round":1}""")
                    }
                    p.send("""{"event":"reconnect",$base,"generation":2,"status":"completed","reason":"spawned","terminal":true}""")
                    if (mode == "missing") {
                        assertFailsWith<ExecutionException> { result.get(3, TimeUnit.SECONDS) }
                    } else {
                        p.connection(2, body = caps(McbotPeer.CONNECTION), required = emptyList())
                        val snapshot = p.request("state")
                        val state = """{"status":"ready","ready":true,"spawn_round":1,"position":{"x":1,"y":70,"z":2}}"""
                        val keyField = """"request_id":"${snapshot["request_id"]}""""
                        p.send("""{"event":"state","id":"b","generation":1,$keyField,"state":$state}""")
                        assertFailsWith<IllegalStateException> { p.client.session("b") }
                        p.send("""{"event":"state","id":"b","generation":2,$keyField,"state":$state}""")
                        result.get(3, TimeUnit.SECONDS)
                    }
                }
            }
        }
    }
}
