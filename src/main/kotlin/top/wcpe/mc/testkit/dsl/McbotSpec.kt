package top.wcpe.mc.testkit.dsl

import top.wcpe.mc.testkit.bot.BotConnectionDefaults
import java.io.File
import java.io.Serializable
import java.util.concurrent.CancellationException

private const val SPAWN_TIMEOUT_MS = 60_000L
private const val ACTION_TIMEOUT_MS = 10_000L
private const val MAX_TIMEOUT_MS = 86_400_000L
private val readyTimeoutMs = BotConnectionDefaults.READY_TIMEOUT_MS.toLong()

/** 消息来源须明确，动作栏的同文提示不能当作系统通知。 */
enum class McbotMessageKind(internal val wire: String) {
    SYSTEM("system"),
    CHAT("chat"),
    ACTION_BAR("action_bar"),
}

/** 原生角色的故障策略。只有明确标为可隔离的角色可以在故障后让同伴继续。 */
enum class McbotFailurePolicy {
    FAIL_FAST,
    ISOLATE,
}

/** 直连场景的原生机器人声明。只存放可序列化数据，任务执行时才接触进程。 */
@McTestkitDsl
class McbotSpec : Serializable {
    /** 仅隔离已交付连接的局部故障，不改变屏障参与者、场景时限或服务端判据。 */
    var failurePolicy: McbotFailurePolicy = McbotFailurePolicy.FAIL_FAST

    /** 固定版本用于下载和本地覆盖校验。 */
    var version: String = "v0.37.0"

    /** 省略时按平台从对应发行版获取。 */
    var executable: File? = null

    /** 默认保持在线直到场景结束；指定时，最后一个动作后等待这段时间再主动离场。 */
    var disconnectAfterMs: Long? = null

    private val steps = mutableListOf<McbotStep>()
    internal val actions: List<McbotStep> get() = steps.toList()

    internal var spawnTimeoutMs: Long? = null
        private set

    internal var scenarioName = "未绑定"
        private set
    internal var roleName = "匿名"
        private set

    internal fun bind(scenario: String, role: String?) {
        scenarioName = scenario
        roleName = role ?: scenario
        if (roleName.isBlank()) invalid("mcbot", "角色标识不能为空白")
    }

    /** 按声明顺序立即展开片段，不保留回调、参数表或执行资源。 */
    fun include(scenario: McbotScenario, parameters: Map<String, String> = emptyMap()) {
        try {
            val context = McbotRoleContext(this, parameters.toMap())
            with(scenario) { declare(context) }
        } catch (e: Exception) {
            // 消费方的异常可能包含参数原文。只透传本层固定文案和取消信号。
            if (e is InvalidDeclaration || e is InterruptedException || e is CancellationException) throw e
            invalid("include", "场景片段声明失败")
        }
    }

    /** 按 DSL 方法名分派参数化步骤。仅允许下列内置动作，不执行脚本或解析文件场景。 */
    fun step(action: String, argument: String? = null, timeoutMs: Long? = null) {
        when (action) {
            "waitSpawn", "waitReady" -> {
                if (argument != null) invalid(action, "该动作不接收文本参数")
                if (action == "waitSpawn") {
                    waitSpawn(timeoutMs ?: SPAWN_TIMEOUT_MS)
                } else {
                    waitReady(timeoutMs ?: readyTimeoutMs)
                }
            }
            "waitMessage" -> waitMessage(argument.orEmpty(), timeoutMs ?: ACTION_TIMEOUT_MS)
            "command" -> command(argument.orEmpty(), timeoutMs ?: ACTION_TIMEOUT_MS)
            "switchItem" -> {
                val slot = argument?.toIntOrNull() ?: invalid(action, "快捷栏槽位必须为整数")
                switchItem(slot, timeoutMs ?: ACTION_TIMEOUT_MS)
            }
            "chat" -> chat(argument.orEmpty(), timeoutMs ?: ACTION_TIMEOUT_MS)
            "look" -> {
                val parts = argument?.split(',')?.map { it.trim() }.orEmpty()
                if (parts.size != 2) invalid(action, "look 需要 yaw,pitch")
                look(
                    parts[0].toDoubleOrNull() ?: invalid(action, "yaw 必须是数字"),
                    parts[1].toDoubleOrNull() ?: invalid(action, "pitch 必须是数字"),
                    timeoutMs ?: ACTION_TIMEOUT_MS,
                )
            }
            "moveTo" -> {
                val parts = argument?.split(',')?.map { it.trim() }.orEmpty()
                if (parts.size !in 3..4) invalid(action, "moveTo 需要 x,y,z[,radius]")
                moveTo(
                    parts[0].toDoubleOrNull() ?: invalid(action, "x 必须是数字"),
                    parts[1].toDoubleOrNull() ?: invalid(action, "y 必须是数字"),
                    parts[2].toDoubleOrNull() ?: invalid(action, "z 必须是数字"),
                    parts.getOrNull(3)?.toDoubleOrNull() ?: 0.6,
                    timeoutMs ?: ACTION_TIMEOUT_MS,
                )
            }
            "registerChannel" -> registerChannel(argument.orEmpty(), timeoutMs ?: ACTION_TIMEOUT_MS)
            "unregisterChannel" -> unregisterChannel(argument.orEmpty(), timeoutMs ?: ACTION_TIMEOUT_MS)
            "barrier", "awaitBarrier" -> awaitBarrier(argument.orEmpty(), timeoutMs ?: MAX_TIMEOUT_MS)
            else -> invalid("step", "未知动作")
        }
    }

