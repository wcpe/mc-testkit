package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.READY
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.WAIT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Timeout(15)
class McbotFramesTest {
    @Test
    @DisplayName("事件按字节限长，恰好两兆的多字节帧可带回车换行，超限无需等行尾")
    fun enforcesByteLimit() {
        val head = """{"event":"ready","padding":"测试"}"""
        val frame = head.padEnd(2 * 1024 * 1024 - (head.toByteArray().size - head.length))
        val frames = mutableListOf<Any?>()
        readEvents("$frame\r\n$READY\n".byteInputStream()) {
            frames.add(it["padding"])
        }
        assertEquals(listOf<Any?>("测试", null), frames)
        McbotPeer().use { peer ->
            peer.events.write("$frame ".toByteArray())
            peer.events.flush()
            val error = assertFailsWith<IllegalStateException> { peer.client.negotiate(WAIT) }
            assertTrue("超限" in error.message.orEmpty())
        }
    }

    @Test
    @DisplayName("无效编码、尾随数据或非对象均报格式错误且不复述输入")
    fun rejectsMalformedEvents() {
        val prefix = READY.dropLast(1) + ""","note":"sentinel"""
        for (bad in listOf(
            prefix.toByteArray() + 0xff.toByte() + "\"}".toByteArray(),
            "$READY sentinel".toByteArray(),
            "[]".toByteArray(),
        )) {
            McbotPeer().use { peer ->
                peer.events.write(bad)
                peer.send("")
                val error = assertFailsWith<IllegalStateException> { peer.client.negotiate(WAIT) }
                assertFalse("sentinel" in error.stackTraceToString())
            }
        }
    }

    @Test
    @DisplayName("过大的命令在本地拒绝，后续正常命令不受影响")
    fun rejectsOversizedCommand() = McbotPeer().use { peer ->
        peer.negotiate()
        peer.spawn()
        assertFailsWith<IllegalArgumentException> { peer.client.command("b", "x".repeat(1024 * 1024), WAIT) }
        val call = peer.start { command("b", "/list", WAIT) }
        val frame = peer.request("command")
        assertEquals("/list", frame["text"])
        peer.action(frame["request_id"], "command", "accepted")
        peer.action(frame["request_id"], "command", "completed")
        call.awaitSuccess()
    }
}
