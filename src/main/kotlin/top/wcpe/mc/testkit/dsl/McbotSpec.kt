package top.wcpe.mc.testkit.dsl

import top.wcpe.mc.testkit.bot.BotConnectionDefaults
import java.io.File
import java.io.Serializable

/** 消息来源须明确，动作栏的同文提示不能当作系统通知。 */
enum class McbotMessageKind(internal val wire: String) {
    SYSTEM("system"),
    CHAT("chat"),
    ACTION_BAR("action_bar"),
}

/** 直连场景的原生机器人声明。只存放可序列化数据，任务执行时才接触进程。 */
@McTestkitDsl
class McbotSpec : Serializable {
    /** 固定版本用于下载和本地覆盖校验。 */
    var version: String = "v0.35.0"

    /** 省略时按平台从对应发行版获取。 */
    var executable: File? = null

    /** 默认保持在线直到场景结束；指定时，最后一个动作后等待这段时间再主动离场。 */
    var disconnectAfterMs: Long? = null

    private val steps = mutableListOf<McbotStep>()
    internal val actions: List<McbotStep> get() = steps.toList()

    internal var spawnTimeoutMs: Long? = null
        private set

    /** 可选，限定从首次尝试连接到本轮首次出生的总时限。始终等出生后才执行步骤。 */
    fun waitSpawn(timeoutMs: Long = 60_000L) {
        require(steps.isEmpty() && spawnTimeoutMs == null) { "waitSpawn 只能在首个步骤前声明一次" }
        spawnTimeoutMs = checkedTimeout(timeoutMs)
    }

    /** 只接受本场景的完整系统就绪标记，场景名由编排器提供。 */
    fun waitReady(timeoutMs: Long = BotConnectionDefaults.READY_TIMEOUT_MS.toLong()) {
        steps.add(McbotStep.WaitReady(checkedTimeout(timeoutMs)))
    }

    /** 等待指定来源的字面消息。默认匹配全文，可明确选择子串匹配。 */
    fun waitMessage(
        text: String,
        timeoutMs: Long = 10_000L,
        kind: McbotMessageKind = McbotMessageKind.SYSTEM,
        contains: Boolean = false,
    ) {
        require(text.toByteArray().size in 1..1024 && text.isNotBlank()) { "mcbot 匹配文本须非空且不超过 1024 个 UTF-8 字节" }
        steps.add(McbotStep.WaitMessage(text, kind, contains, checkedTimeout(timeoutMs)))
    }

    private fun checkedTimeout(value: Long): Long {
        require(value in 1L..86_400_000L) { "mcbot 等待时限须为 1 至 86400000 毫秒" }
        return value
    }

    /** 请求切换快捷栏，最终槽位由服务端确认。 */
    fun switchItem(slot: Int) {
        require(slot in 0..8) { "mcbot 快捷栏槽位必须为 0 至 8" }
        steps.add(McbotStep.SwitchItem(slot))
    }

    /** 以玩家身份执行命令，不能在这里传入控制通道凭据。 */
    fun command(text: String) {
        val command = text.removePrefix("/")
        require(command.isNotBlank() && !command.startsWith('/') && command.none { it == '\r' || it == '\n' || it == '\u0000' }) {
            "mcbot 玩家命令必须是非空单行文本"
        }
        steps.add(McbotStep.Command(command))
    }
}

internal sealed interface McbotStep : Serializable {
    sealed class Wait(val timeoutMs: Long) : McbotStep
    class WaitReady(timeoutMs: Long) : Wait(timeoutMs)
    class WaitMessage(val text: String, val kind: McbotMessageKind, val contains: Boolean, timeoutMs: Long) : Wait(timeoutMs)
    class SwitchItem(val slot: Int) : McbotStep
    class Command(val text: String) : McbotStep
}
