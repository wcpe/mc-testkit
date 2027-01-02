package top.wcpe.mc.testkit.dsl

import java.io.Serializable

/** 默认检查玩家窗口 0。显式选择活动容器后，槽位约束只作用于同一份容器快照。 */
class McbotInventory internal constructor() : Serializable {
    internal val slots = mutableMapOf<Int, ExpectedStack>()
    internal var selected: Int? = null
    internal var cursor: ExpectedStack? = null
    internal var complete = false
    internal var container = false

    /** 从本轮玩家快照取得当前非零窗口号，再查询同一连接的容器内容。 */
    fun openWindow() {
        require(!container && selected == null) { "活动容器不能重复声明或混用玩家快捷栏选择" }
        container = true
        complete = true
    }

    /** 等待服务端全量同步，避免将尚未同步的槽位视为空。 */
    fun synced() {
        complete = true
    }

    /** 服务端确认的选中快捷栏序号，范围为 0 至 8。 */
    fun selectedSlot(slot: Int) {
        require(!container && slot in 0..8 && selected == null) { "选中槽须为 0 至 8 且只能声明一次" }
        selected = slot
    }

    /** 数量为零表示已确认空槽。可选物品编号使用目标协议的数字编号。 */
    fun slot(index: Int, count: Int, itemId: Int? = null) {
        val capacity = if (container) 1024 else 46
        require(index in 0 until capacity && index !in slots) { "窗口槽号重复或越界" }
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
