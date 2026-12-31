package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class McbotTelemetryTest {
    @Test
    @DisplayName("位置校正遥测按连接代次和订阅标识解析权威姿态")
    fun parsesPositionCorrectionWithoutDefaultingUnknownValues() {
        val stream = McbotTelemetry("bot", 2, 1, "position", "position_correction")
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
