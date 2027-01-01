package com.example.e2e

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CommandTrialTest {
    private val admin = UUID.randomUUID()
    private val guest = UUID.randomUUID()
    private val trial = CommandTrial(true).apply {
        join("KitAdmin", admin, true)
        join("KitGuest", guest, false)
    }

    private fun runBatch(player: String, id: UUID) {
        for ((index, step) in listOf("open", "grant", "spend").withIndex()) {
            trial.request(player, id, "req-$index", "kitcontrol $player $step", true)
            assertEquals(listOf(0, 5, 3)[index], trial.execute(player, step))
        }
    }

    @Test
    @DisplayName("不同角色可以使用相同编号，两人的权限和离场效果全部符合才通过")
    fun independentIdenticalIds() {
        runBatch("KitAdmin", admin)
        runBatch("KitGuest", guest)
        trial.checkPlayer("KitAdmin", admin, true, true)
        trial.checkPlayer("KitGuest", guest, false, false)
        assertFalse(trial.quit("KitGuest", guest, 0))
        assertTrue(trial.quit("KitAdmin", admin, 6))
        assertFailsWith<IllegalStateException> { trial.execute("KitAdmin", "open") }
    }

    @Test
    @DisplayName("缺授权、错误身份、跨角色请求、重复请求和乱序执行都被拒绝")
    fun rejectsWrongRequests() {
        val action = "kitcontrol KitAdmin open"
        assertFailsWith<IllegalStateException> { trial.request("KitAdmin", guest, "a", action, true) }
        assertFailsWith<IllegalStateException> { trial.request("KitAdmin", admin, "a", action, false) }
        assertFailsWith<IllegalStateException> { trial.request("KitGuest", guest, "a", action, true) }
        assertFailsWith<IllegalStateException> { trial.execute("KitAdmin", "spend") }
        trial.request("KitAdmin", admin, "a", action, true)
        assertFailsWith<IllegalStateException> { trial.request("KitAdmin", admin, "a", "kitcontrol KitAdmin grant", true) }
        assertFailsWith<IllegalStateException> { trial.quit("KitAdmin", admin, 6) }
    }

    @Test
    @DisplayName("只有执行结果、缺少玩家操作、伪造权限或槽位不符均不能判定成功")
    fun requiresIndependentEvidence() {
        for (step in listOf("open", "grant", "spend")) trial.execute("KitAdmin", step)
        assertFailsWith<IllegalStateException> { trial.quit("KitAdmin", admin, 6) }
        runBatch("KitGuest", guest)
        assertFailsWith<IllegalStateException> { trial.quit("KitGuest", guest, 0) }
        assertFailsWith<IllegalStateException> { trial.checkPlayer("KitGuest", guest, false, true) }
        trial.checkPlayer("KitGuest", guest, false, false)
        assertFailsWith<IllegalStateException> { trial.quit("KitGuest", guest, 6) }
    }
}
