package com.example.e2e

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MultiBotWindowTest {
    private val players = listOf("Admin", "Target", "Observer")
    private val ids = players.associateWith { UUID.randomUUID() }
    private val plan = "Admin=1,Target=2,Observer=3"
    private var ns = 0L
    private val window = MultiBotWindow(players, plan) { ns }
    private val duration = MultiBotWindow.WINDOW_MS * 1_000_000L

    private fun arrive(index: Int) {
        val name = players[index]
        val id = ids.getValue(name)
        assertTrue(window.join(name, id))
        assertEquals(index == 2, window.checkIn(name, id, index + 1))
    }

    @Test
    @DisplayName("迟到者完成报到后才起算，时长和每次离场均为硬条件")
    fun lateArrival() {
        arrive(0)
        arrive(1)
        ns += duration
        assertTrue(window.release(ids.values.toSet()).isEmpty())
        arrive(2)
        ns += duration - 1
        assertTrue(window.release(ids.values.toSet()).isEmpty())
        ns++
        assertEquals(ids, window.release(ids.values.toSet()))
        assertTrue(window.release(ids.values.toSet()).isEmpty())
        players.reversed().forEachIndexed { index, name ->
            assertEquals(index == 2, window.quit(name, ids.getValue(name)))
        }
        assertNull(window.failure())
        assertEquals("Admin,Observer,Target", window.details()["departedBots"])
        assertEquals("15000", window.details()["onlineMs"])
    }

    @Test
    @DisplayName("声明名单拒绝大小写别名、重复计划、非法槽位和计划外身份")
    fun invalidPlan() {
        listOf("$plan,admin=1", "Admin=1,Target=9", "Admin=1,Target=2", "$plan,Other").forEach {
            assertFailsWith<IllegalArgumentException> { MultiBotWindow(players, it) }
        }
        assertFailsWith<IllegalArgumentException> { MultiBotWindow(players + "admin", null) }
        assertFalse(window.join("Other", UUID.randomUUID()))
    }

    @Test
    @DisplayName("同名重进或同一身份换名均失败，不被后续超时覆盖")
    fun duplicateIdentity() {
        for ((name, id) in listOf("Admin" to UUID.randomUUID(), "Target" to ids.getValue("Admin"))) {
            val trial = MultiBotWindow(players, null)
            assertTrue(trial.join("Admin", ids.getValue("Admin")))
            assertFalse(trial.join(name, id))
            trial.deadline()
            assertTrue(trial.failure()!!.contains("重复"))
        }
    }

    @Test
    @DisplayName("区分缺席和已到未报到，其他人的报到不能代替")
    fun missing() {
        arrive(0)
        arrive(1)
        window.deadline()
        assertEquals("缺席 [Observer]", window.failure())
        val trial = MultiBotWindow(players, null)
        ids.forEach { (name, id) -> trial.join(name, id) }
        trial.checkIn("Admin", ids.getValue("Admin"), 1)
        trial.deadline()
        assertEquals("未报到 [Target, Observer]", trial.failure())
    }

    @Test
    @DisplayName("错用他人连接、角色槽位或重复报到均不能启动窗口")
    fun wrongAction() {
        for ((name, slot) in listOf("Admin" to 2, "Target" to 2, "Admin" to 1)) {
            val trial = MultiBotWindow(players, plan)
            ids.forEach { (player, id) -> trial.join(player, id) }
            if (slot == 1) trial.checkIn("Admin", ids.getValue("Admin"), 1)
            assertFalse(trial.checkIn(name, ids.getValue("Admin"), slot))
            assertTrue(trial.failure()!!.contains(name))
        }
    }

    @Test
    @DisplayName("窗口内离场或快照缺人都不能释放，退了再进也无法补救")
    fun prematureExit() {
        players.indices.forEach(::arrive)
        assertFalse(window.quit("Target", ids.getValue("Target")))
        assertFalse(window.join("Target", ids.getValue("Target")))
        ns += duration
        assertTrue(window.release(ids.values.toSet()).isEmpty())
        assertEquals("Target 提前离场", window.failure())
        val trial = MultiBotWindow(players, null) { ns }
        ids.forEach { (name, id) ->
            trial.join(name, id)
            trial.checkIn(name, id, 1)
        }
        ns += duration
        assertTrue(trial.release(ids.values.drop(1).toSet()).isEmpty())
        assertEquals("窗口内提前离场 [Admin]", trial.failure())
    }

    @Test
    @DisplayName("旧同质名单默认槽一，释放后漏掉一个退出仍然失败")
    fun missingQuit() {
        val trial = MultiBotWindow(players, null) { ns }
        ids.forEach { (name, id) ->
            trial.join(name, id)
            trial.checkIn(name, id, 1)
        }
        ns += duration
        assertEquals(ids, trial.release(ids.values.toSet()))
        players.take(2).forEach { assertFalse(trial.quit(it, ids.getValue(it))) }
        trial.deadline()
        assertEquals("未离场 [Observer]", trial.failure())
    }
}
