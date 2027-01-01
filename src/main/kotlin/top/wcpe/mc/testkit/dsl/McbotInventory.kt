package top.wcpe.mc.testkit.dsl

import java.io.Serializable

/** 以玩家窗口 0 的编号声明同一份快照上必须同时成立的条件。 */
class McbotInventory internal constructor() : Serializable {
    internal val slots = mutableMapOf<Int, ExpectedStack>()
    internal var selected: Int? = null
    internal var cursor: ExpectedStack? = null
    internal var complete = false

    /** 等待服务端全量同步，避免将尚未同步的槽位视为空。 */
    fun synced() {
        complete = true
    }

    /** 服务端确认的选中快捷栏序号，范围为 0 至 8。 */
    fun selectedSlot(slot: Int) {
        require(slot in 0..8 && selected == null) { "选中槽须为 0 至 8 且只能声明一次" }
        selected = slot
    }

    /** 数量为零表示已确认空槽。可选物品编号使用目标协议的数字编号。 */
    fun slot(index: Int, count: Int, itemId: Int? = null) {
        require(index in 0..45 && index !in slots) { "玩家窗口槽号须为 0 至 45 且不能重复" }
        slots[index] = ExpectedStack(count, itemId)
    }

    /** 光标与背包分别计数。 */
    fun cursor(count: Int, itemId: Int? = null) {
        require(cursor == null) { "光标只能声明一次" }
        cursor = ExpectedStack(count, itemId)
    }

    internal fun validate() {
        require(complete || selected != null || cursor != null || slots.isNotEmpty()) { "至少声明一个背包条件" }
    }
}

internal class ExpectedStack(val count: Int, val itemId: Int?) : Serializable {
    init {
        require(count >= 0 && (itemId == null || itemId >= 0 && count > 0)) { "物品编号或数量无效" }
    }
}
