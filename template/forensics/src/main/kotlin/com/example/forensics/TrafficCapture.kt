package com.example.forensics

import java.security.MessageDigest
import java.util.UUID

/** 只保留固定测试频道的长度和完整摘要。玩家标识仅用于进程内核验同身份。 */
internal class TrafficCapture {
    private data class Frame(val channel: String, val length: Int, val sha256: String)

    private val samples = listOf(mutableListOf<Frame>(), mutableListOf<Frame>())
    private var identity: UUID? = null
    private var active: Any? = null
    private var previous: Any? = null
    private var completed = 0
    private var sealed = false

    fun join(connection: Any, playerId: UUID) {
        check(completed < samples.size && active == null && connection !== previous) { "unexpected-connection" }
        check(identity == null || identity == playerId) { "identity" }
        identity = playerId
        active = connection
        sealed = false
    }

    fun capture(connection: Any, channel: String, bytes: ByteArray) {
        check(active === connection && !sealed) { "stale-frame" }
        check(channel == CHANNEL || channel == OTHER) { "channel" }
        val frames = samples[completed]
        check(frames.size < if (completed == 0) 1 else 25) { "count" }
        frames.add(Frame(channel, bytes.size, digest(bytes)))
    }

    /** 发送方只能结束采集，不能自行声明收到多少帧或提交摘要。 */
    fun seal(connection: Any): Int {
        check(active === connection && !sealed) { "invalid-end" }
        sealed = true
        return completed + 1
    }

    fun quit(connection: Any): Boolean {
        check(active === connection && sealed) { "incomplete" }
        val frames = samples[completed]
        check(frames.isNotEmpty()) { "missing" }
        check(frames.size == if (completed == 0) 1 else 25) { "count" }
        for ((index, frame) in frames.withIndex()) {
            check(frame.channel == CHANNEL) { "channel" }
            val expected = when {
                completed == 0 -> byteArrayOf(1)
                index < 24 -> ByteArray(1024) { index.toByte() }
                else -> ByteArray(24576) { 0x5a }
            }
            check(frame.length == expected.size) { "length" }
            check(frame.sha256 == digest(expected)) { "digest" }
        }
        previous = active
        active = null
        completed++
        return completed == samples.size
    }

    fun facts(): Map<String, String> = buildMap {
        put("completedConnections", completed.toString())
        for ((index, frames) in samples.withIndex()) {
            val prefix = "connection.${index + 1}"
            put("$prefix.count", frames.size.toString())
            for ((number, frame) in frames.withIndex()) {
                val key = "$prefix.frame.${number + 1}"
                put("$key.channel", frame.channel)
                put("$key.bytes", frame.length.toString())
                put("$key.sha256", frame.sha256)
            }
        }
    }

    companion object {
        const val CHANNEL = "serverprobe:test"
        const val OTHER = "serverprobe:other"

        private fun digest(bytes: ByteArray): String =
            java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
