package top.wcpe.mc.testkit.bot.mcbot.ipc

import top.wcpe.mc.testkit.dsl.ExpectedStack
import top.wcpe.mc.testkit.dsl.McbotInventory
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** 只合并变更通知，不合并槽值。每次被唤醒都读取整份权威快照，丢帧时也能恢复。 */
internal class McbotInventoryStream(
    override val id: String,
    override val generation: Long,
    override val round: Long,
    override val subscription: String,
) : McbotStream {
    override val category = "inventory"
    private val wake = ArrayBlockingQueue<Unit>(1)

    @Volatile private var failure: IllegalStateException? = null

    @Volatile private var revision = -1L

    override fun matches(event: McbotFrame): Boolean =
        event["id"] == id && event["generation"] == generation && event["subscription_id"] == subscription &&
            event["category"] == category && ("spawn_round" !in event || event["spawn_round"] == round)

    override fun receive(event: McbotFrame) {
        if (failure != null || !matches(event)) return
        val inventory = event["inventory"] as? Map<*, *> ?: return
        val next = inventory["revision"] as? Long ?: return
        if (next <= revision) return
        revision = next
        if (inventory["kind"] == "reset") return close()
        wake.offer(Unit)
    }

    fun close() = close(IllegalStateException("背包订阅已失效"))

    override fun close(cause: IllegalStateException) {
        if (failure != null) return
        failure = cause
        wake.offer(Unit)
    }

    fun current(snapshot: InventorySnapshot): Boolean {
        failure?.let { throw it }
        return snapshot.revision >= revision
    }

    /** 收到变更或到达补查间隔时才需要重读。总时限先到时，调用方直接退订。 */
    fun awaitChange(remainingNanos: Long): Boolean {
        failure?.let { throw it }
        // 保留不足一毫秒的尾数，避免提前唤醒并在退订前多发一次查询。
        val interval = TimeUnit.MILLISECONDS.toNanos(500L)
        val changed = wake.poll(minOf(remainingNanos, interval), TimeUnit.NANOSECONDS)
        failure?.let { throw it }
        return changed != null || remainingNanos > interval
    }
}

internal class InventoryStack(private val status: String, val count: Long, val itemId: Long?) {
    fun matches(expected: ExpectedStack): Boolean =
        if (expected.count == 0) {
            status == "empty"
        } else {
            status == "item" && count == expected.count.toLong() && (expected.itemId == null || expected.itemId.toLong() == itemId)
        }
}

internal class InventorySnapshot(
    val window: Long,
    val revision: Long,
    val complete: Boolean,
    val selected: Long?,
    val cursor: InventoryStack,
    val slots: Map<Int, InventoryStack>,
) {
    fun matches(expected: McbotInventory): Boolean =
        (!expected.complete || complete) &&
            (expected.selected == null || expected.selected?.toLong() == selected) &&
            expected.cursor?.let { cursor.matches(it) } != false &&
            expected.slots.all { (index, item) -> slots[index]?.matches(item) == true }
}

private fun stack(raw: Any?): InventoryStack {
    val item = raw as? Map<*, *> ?: error("背包物品缺失")
    val status = item["status"] as? String ?: error("背包物品状态缺失")
    val count = item["count"] as? Long ?: 0L
    val id = item["item_id"] as? Long
    check(
        when (status) {
            "unknown", "empty" -> count == 0L && id == null
            "item" -> count in 1L..Int.MAX_VALUE.toLong() && id != null && id in 0L..Int.MAX_VALUE.toLong()
            "unknown_item" -> count >= 0
            else -> false
        },
    ) { "背包物品字段无效" }
    return InventoryStack(status, count, id)
}

internal fun McbotFrame.inventorySnapshot(window: Long = 0): InventorySnapshot {
    val data = this["inventory"] as? Map<*, *> ?: error("背包快照缺失")
    check(data["kind"] == "snapshot" && data["window_id"] == window) { "背包快照窗口不符" }
    if (window != 0L) check(data["active_window_id"] == window) { "活动窗口已经变化" }
    val revision = data["revision"] as? Long ?: error("背包缺少修订号")
    val selected = data["selected_slot"] as? Long
    check(revision >= 0 && (selected == null || selected in 0L..8L)) { "背包修订号或快捷栏无效" }
    val slots = mutableMapOf<Int, InventoryStack>()
    val entries = (data["slots"] as? List<*>).orEmpty()
    val capacity = if (window == 0L) 46 else 1024
    check(entries.size <= capacity) { "窗口槽位过多" }
    for (entry in entries) {
        val value = entry as? Map<*, *> ?: error("背包槽位格式无效")
        val index = value["slot"] as? Long ?: error("背包槽号缺失")
        check(index >= 0 && index < capacity && index.toInt() !in slots) { "背包槽号重复或越界" }
        slots[index.toInt()] = stack(value["item"])
    }
    return InventorySnapshot(
        window,
        revision,
        data["complete"] as? Boolean ?: error("背包缺少同步标识"),
        selected,
        stack(data["cursor"]),
        slots,
    )
}
