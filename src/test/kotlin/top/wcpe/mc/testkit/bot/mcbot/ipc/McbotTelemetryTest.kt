package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class McbotTelemetryTest {
    @Test
    @DisplayName("连接关闭时立即唤醒长期等待遥测的角色")
    fun wakesTelemetryWaitOnClose() {
        val stream = McbotTelemetry("bot", 2, 1, "position", "position_correction")
        val waiting = FutureTask { stream.await(60_000) }
        val worker = thread(isDaemon = true) { waiting.run() }
        try {
            stream.close(McbotRoleFailure.disconnected())
            val error = assertFailsWith<ExecutionException> { waiting.get(3, TimeUnit.SECONDS) }
            assertTrue(error.cause is McbotRoleFailure)
            assertFailsWith<McbotRoleFailure> { stream.await(50) }
        } finally {
            worker.interrupt()
        }
    }

    @Test
    @DisplayName("共享管道只把当前身份和轮次的遥测交给对应订阅")
    fun routesTelemetryFrames() = McbotPeer().use { peer ->
        peer.negotiate()
        peer.spawn()
        val call = peer.start {
            val stream = subscribeTelemetry("b", "position_correction", McbotPeer.WAIT)
            val position = stream.await(2_000) as McbotTelemetryEvent.PositionCorrection
            assertEquals(3L, position.sequence)
            assertEquals(70.0, position.y)
            assertEquals(90.0, position.yaw)
            assertEquals(0.0, position.pitch)
            unsubscribe(stream, McbotPeer.WAIT)
        }
        val sub = peer.request("subscribe")
        val tag = """"category":"position_correction","subscription_id":"${sub["subscription_id"]}""""
        val active = """"id":"b","generation":1,$tag"""
        peer.send("""{"event":"subscribed",$active,"request_id":"${sub["request_id"]}"}""")
        peer.send("""{"event":"telemetry","id":"other","generation":1,$tag,"sequence":1}""")
        peer.send("""{"event":"telemetry",$active,"spawn_round":2,"sequence":2}""")
        val position = """{"x":0.5,"y":70,"z":0.5,"yaw":90,"pitch":0}"""
        peer.send("""{"event":"telemetry",$active,"spawn_round":1,"sequence":3,"position":$position}""")
        val end = peer.request("unsubscribe")
        peer.send("""{"event":"unsubscribed",$active,"request_id":"${end["request_id"]}"}""")
        call.awaitSuccess()
    }

    @Test
    @DisplayName("位置字段接受整数和浮点数，排除缺失值、字符串和非有限值")
    fun parsesOnlyFinitePositionNumbers() {
        assertEquals(-5.0, mapOf("x" to -5L).positionNumber("x"))
        assertEquals(1.5, mapOf("z" to 1.5).positionNumber("z"))
        assertEquals(null, emptyMap<String, Any>().positionNumber("y"))
        for (invalid in listOf("0", true, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(null, mapOf("yaw" to invalid).positionNumber("yaw"))
        }
    }

    @Test
    @DisplayName("位置校正遥测按连接代次和订阅标识解析权威姿态")
    fun parsesPositionCorrectionWithoutDefaultingUnknownValues() {
        val stream = McbotTelemetry("bot", 2, 1, "position", "position_correction")
        val stale = mapOf("id" to "bot", "generation" to 1L, "subscription_id" to "position", "category" to "position_correction")
        stream.receive(stale)
        stream.receive(stale + mapOf("generation" to 2L, "spawn_round" to 2L))
        stream.receive(
            mapOf(
                "event" to "telemetry",
                "id" to "bot",
                "generation" to 2L,
                "subscription_id" to "position",
                "category" to "position_correction",
                "position" to mapOf("x" to 20.5, "y" to 80.0, "z" to -4.5, "yaw" to 90.0, "pitch" to 0.0),
            ),
        )
        val value = stream.await(1000)
        val position = value as McbotTelemetryEvent.PositionCorrection
        assertEquals(20.5, position.x)
        assertEquals(80.0, position.y)
        assertEquals(-4.5, position.z)
    }
}