    /** 可选，限定从首次尝试连接到本轮首次出生的总时限。始终等出生后才执行步骤。 */
    fun waitSpawn(timeoutMs: Long = SPAWN_TIMEOUT_MS) {
        if (steps.isNotEmpty() || spawnTimeoutMs != null) invalid("waitSpawn", "只能在首个步骤前声明一次")
        spawnTimeoutMs = checkedTimeout("waitSpawn", timeoutMs)
    }

    /** 只接受本场景的完整系统就绪标记，场景名由编排器提供。 */
    fun waitReady(timeoutMs: Long = readyTimeoutMs) {
        steps.add(McbotStep.WaitReady(checkedTimeout("waitReady", timeoutMs)))
    }

    /** 等待指定来源的字面消息。默认匹配全文，可明确选择子串匹配。 */
    fun waitMessage(
        text: String,
        timeoutMs: Long = ACTION_TIMEOUT_MS,
        kind: McbotMessageKind = McbotMessageKind.SYSTEM,
        contains: Boolean = false,
    ) {
        if (text.isBlank() || text.toByteArray().size > 1024) invalid("waitMessage", "匹配文本须非空且不超过 1024 个 UTF-8 字节")
        steps.add(McbotStep.WaitMessage(text, kind, contains, checkedTimeout("waitMessage", timeoutMs)))
    }

    /** 声明服务端插件消息频道。频道只允许公开的 namespaced key，不记录原始业务内容。 */
    fun registerChannel(channel: String, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        steps.add(McbotStep.RegisterChannel(validChannel(channel), checkedTimeout("registerChannel", timeoutMs)))
    }

    fun unregisterChannel(channel: String, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        steps.add(McbotStep.UnregisterChannel(validChannel(channel), checkedTimeout("unregisterChannel", timeoutMs)))
    }

    /** 发送原始插件消息。业务是否生效仍由服务端 Harness 判定。 */
    fun sendPayload(channel: String, data: ByteArray, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        val value = data.copyOf()
        require(value.size <= MAX_PAYLOAD_BYTES) { "sendPayload 数据不能超过 $MAX_PAYLOAD_BYTES 字节" }
        steps.add(McbotStep.SendPayload(validChannel(channel), value, checkedTimeout("sendPayload", timeoutMs)))
    }

    /** 等待指定频道的原始字节。传入 expected 时按字节精确匹配。 */
    fun waitPayload(channel: String, expected: ByteArray? = null, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        val value = expected?.copyOf()
        require(value == null || value.size <= MAX_PAYLOAD_BYTES) {
            "waitPayload 匹配数据不能超过 $MAX_PAYLOAD_BYTES 字节"
        }
        steps.add(McbotStep.WaitPayload(validChannel(channel), value, checkedTimeout("waitPayload", timeoutMs)))
    }

    /** 以服务端 console 身份执行一条命令，回执仍由服务端通道鉴权和判定。 */
    fun execCommand(text: String, timeoutMs: Long = ACTION_TIMEOUT_MS) = addCommand(text, timeoutMs, null)

