package com.example.e2e

import org.junit.jupiter.api.DisplayName
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrossServerTrialTest {
    private val id = UUID.nameUUIDFromBytes("OfflinePlayer:KitTraveler".toByteArray())

    @Test
    @DisplayName("两次往返按访问顺序核对，重复回执与旧序号不能推进")
    fun countsDistinctVisits() {
        val game = CrossServerTrial("game")
        assertEquals(2, game.arrive(id))
        game.verify(id, 2, 2)
        assertFailsWith<IllegalStateException> { game.verify(id, 2, 2) }
        game.route(id, "hub")
        assertFalse(game.depart(id))
        assertEquals(4, game.arrive(id))
        assertFailsWith<IllegalStateException> { game.verify(id, 2, 2) }
        game.verify(id, 4, 4)
        game.route(id, "hub")
        assertTrue(game.depart(id))
        assertFailsWith<IllegalStateException> { game.arrive(id) }
        assertEquals("2,4", game.facts()["visits"])
        assertEquals("game", game.facts()["backendName"])
        assertEquals(game.facts()["backendName"], game.facts()["backend"])
    }

    @Test
    @DisplayName("错误身份、错槽、错路由与提前退出都无法获得本服结论")
    fun rejectsWrongRouteOrIdentity() {
        val hub = CrossServerTrial("hub")
        assertFailsWith<IllegalStateException> { hub.arrive(UUID.randomUUID()) }
        hub.arrive(id)
        assertFailsWith<IllegalStateException> { hub.arrive(id) }
        assertFailsWith<IllegalStateException> { hub.route(id, "game") }
        assertFailsWith<IllegalStateException> { hub.verify(id, 1, 2) }
        assertFailsWith<IllegalStateException> { hub.depart(id) }
        hub.verify(id, 1, 1)
        assertFailsWith<IllegalStateException> { hub.route(id, "hub") }
        assertFailsWith<IllegalStateException> { hub.depart(id) }
    }
}
