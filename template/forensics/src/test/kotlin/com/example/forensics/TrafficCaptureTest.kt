package com.example.forensics

import org.junit.jupiter.api.DisplayName
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrafficCaptureTest {
    private val id = UUID.randomUUID()
    private val first = Any()
    private val second = Any()
    private val channel = TrafficCapture.CHANNEL

    private fun started(): TrafficCapture = TrafficCapture().apply {
        join(first, id)
        capture(first, channel, byteArrayOf(1))
        assertEquals(1, seal(first))
        assertFalse(quit(first), "首轮通过后必须等新连接")
    }

    private fun TrafficCapture.sendBurst() {
        repeat(24) { index -> capture(second, channel, ByteArray(1024) { index.toByte() }) }
    }

    @Test
    @DisplayName("两次连接独立采集，最终离场后才完成，记录只包含允许的元数据")
    fun recordsTwoConnections() {
        val trace = started()
        trace.join(second, id)
        trace.sendBurst()
        val large = ByteArray(24576) { 0x5a }
        trace.capture(second, channel, large)
        large.fill(0)
        assertEquals(2, trace.seal(second))
        assertEquals("1", trace.facts()["completedConnections"])
        assertTrue(trace.quit(second))
        val facts = trace.facts()
        assertEquals(81, facts.size)
        assertEquals("2", facts["completedConnections"])
        assertEquals("1", facts["connection.1.count"])
        assertEquals("25", facts["connection.2.count"])
        assertEquals("24576", facts["connection.2.frame.25.bytes"])
        assertEquals("4bf5122f344554c53bde2ebb8cd2b7e3d1600ad631c385a5d7cce23c7785459a", facts["connection.1.frame.1.sha256"])
        assertTrue(facts.values.none { id.toString() in it })
        assertFailsWith<IllegalStateException> { trace.join(Any(), id) }
    }

    @Test
    @DisplayName("重复登录、身份更换、旧连接回调和结束后的消息均被拒绝")
    fun rejectsStaleConnection() {
        val trace = started()
        assertFailsWith<IllegalStateException> { trace.join(first, id) }
        assertFailsWith<IllegalStateException> { trace.join(second, UUID.randomUUID()) }
        trace.join(second, id)
        assertFailsWith<IllegalStateException> { trace.join(Any(), id) }
        assertFailsWith<IllegalStateException> { trace.capture(first, channel, byteArrayOf(1)) }
        assertFailsWith<IllegalStateException> { trace.seal(first) }
        assertFailsWith<IllegalStateException> { trace.quit(first) }
        trace.seal(second)
        assertFailsWith<IllegalStateException> { trace.capture(second, channel, byteArrayOf(1)) }
        assertFailsWith<IllegalStateException> { trace.seal(second) }
    }

    @Test
    @DisplayName("无采集、丢帧、错频道、错序、截断和仅末字节不同的载荷均失败")
    fun rejectsIncompleteOrCorruptedEvidence() {
        for (reason in listOf("missing", "count", "channel", "order", "length", "digest")) {
            val trace = started()
            trace.join(second, id)
            if (reason != "missing") {
                if (reason == "order") {
                    repeat(24) { index -> trace.capture(second, channel, ByteArray(1024) { (23 - index).toByte() }) }
                } else {
                    trace.sendBurst()
                }
                if (reason != "count") {
                    val data = ByteArray(if (reason == "length") 24575 else 24576) { 0x5a }
                    if (reason == "digest") data[data.lastIndex] = 0
                    trace.capture(second, if (reason == "channel") TrafficCapture.OTHER else channel, data)
                }
            }
            trace.seal(second)
            val error = assertFailsWith<IllegalStateException> { trace.quit(second) }
            assertEquals(if (reason == "order") "digest" else reason, error.message)
        }
    }

    @Test
    @DisplayName("未结束、首轮错误或超量时禁止进入下一轮，未知频道不写入记录")
    fun refusesInvalidFirstRound() {
        val trace = TrafficCapture()
        trace.join(first, id)
        assertFailsWith<IllegalStateException> { trace.quit(first) }
        assertFailsWith<IllegalStateException> { trace.capture(first, "demo:unknown", byteArrayOf(1)) }
        assertFalse(trace.facts().values.contains("demo:unknown"))
        trace.capture(first, channel, byteArrayOf(2))
        assertFailsWith<IllegalStateException> { trace.capture(first, channel, byteArrayOf(1)) }
        trace.seal(first)
        assertFailsWith<IllegalStateException> { trace.quit(first) }
        assertFailsWith<IllegalStateException> { trace.join(second, id) }
    }
}