    /** 仅在支持输出捕获的服务端使用。按原始回执匹配，日志中不保存匹配串与命令输出。 */
    fun execCommand(text: String, expectedOutput: String, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        require(expectedOutput.isNotBlank()) { "命令输出匹配串不能为空" }
        addCommand(text, timeoutMs, expectedOutput)
    }

    private fun addCommand(text: String, timeoutMs: Long, expectedOutput: String?) {
        val command = text.removePrefix("/")
        if (command.isBlank() || command.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            invalid("execCommand", "命令必须是非空单行文本")
        }
        steps.add(McbotStep.ExecCommand(command, checkedTimeout("execCommand", timeoutMs), expectedOutput))
    }

    /** 按声明顺序执行多条 console 命令，任何一条失败都会停止后续命令。 */
    fun execCommands(commands: List<String>, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        if (commands.isEmpty()) invalid("execCommands", "命令列表不能为空")
        commands.forEach { execCommand(it, timeoutMs) }
    }

    /** 等待 mcbot 从服务端收到位置校正，不以本地预测位置代替权威状态。 */
    fun waitPositionCorrection(timeoutMs: Long = ACTION_TIMEOUT_MS) {
        steps.add(McbotStep.WaitPositionCorrection(checkedTimeout("waitPositionCorrection", timeoutMs)))
    }

    /** 轮询 mcbot 的服务端权威状态快照，直到位置进入目标误差范围。 */
    fun waitStateAt(x: Double, y: Double, z: Double, radius: Double = 0.6, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        if (!listOf(x, y, z, radius).all(Double::isFinite) || radius < 0.0) {
            invalid("waitStateAt", "位置或半径无效")
        }
        steps.add(McbotStep.WaitStateAt(x, y, z, radius, checkedTimeout("waitStateAt", timeoutMs)))
    }

    /** 请求切换快捷栏，最终槽位由服务端确认。 */
    fun switchItem(slot: Int) = switchItem(slot, ACTION_TIMEOUT_MS)

    fun switchItem(slot: Int, timeoutMs: Long) {
        if (slot !in 0..8) invalid("switchItem", "快捷栏槽位必须为 0 至 8")
        steps.add(McbotStep.SwitchItem(slot, checkedTimeout("switchItem", timeoutMs)))
    }

    /** 以玩家身份执行命令，不能在这里传入控制通道凭据。 */
    fun command(text: String) = command(text, ACTION_TIMEOUT_MS)

    fun command(text: String, timeoutMs: Long) {
        val command = text.removePrefix("/")
        if (command.isBlank() || command.startsWith('/') || command.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            invalid("command", "玩家命令必须是非空单行文本")
        }
        steps.add(McbotStep.Command(command, checkedTimeout("command", timeoutMs)))
    }

    /** 发送玩家聊天消息，服务端仍按玩家身份和聊天策略判定。 */
    fun chat(text: String) = chat(text, ACTION_TIMEOUT_MS)

    fun chat(text: String, timeoutMs: Long) {
        if (text.isEmpty() || text.toByteArray().size > 256 ||
            text.any { it == '\r' || it == '\n' || it == '\u0000' }
        ) {
            invalid("chat", "聊天内容必须是非空单行文本且不超过 256 个 UTF-8 字节")
        }
        steps.add(McbotStep.Chat(text, checkedTimeout("chat", timeoutMs)))
    }

    /** 让玩家移动到目标位置。最终位置必须由服务端桩确认。 */
    fun moveTo(x: Double, y: Double, z: Double, radius: Double = 0.6, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        if (!listOf(x, y, z, radius).all(Double::isFinite) || radius !in 0.0..16.0) {
            invalid("moveTo", "位置或半径超出有效范围")
        }
        steps.add(McbotStep.MoveTo(x, y, z, radius, checkedTimeout("moveTo", timeoutMs)))
    }

    /** 设置玩家视角。 */
    fun look(yaw: Double, pitch: Double, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        if (!yaw.isFinite() || !pitch.isFinite() || pitch !in -90.0..90.0) {
            invalid("look", "视角参数超出有效范围")
        }
        steps.add(McbotStep.Look(yaw, pitch, checkedTimeout("look", timeoutMs)))
    }

    /** 等待场景级屏障。参与者身份由编排器使用展开后的 Bot key 绑定。 */
    fun awaitBarrier(name: String, timeoutMs: Long = MAX_TIMEOUT_MS) {
        if (name.isBlank() || name.length > 128 || !name.all { it.isLetterOrDigit() || it in "._-" }) {
            invalid("barrier", "屏障名称无效")
        }
        val round = steps.count { it is McbotStep.Barrier && it.name == name } + 1L
        steps.add(McbotStep.Barrier(name, round, checkedTimeout("awaitBarrier", timeoutMs)))
    }

