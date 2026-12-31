package com.example.e2e

import java.util.UUID
import java.util.concurrent.TimeUnit

/** 所有状态迁移在同一把锁内完成，避免 Folia 上的退出事件与窗口释放相互越过。 */
internal class MultiBotWindow(
    planned: List<String>,
    slots: String?,
    private val clock: () -> Long = System::nanoTime,
) {
    private val expected = expectedSlots(planned, slots)
    private val joined = mutableMapOf<String, UUID>()
    private val checked = mutableMapOf<String, Int>()
    private val departed = mutableSetOf<String>()
    private var start: Long? = null
    private var elapsedMs: Long? = null
    private var error: String? = null

    @Synchronized
    fun join(name: String, id: UUID): Boolean {
        if (error != null) return false
        if (name !in expected) return reject("$name 不在本轮名单中")
        if (name in joined || id in joined.values) return reject("$name 重复入服或身份重复")
        joined[name] = id
        return true
    }

    /** 只读取命令发送者的服务端槽位。返回 true 的最后一人才启动共同在线计时。 */
    @Synchronized
    fun checkIn(name: String, id: UUID, slot: Int): Boolean {
        if (error != null) return false
        if (joined[name] != id) return reject("$name 报到身份不符")
        if (name in checked) return reject("$name 重复报到")
        if (slot != expected[name]) return reject("$name 槽位错误，期望 ${expected[name]}，实际 $slot")
        checked[name] = slot
        if (checked.keys != expected.keys) return false
        start = clock()
        return true
    }

    /** tick 可能追赶，必须同时满足真实时长和完整在线名单。 */
    @Synchronized
    fun release(online: Set<UUID>): Map<String, UUID> {
        val since = start ?: return emptyMap()
        if (error != null || elapsedMs != null) return emptyMap()
        val missing = joined.filterValues { it !in online }.keys
        if (missing.isNotEmpty()) reject("窗口内提前离场 $missing")
        val elapsed = TimeUnit.NANOSECONDS.toMillis(clock() - since)
        if (error != null || elapsed < WINDOW_MS) return emptyMap()
        elapsedMs = elapsed
        return joined.toMap()
    }

    @Synchronized
    fun quit(name: String, id: UUID): Boolean {
        if (joined[name] != id || !departed.add(name)) return reject("$name 离场身份错误或重复离场")
        if (elapsedMs == null) return reject("$name 提前离场")
        return error == null && departed == expected.keys
    }

    @Synchronized
    fun deadline() {
        when {
            joined.keys != expected.keys -> reject("缺席 ${expected.keys - joined.keys}")
            checked.keys != expected.keys -> reject("未报到 ${expected.keys - checked.keys}")
            elapsedMs == null -> reject("共同在线窗口超时")
            departed != expected.keys -> reject("未离场 ${expected.keys - departed}")
        }
    }

    @Synchronized
    fun failure() = error

    @Synchronized
    fun details() = mapOf(
        "count" to joined.size.toString(),
        "expectedBots" to expected.keys.sorted().joinToString(","),
        "joinedBots" to joined.keys.sorted().joinToString(","),
        "actions" to checked.toSortedMap().entries.joinToString(",") { "${it.key}:${it.value}" },
        "onlineMs" to elapsedMs?.toString().orEmpty(),
        "departedBots" to departed.sorted().joinToString(","),
    )

    private fun reject(message: String): Boolean {
        if (error == null) error = message
        return false
    }

    companion object {
        const val WINDOW_MS = 15_000L

        /** 旧 count 模板默认统一切到槽 1。显式计划独立于成功启动的进程数。 */
        private fun expectedSlots(planned: List<String>, slots: String?): Map<String, Int> {
            val entries = slots?.split(',')?.map {
                val parts = it.split('=')
                require(parts.size == 2 && parts[1].toIntOrNull() in 1..8) { "多角色槽位须为 1 到 8" }
                parts[0] to parts[1].toInt()
            } ?: planned.map { it to 1 }
            val names = entries.map { it.first }
            require(planned.isNotEmpty() && names.size >= 2 && names.all { it.isNotBlank() } &&
                names.distinctBy { it.lowercase() }.size == names.size &&
                planned.distinctBy { it.lowercase() }.size == planned.size && planned.all { it in names }
            ) { "多角色名单缺失、重复或与本轮计划不符" }
            return entries.toMap()
        }
    }
}
