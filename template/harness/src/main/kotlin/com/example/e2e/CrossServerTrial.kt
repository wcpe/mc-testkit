package com.example.e2e

import java.util.UUID

/** 两个后端各自验证真实的加入、槽位和离场。两服按同一离线身份独立校验，不保存玩家标识。 */
internal class CrossServerTrial(val node: String) {
    private val visits = when (node) {
        "hub" -> listOf(1, 3, 5)
        "game" -> listOf(2, 4)
        else -> error("未声明的跨服后端")
    }
    private val expected = UUID.nameUUIDFromBytes("OfflinePlayer:KitTraveler".toByteArray())
    private var completed = 0
    private var online = false
    private var checked = false
    private var routing = false

    @Synchronized
    fun arrive(id: UUID): Int {
        check(id == expected && !online && completed < visits.size) { "跨服玩家身份不符或重复加入" }
        online = true
        return visits[completed]
    }

    @Synchronized
    fun verify(id: UUID, visit: Int?, slot: Int): Int {
        check(id == expected && online && !checked && visit == visits[completed] && slot == visit) {
            "跨服身份、访问轮次或实际选中槽不符"
        }
        checked = true
        return slot
    }

    @Synchronized
    fun route(id: UUID, target: String) {
        val destination = if (node == "hub") "game" else "hub"
        check(id == expected && online && checked && !routing && visits[completed] < 5 && target == destination) {
            "切换目标、身份或本服动作未通过核对"
        }
        routing = true
    }

    @Synchronized
    fun depart(id: UUID): Boolean {
        check(id == expected && online && checked && (routing || visits[completed] == 5)) {
            "未完成本轮操作或未请求切服即离场"
        }
        online = false
        checked = false
        routing = false
        completed++
        return completed == visits.size
    }

    fun facts() = mapOf(
        // 兼容按原模板字段读取后端身份的消费者。
        "backendName" to node,
        "backend" to node,
        "sameIdentity" to "true",
        "visits" to visits.joinToString(","),
        "departures" to completed.toString(),
        "verifiedSlots" to completed.toString(),
    )
}