    /** 在当前已注册频道等待指定前缀及大端实体编号。只对本轮目标执行一次主手交互。 */
    fun interactEntityFromPayload(channel: String, prefix: ByteArray, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        require(prefix.size in 1..256) { "实体目标前缀须为 1 至 256 字节" }
        steps.add(McbotStep.EntityTarget(validChannel(channel), prefix.copyOf(), checkedTimeout("interactEntityFromPayload", timeoutMs)))
    }

    /** 仅等待服务端新下发的方块变化，不用本地旧值补齐。 */
    fun waitBlockChange(x: Int, y: Int, z: Int, stateId: Int, timeoutMs: Long = ACTION_TIMEOUT_MS) {
        require(stateId >= 0) { "方块状态号须非负" }
        steps.add(McbotStep.BlockChange(x, y, z, stateId, checkedTimeout("waitBlockChange", timeoutMs)))
    }

    /** 在服务端确认死亡后请求一次重生，等待下一轮权威位置和本轮就绪消息。 */
    fun respawn(readyMessage: String, timeoutMs: Long = 60_000L) {
        if (readyMessage.isBlank() || readyMessage.toByteArray().size > 1024) invalid("respawn", "必须指定重生就绪消息")
        steps.add(McbotStep.Respawn(readyMessage, checkedTimeout("respawn", timeoutMs)))
    }

    /** 等待同代次的切服事件，再从新世界的消息历史确认目标桩就绪。 */
    fun switchServer(target: String, readyMessage: String, command: String = "server $target", timeoutMs: Long = 60_000L) {
        if (!target.matches(Regex("[a-zA-Z0-9_-]{1,64}")) || readyMessage.isBlank() || readyMessage.toByteArray().size > 1024) {
            invalid("switchServer", "必须指定有效后端和业务就绪消息")
        }
        val text = command.removePrefix("/")
        if (text.isBlank() || text.toByteArray().size > 256 || text.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            invalid("switchServer", "必须提供有效的切服命令")
        }
        steps.add(McbotStep.Transfer(target, text, readyMessage, checkedTimeout("switchServer", timeoutMs)))
    }

    /** 同身份离场，等下一代出生并重新预检，再等服务端本轮就绪。每次失败只在声明的预算内重试。 */
    fun reconnect(delayMs: Long = 30_000L, maxAttempts: Int = 2, timeoutMs: Long = 120_000L) {
        if (delayMs < 0 || delayMs >= timeoutMs || maxAttempts !in 1..10) {
            invalid("reconnect", "离场时长必须非负且小于总时限，尝试次数为 1 至 10")
        }
        steps.add(McbotStep.Reconnect(delayMs, maxAttempts, checkedTimeout("reconnect", timeoutMs)))
        waitReady()
    }

    /** 查询一次当前背包并核对条件，不等待下一次同步。 */
    fun checkInventory(timeoutMs: Long = ACTION_TIMEOUT_MS, block: McbotInventory.() -> Unit) {
        inventory(false, timeoutMs, block)
    }

    /** 先建立本连接订阅，再按增量通知重读快照，全部条件匹配后才继续。 */
    fun waitInventory(timeoutMs: Long = ACTION_TIMEOUT_MS, block: McbotInventory.() -> Unit) {
        inventory(true, timeoutMs, block)
    }

    private fun inventory(wait: Boolean, timeoutMs: Long, block: McbotInventory.() -> Unit) {
        val expected = McbotInventory().apply(block)
        expected.validate()
        val action = if (wait) "waitInventory" else "checkInventory"
        steps.add(McbotStep.Inventory(expected, wait, checkedTimeout(action, timeoutMs)))
    }

    private fun checkedTimeout(action: String, value: Long): Long {
        if (value !in 1L..MAX_TIMEOUT_MS) invalid(action, "时限须为 1 至 86400000 毫秒")
        return value
    }

    private fun validChannel(channel: String): String {
        require(
            channel.length in 3..MAX_CHANNEL_BYTES &&
                channel.matches(Regex("[a-z0-9_.-]+:[a-z0-9_./-]+")),
        ) {
            "插件频道必须是合法的 namespaced key"
        }
        return channel
    }

