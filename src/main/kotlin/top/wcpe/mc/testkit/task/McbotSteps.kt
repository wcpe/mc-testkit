package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotClient
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotMatch
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPayloads
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotSession
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotTelemetryEvent
import top.wcpe.mc.testkit.contract.McTestkitControlProtocol
import top.wcpe.mc.testkit.dsl.McbotStep
import top.wcpe.mc.testkit.dsl.stepLocation
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val CONTROL_TIMEOUT_MS = 10_000L

/** 执行期独占本轮订阅和消费游标，不把会话状态带入 Gradle 配置缓存。 */
internal class McbotSteps(
    private val client: McbotClient,
    private val scenario: String,
    private val actions: List<McbotStep>,
    private val barriers: ScenarioBarrierRegistry = ScenarioBarrierRegistry(emptyList()),
    private val commandToken: String = "",
    private val remaining: () -> Long,
) {
    private val firstWait = actions.indexOfFirst { it is McbotStep.Wait }
    val needsMessages = firstWait >= 0

    private fun timeout(limit: Long = CONTROL_TIMEOUT_MS): Long {
        val budget = minOf(remaining(), limit)
        if (budget <= 0) throw TimeoutException("mcbot 动作已超时")
        return budget
    }

    // 屏障只协调本地线程，回复可能在同伴尚未到齐时到达。游标必须取自动作之前。
    private fun followedByMessage(index: Int): Boolean {
        var next = index + 1
        while (actions.getOrNull(next) is McbotStep.Barrier) next++
        return actions.getOrNull(next) is McbotStep.WaitMessage
    }

    private inline fun <T> atStep(id: String, index: Int, block: () -> T): T {
        try {
            return block()
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            val location = stepLocation(scenario, id, index, actions[index].action)
            throw GradleException("$location 失败", e)
        }
    }

    fun execute(session: McbotSession, info: (String) -> Unit) {
        val id = session.id
        val stream = if (needsMessages) atStep(id, firstWait) { client.subscribeMessages(id, timeout(), owner = session) } else null
        val payloadStreams = mutableMapOf<String, McbotPayloads>()
        val telemetryStreams = mutableMapOf<String, top.wcpe.mc.testkit.bot.mcbot.ipc.McbotTelemetry>()
        val registeredChannels = linkedSetOf<String>()

        // 频道声明可能令服务端立即推送消息。先拿到本地订阅的确认，声明失败也要回收订阅。
        fun register(channel: String, budget: () -> Long): McbotPayloads {
            check(channel !in payloadStreams) { "插件频道已注册" }
            val listener = client.subscribePayload(id, channel, budget(), session)
            payloadStreams[channel] = listener
            client.registerChannel(id, channel, budget(), session)
            registeredChannels.add(channel)
            return listener
        }
        fun blockStream(limit: Long) = telemetryStreams.getOrPut("block_change") {
            client.subscribeTelemetry(id, "block_change", timeout(limit), session)
        }
        var cursor = 0L
        var failure: Throwable? = null
        try {
            actions.forEachIndexed { index, step ->
                atStep(id, index) {
                    payloadStreams.values.forEach { it.checkOverflow() }
                    // 取游标与随后发出的动作共用一个步骤时限，不能复用动作前的旧回复。
                    var limit = step.timeoutMs
                    if (stream != null && step !is McbotStep.Wait && step !is McbotStep.Barrier && followedByMessage(index)) {
                        val start = System.nanoTime()
                        cursor = maxOf(cursor, client.messageCursor(stream, timeout(minOf(limit, CONTROL_TIMEOUT_MS))))
                        limit -= TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                    }
                    val started = System.nanoTime()
                    fun budget(): Long = timeout(limit - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    // 方块遥测无历史回看。把相邻触发动作与等待配对，先订阅再发命令。
                    if (actions.getOrNull(index + 1) is McbotStep.BlockChange && step is McbotStep.Command) {
                        blockStream(budget())
                    }
                    when (step) {
                        is McbotStep.EntityTarget -> {
                            val targets = payloadStreams[step.channel] ?: error("实体目标频道尚未注册")
                            val entityId = targets.awaitTarget(budget(), step.prefix)
                            client.interactEntity(session, targets, entityId, budget())
                        }
                        is McbotStep.BlockChange -> {
                            val changes = blockStream(budget())
                            while (true) {
                                val event = changes.await(budget()) as McbotTelemetryEvent.BlockChange
                                if (event.x == step.x.toLong() && event.y == step.y.toLong() && event.z == step.z.toLong() &&
                                    event.stateId == step.stateId.toLong()
                                ) {
                                    break
                                }
                            }
                            client.unsubscribe(changes, budget())
                            telemetryStreams.remove("block_change")
                        }
                        is McbotStep.Respawn -> error("重生步骤应由角色控制器更新世界")
                        is McbotStep.Transfer -> error("切服步骤应由角色控制器切换世界")
                        is McbotStep.Reconnect -> error("离场步骤应由角色控制器切换会话")
                        is McbotStep.Inventory -> {
                            val snapshot = client.inventory(session, step.expected, step.wait, budget())
                            if (step.expected.container) {
                                info("mcbot 角色 $id 窗口已同步 window=${snapshot.window} generation=${session.generation} round=${session.lifecycle.round}")
                            }
                        }
                        is McbotStep.SwitchItem -> client.switchItem(id, step.slot, timeout(limit), stream, session)
                        is McbotStep.Command -> client.command(id, step.text, budget(), stream, session)
                        is McbotStep.Chat -> client.chat(id, step.text, timeout(limit), stream, session)
                        is McbotStep.MoveTo -> client.moveTo(id, step.x, step.y, step.z, step.radius, timeout(limit), stream, session)
                        is McbotStep.Look -> client.look(id, step.yaw, step.pitch, timeout(limit), stream, session)
                        is McbotStep.RegisterChannel -> register(step.channel, ::budget)
                        is McbotStep.UnregisterChannel -> {
                            check(step.channel in registeredChannels) { "插件频道尚未注册" }
                            client.unregisterChannel(id, step.channel, budget(), session)
                            registeredChannels.remove(step.channel)
                            val payload = payloadStreams.getValue(step.channel)
                            client.unsubscribe(payload, budget())
                            payloadStreams.remove(step.channel)
                        }
                        is McbotStep.SendPayload -> {
                            val payload = payloadStreams[step.channel] ?: error("插件频道尚未注册")
                            client.sendPayload(id, step.channel, step.data, budget(), session, payload)
                        }
                        is McbotStep.WaitPayload -> {
                            val payload = payloadStreams[step.channel] ?: error("插件频道尚未注册")
                            payload.await(budget(), step.channel, step.expected)
                        }
                        is McbotStep.ExecCommand -> {
                            check(commandToken.isNotBlank()) { "命令通道令牌缺失，已拒绝执行 console 命令" }
                            val channel = "mc-testkit:cmd"
                            val listener = payloadStreams[channel] ?: register(channel, ::budget)
                            val requestId = client.nextCommandId()
                            val bytes = McbotCommand.request(commandToken, requestId, step.text)
                            client.sendPayload(id, channel, bytes, budget(), session, listener)
                            val reply = listener.await(budget(), channel)
                            val output = McbotCommand.output(reply.data, requestId)
                            check(step.expectedOutput?.let { it in output } != false) { "控制台输出未匹配预期内容" }
                            // 输出可包含业务数据或凭据，仅记录元数据，不能凭命令应答代替服务端判定。
                            info("mcbot console 命令已完成，编号 $requestId，输出长度 ${output.length}")
                        }
                        is McbotStep.WaitPositionCorrection -> {
                            val telemetry = telemetryStreams.getOrPut("position_correction") {
                                client.subscribeTelemetry(id, "position_correction", timeout(limit), session)
                            }
                            telemetry.await(timeout(limit))
                        }
                        is McbotStep.WaitStateAt -> client.waitStateAt(
                            id,
                            step.x,
                            step.y,
                            step.z,
                            step.radius,
                            timeout(limit),
                            session,
                        )
                        is McbotStep.Barrier -> {
                            check(client.session(id) === session) { "屏障连接已失效" }
                            barriers.await(step.name, id, session.generation, step.round, timeout(limit))
                        }
                        is McbotStep.Wait -> {
                            val match = when (step) {
                                is McbotStep.WaitReady -> McbotMatch("${McTestkitControlProtocol.READY}:$scenario")
                                is McbotStep.WaitMessage -> McbotMatch(step.text, step.kind.wire, step.contains)
                            }
                            cursor = client.waitMessage(checkNotNull(stream), match, cursor, timeout(limit))
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            failure = e
            throw e
        } finally {
            // 一个注销失败不能跳过其余订阅的释放。中断或预算耗尽时由外层断开会话。
            var cleanupFailure: Exception? = null
            fun cleanup(action: () -> Unit) {
                if (Thread.currentThread().isInterrupted || session.ended.isDone) return
                try {
                    action()
                } catch (e: Exception) {
                    if (e is InterruptedException) Thread.currentThread().interrupt()
                    val prior = failure ?: cleanupFailure
                    if (prior == null) cleanupFailure = e else if (prior !== e) prior.addSuppressed(e)
                }
            }
            if (stream != null) {
                cleanup {
                    client.unsubscribeMessages(stream, timeout())
                    info("mcbot 角色 $id 消息订阅已结束，收到 ${stream.delivered} 条，丢弃 ${stream.dropped} 条")
                }
            }
            registeredChannels.forEach { channel -> cleanup { client.unregisterChannel(id, channel, timeout(), session) } }
            payloadStreams.values.forEach { payload -> cleanup { client.unsubscribe(payload, timeout()) } }
            telemetryStreams.values.forEach { telemetry -> cleanup { client.unsubscribe(telemetry, timeout()) } }
            cleanupFailure?.let { throw it }
        }
    }
}

/** 鉴权命令只接受当前请求的严格 UTF-8 回执，错误文本和命令内容不输出到日志。 */
internal object McbotCommand {
    fun request(token: String, id: String, text: String): ByteArray {
        require(token.isNotBlank() && ':' !in token && ':' !in id) { "命令通道凭据或请求编号无效" }
        return "E2E_CMD:$token:$id:$text".toByteArray(StandardCharsets.UTF_8).also {
            require(it.size <= 32767) { "命令请求超过频道上限" }
        }
    }

    fun output(data: ByteArray, requestId: String): String {
        val reply = try {
            data.decodeToString(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            error("console 命令回执编码无效")
        }
        val fields = reply.split(':', limit = 4)
        check(fields.size == 4 && fields[0] == "E2E_CMD_DONE" && fields[1] == requestId) {
            "console 命令回执格式或请求编号无效"
        }
        if (fields[2] == "FAIL") {
            val reason = when {
                "未知命令" in fields[3] -> "未知命令或无控制台权限"
                fields[3] == "command rejected: token mismatch" -> "授权凭据不符"
                fields[3] == "command rejected: sender not allowed" -> "发送者未授权"
                "令牌" in fields[3] || "授权" in fields[3] || "权限" in fields[3] -> "授权失败"
                else -> "服务端拒绝"
            }
            error("console 命令执行失败，$reason")
        }
        check(fields[2] == "PASS") { "console 命令回执状态无效" }
        return fields[3]
    }
}
