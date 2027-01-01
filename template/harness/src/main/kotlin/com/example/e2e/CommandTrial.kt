package com.example.e2e

import java.util.UUID

/**
 * 每轮只允许计划中的身份各执行一次业务。分别核对插件消息来源、控制台实际调用和玩家状态，
 * 不依赖命令回执文本或客户端发来的结论。调用点在玩家线程与全局调度器之间共享。
 */
internal class CommandTrial(private val permissions: Boolean) {
    private val expected = if (permissions) setOf("KitAdmin", "KitGuest") else setOf("KitDemo")
    private val players = mutableMapOf<String, Record>()
    private val operations = listOf("open", "grant", "spend")

    private class Record(val id: UUID) {
        val requests = mutableSetOf<String>()
        var executed = 0
        var balance = 0
        var allowed: Boolean? = null
        var left = false
    }

    @Synchronized
    fun join(name: String, id: UUID, op: Boolean) {
        check(name in expected && name !in players && op == (name == "KitAdmin")) { "角色或初始权限不符" }
        players[name] = Record(id)
    }

    private fun live(name: String, id: UUID? = null): Record {
        val record = players[name]
        check(record != null && !record.left && (id == null || record.id == id)) { "角色不符或连接已经结束" }
        return record
    }

    @Synchronized
    fun request(name: String, id: UUID, request: String?, command: String?, authorized: Boolean) {
        val record = live(name, id)
        val step = operations.getOrNull(record.requests.size)
        check(authorized && !request.isNullOrBlank() && step != null && command == "kitcontrol $name $step") {
            "控制台请求身份或次序不符"
        }
        check(record.requests.add(request)) { "控制台请求编号重复" }
    }

    @Synchronized
    fun execute(name: String, step: String): Int {
        val record = live(name)
        check(operations.getOrNull(record.executed) == step) { "控制台执行重复或乱序" }
        when (step) {
            "open" -> record.balance = 0
            "grant" -> record.balance += 5
            "spend" -> record.balance -= 2
        }
        record.executed++
        return record.balance
    }

    @Synchronized
    fun checkPlayer(name: String, id: UUID, op: Boolean, allowed: Boolean) {
        val record = live(name, id)
        check(permissions && record.allowed == null && record.executed == 3 && op == (name == "KitAdmin") && allowed == op) {
            "玩家命令缺少前置动作、重复执行或权限结果不符"
        }
        record.allowed = allowed
    }

    @Synchronized
    fun quit(name: String, id: UUID, slot: Int): Boolean {
        val record = live(name, id)
        check(record.executed == 3 && record.requests.size == 3 && record.balance == 3) { "本轮授权请求或实际执行记录不完整" }
        if (permissions) {
            check(record.allowed == (name == "KitAdmin") && slot == if (name == "KitAdmin") 6 else 0) {
                "未观察到预期的玩家命令权限和槽位效果"
            }
        }
        record.left = true
        return players.keys == expected && players.values.all { it.left }
    }
}