    private companion object {
        const val MAX_CHANNEL_BYTES = 128
        const val MAX_PAYLOAD_BYTES = 32767
    }

    internal fun invalid(action: String, reason: String): Nothing =
        throw InvalidDeclaration("${stepLocation(scenarioName, roleName, steps.size, action)} $reason")

    private class InvalidDeclaration(message: String) : IllegalArgumentException(message)
}

internal sealed interface McbotStep : Serializable {
    val timeoutMs: Long

    val action: String
        get() = when (this) {
            is EntityTarget -> "interactEntityFromPayload"
            is BlockChange -> "waitBlockChange"
            is Respawn -> "respawn"
            is Transfer -> "switchServer"
            is Reconnect -> "reconnect"
            is Inventory -> if (wait) "waitInventory" else "checkInventory"
            is WaitReady -> "waitReady"
            is WaitMessage -> "waitMessage"
            is SwitchItem -> "switchItem"
            is Command -> "command"
            is Chat -> "chat"
            is MoveTo -> "moveTo"
            is Look -> "look"
            is RegisterChannel -> "registerChannel"
            is UnregisterChannel -> "unregisterChannel"
            is SendPayload -> "sendPayload"
            is WaitPayload -> "waitPayload"
            is ExecCommand -> "execCommand"
            is WaitPositionCorrection -> "waitPositionCorrection"
            is WaitStateAt -> "waitStateAt"
            is Barrier -> "awaitBarrier"
        }

    class EntityTarget(val channel: String, val prefix: ByteArray, override val timeoutMs: Long) : McbotStep
    class BlockChange(val x: Int, val y: Int, val z: Int, val stateId: Int, override val timeoutMs: Long) : McbotStep
    class Respawn(val ready: String, override val timeoutMs: Long) : McbotStep
    class Transfer(val target: String, val command: String, val ready: String, override val timeoutMs: Long) : McbotStep
    class Reconnect(val delayMs: Long, val attempts: Int, override val timeoutMs: Long) : McbotStep
    class Inventory(val expected: McbotInventory, val wait: Boolean, override val timeoutMs: Long) : McbotStep
    sealed class Wait(override val timeoutMs: Long) : McbotStep
    class WaitReady(timeoutMs: Long) : Wait(timeoutMs)
    class WaitMessage(val text: String, val kind: McbotMessageKind, val contains: Boolean, timeoutMs: Long) : Wait(timeoutMs)
    class SwitchItem(val slot: Int, override val timeoutMs: Long = ACTION_TIMEOUT_MS) : McbotStep
    class Command(val text: String, override val timeoutMs: Long = ACTION_TIMEOUT_MS) : McbotStep
    class Chat(val text: String, override val timeoutMs: Long = ACTION_TIMEOUT_MS) : McbotStep
    class MoveTo(
        val x: Double,
        val y: Double,
        val z: Double,
        val radius: Double,
        override val timeoutMs: Long = ACTION_TIMEOUT_MS,
    ) : McbotStep
    class Look(val yaw: Double, val pitch: Double, override val timeoutMs: Long = ACTION_TIMEOUT_MS) : McbotStep
    class RegisterChannel(val channel: String, override val timeoutMs: Long = ACTION_TIMEOUT_MS) : McbotStep
    class UnregisterChannel(val channel: String, override val timeoutMs: Long = ACTION_TIMEOUT_MS) : McbotStep
    class SendPayload(
        val channel: String,
        val data: ByteArray,
        override val timeoutMs: Long = ACTION_TIMEOUT_MS,
    ) : McbotStep
    class WaitPayload(
        val channel: String,
        val expected: ByteArray?,
        override val timeoutMs: Long = ACTION_TIMEOUT_MS,
    ) : McbotStep
    class ExecCommand(
        val text: String,
        override val timeoutMs: Long = ACTION_TIMEOUT_MS,
        val expectedOutput: String? = null,
    ) : McbotStep
    class WaitPositionCorrection(override val timeoutMs: Long = ACTION_TIMEOUT_MS) : McbotStep
    class WaitStateAt(
        val x: Double,
        val y: Double,
        val z: Double,
        val radius: Double,
        override val timeoutMs: Long = ACTION_TIMEOUT_MS,
    ) : McbotStep
    class Barrier(val name: String, val round: Long, override val timeoutMs: Long) : McbotStep
}
