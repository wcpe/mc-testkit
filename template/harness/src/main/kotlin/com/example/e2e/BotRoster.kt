package com.example.e2e

import java.util.UUID

/**
 * 名单来自编排下发的本轮机器人用户名。入服可能在不同区域线程，压测聊天又是异步事件，
 * 在同一把锁内核对身份、记录上报和保留首个错误，写结果和调度均在锁外。
 */
internal class BotRoster(private val planned: List<String>, private val stress: Boolean) {
    private var expected = emptySet<String>()
    private val joined = mutableMapOf<String, UUID>()
    private val reports = mutableMapOf<String, String>()
    private var failure: String? = null

    @Synchronized
    fun join(name: String, uuid: UUID): String? {
        if (joined.isEmpty()) {
            if (planned.isEmpty() || planned.any { it.isBlank() } || planned.distinctBy { it.lowercase() }.size != planned.size) {
                return reject("本轮机器人名单缺失或重复")
            }
            if (!stress && planned.size < 2) return reject("多角色场景至少需要两个不同的机器人")
            // 各后端收到全服名单。以本服首个已登记玩家的 _s<服序号>_<序号> 确定组，后端声明名可以任意。
            expected = if (stress) {
                val group = stressGroup(name) ?: return reject("压测玩家名不含服序号")
                planned.filter { stressGroup(it) == group }.toSet()
            } else {
                planned.toSet()
            }
        }
        if (name !in expected) return reject("玩家 $name 不在本服本轮名单中")
        if (name in joined || uuid in joined.values) return reject("玩家 $name 重复入服或身份重复")
        joined[name] = uuid
        return null
    }

    @Synchronized
    fun report(name: String, uuid: UUID, summary: String): String? {
        if (joined[name] != uuid) return reject("压测上报身份与入服记录不一致")
        if (name in reports) return reject("玩家 $name 重复上报")
        if (!validSummary(summary)) return reject("玩家 $name 的压测汇总格式或计数错误")
        reports[name] = summary
        return null
    }

    @Synchronized
    fun allReported(): Boolean = expected.isNotEmpty() && reports.keys == expected

    @Synchronized
    fun problem(online: Set<UUID>): String? = when {
        failure != null -> failure
        expected.isEmpty() || joined.keys != expected -> "本轮机器人未到齐，缺少 ${expected - joined.keys}"
        !online.containsAll(joined.values) -> "本轮机器人已提前离场"
        stress && reports.keys != expected -> "压测汇总缺报，缺少 ${expected - reports.keys}"
        else -> null
    }

    @Synchronized
    fun names() = joined.keys.toSortedSet()

    @Synchronized
    fun summaries() = reports.toSortedMap()

    private fun reject(message: String): String {
        if (failure == null) failure = message
        return message
    }

    private fun stressGroup(name: String) = stressName.matchEntire(name)?.groupValues?.get(1)

    /** 只认示例驱动发送的整数计数及扁平分桶，拒绝空跑、重复桶、溢出以及错误合计。 */
    private fun validSummary(summary: String): Boolean {
        val fields = summaryFormat.matchEntire(summary)?.groupValues ?: return false
        val ok = fields[1].toIntOrNull() ?: return false
        val err = fields[2].toIntOrNull() ?: return false
        if (ok == 0 && err == 0) return false
        if (fields[3].isEmpty()) return err == 0
        val seen = mutableSetOf<String>()
        var total = 0L
        for (bucket in fields[3].split(',')) {
            val pair = bucketFormat.matchEntire(bucket)?.groupValues ?: return false
            if (!seen.add(pair[1])) return false
            total += pair[2].toIntOrNull() ?: return false
        }
        return total == err.toLong()
    }

    private companion object {
        val stressName = Regex("""(.+_s[1-9][0-9]*)_[1-9][0-9]*""")
        val summaryFormat = Regex("""ok=(0|[1-9][0-9]*),err=(0|[1-9][0-9]*),buckets=\{(.*)}""")
        val bucketFormat = Regex(""""([A-Za-z0-9_-]+)":(0|[1-9][0-9]*)""")
    }
}
