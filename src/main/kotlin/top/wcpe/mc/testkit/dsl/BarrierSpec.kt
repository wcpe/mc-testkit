package top.wcpe.mc.testkit.dsl

import java.io.Serializable

/** 场景级并行参与者屏障声明。只保存角色名和超时配置，不持有执行期资源。 */
@McTestkitDsl
class BarrierSpec internal constructor(val name: String) : Serializable {
    private val mutableParticipants = linkedSetOf<String>()

    /** 屏障必须由这些角色在同一轮到达。角色名应与 BotProcessPlanner 展开的 key 一致。 */
    fun participants(vararg roles: String) {
        roles.forEach { role ->
            require(role.isNotBlank() && role.length <= 128 && role.all { it.isLetterOrDigit() || it in "._-" }) {
                "屏障 $name 的参与者标识无效"
            }
            require(mutableParticipants.add(role)) { "屏障 $name 的参与者 $role 重复" }
        }
    }

    /** 单轮等待的上限毫秒数。 */
    var timeoutMs: Long = 60_000L
        set(value) {
            require(value in 1L..86_400_000L) { "屏障 $name 的时限须为 1 至 86400000 毫秒" }
            field = value
        }

    internal val participantNames: Set<String> get() = mutableParticipants.toSet()

    internal fun validate() {
        require(mutableParticipants.size >= 2) { "屏障 $name 至少需要两个参与者" }
    }
}
