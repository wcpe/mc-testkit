package com.example.e2e

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TakeoverTrialTest {
    @TempDir
    lateinit var root: File
    private val player = "KitRecovery"
    private val id = UUID.nameUUIDFromBytes("OfflinePlayer:$player".toByteArray())

    private fun trial(node: String) = TakeoverTrial(node, File(root, "$node.properties"), listOf(player))

    @Test
    @DisplayName("备用服提前写出结果时禁止默认服消费退出许可")
    fun blocksFaultAfterPrematureResult() {
        val trial = trial("hub")
        val armed = File(root, "hub.armed").apply { writeText("123:70") }
        trial.join(player, id)
        File(root, "game.properties").writeText("status=PASS")
        assertFailsWith<IllegalStateException> { trial.trigger(id, 2, 123) }
        assertTrue(armed.isFile, "没有触发故障时必须保留待撤销的许可")
        assertFalse(File(root, "hub.fault").exists(), "不得产生故障证据")
    }

    @Test
    @DisplayName("只允许本轮主服在身份和槽位匹配时消费触发许可")
    fun deniesForeignTrigger() {
        val hub = trial("hub")
        val game = trial("game")
        assertFailsWith<IllegalStateException> { hub.join(player, id) }
        val armed = File(root, "hub.armed")
        armed.writeText("123:70")
        assertFailsWith<IllegalStateException> { game.join(player, id) }
        assertFailsWith<IllegalStateException> { hub.join(player, UUID.randomUUID()) }
        hub.join(player, id)
        assertFailsWith<IllegalStateException> { hub.trigger(id, 2, 456) }
        assertFailsWith<IllegalStateException> { hub.trigger(id, 1, 123) }
        assertFailsWith<IllegalStateException> { hub.trigger(UUID.randomUUID(), 2, 123) }
        assertTrue(armed.exists())
        hub.trigger(id, 2, 123)
        assertFalse(armed.exists())
        assertFailsWith<IllegalStateException> { hub.trigger(id, 2, 123) }
        assertFailsWith<IllegalStateException> { hub.verify(id, 6) }
        assertFailsWith<IllegalStateException> { game.join("Other", id) }
        game.join(player, id)
        assertFailsWith<IllegalStateException> { game.trigger(id, 2, 123) }
        assertFailsWith<IllegalStateException> { game.verify(id, 2) }
        assertFailsWith<IllegalStateException> { game.verify(UUID.randomUUID(), 6) }
        val result = game.verify(id, 6)
        assertEquals("game", result["backendName"])
        assertEquals("true", result["sameIdentity"])
        assertEquals("6", result["heldSlot"])
        assertFailsWith<IllegalStateException> { game.verify(id, 6) }
    }
}
