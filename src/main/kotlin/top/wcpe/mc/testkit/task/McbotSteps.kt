package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotClient
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotMatch
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotSession
import top.wcpe.mc.testkit.contract.McTestkitControlProtocol
import top.wcpe.mc.testkit.dsl.McbotStep
import top.wcpe.mc.testkit.dsl.stepLocation
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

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
    private val commandSerial = AtomicLong()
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
        val payloadStreams = mutableMapOf<String, top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPayloads>()
        val telemetryStreams = mutableMapOf<String, top.wcpe.mc.testkit.bot.mcbot.ipc.McbotTelemetry>()
        val registeredChannels = linkedSetOf<String>()
        var cursor = 0L
        var failure: Throwable? = null
        try {
            actions.forEachIndexed { index, step ->
                atStep(id, index) {
                    // 取游标与随后发出的动作共用一个步骤时限，不能复用动作前的旧回复。
                    var limit = step.timeoutMs
                    if (stream != null && step !is McbotStep.Wait && step !is McbotStep.Barrier && followedByMessage(index)) {
                        val start = System.nanoTime()
                        cursor = maxOf(cursor, client.messageCursor(stream, timeout(minOf(limit, CONTROL_TIMEOUT_MS))))
                        limit -= TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                    }
                    when (step) {
                        is McbotStep.SwitchItem -> client.switchItem(id, step.slot, timeout(limit), stream, session)
                        is McbotStep.Command -> client.command(id, step.text, timeout(limit), stream, session)
                        is McbotStep.Chat -> client.chat(id, step.text, timeout(limit), stream, session)
                        is McbotStep.MoveTo -> client.moveTo(id, step.x, step.y, step.z, step.radius, timeout(limit), stream, session)
                        is McbotStep.Look -> client.look(id, step.yaw, step.pitch, timeout(limit), stream, session)
                        is McbotStep.RegisterChannel -> {
                            check(registeredChannels.add(step.channel)) { "插件频道 ${step.channel} 已注册" }
                            client.registerChannel(id, step.channel, timeout(limit), session)
                            payloadStreams[step.channel] = client.subscribePayload(id, step.channel, timeout(limit), session)
                        }
                        is McbotStep.UnregisterChannel -> {
                            check(registeredChannels.remove(step.channel)) { "插件频道 ${step.channel} 尚未注册" }
                            client.unregisterChannel(id, step.channel, timeout(limit), session)
                            payloadStreams.remove(step.channel)?.let { client.unsubscribe(it, timeout(limit)) }
                        }
                        is McbotStep.SendPayload -> {
                            val payloadStream = payloadStreams[step.channel]
                                ?: error("插件频道 ${step.channel} 尚未注册")
                            client.sendPayload(id, step.channel, step.data, timeout(limit), session)
                            check(payloadStream.generation == session.generation) { "插件消息连接代次已失效" }
                        }
                        is McbotStep.WaitPayload -> {
                            val payloadStream = payloadStreams[step.channel]
                                ?: error("插件频道 ${step.channel} 尚未注册")
                            payloadStream.await(timeout(limit), step.channel, step.expected)
                        }
                        is McbotStep.ExecCommand -> {
                            if (commandToken.isBlank()) {
                                error("命令通道令牌缺失，已拒绝执行 console 命令")
                            }
                            val commandStream = if (payloadStreams.containsKey(COMMAND_CHANNEL)) {
                                payloadStreams.getValue(COMMAND_CHANNEL)
                            } else {
                                check(registeredChannels.add(COMMAND_CHANNEL)) {
                                    "命令通道已注册但订阅未建立"
                                }
                                client.registerChannel(id, COMMAND_CHANNEL, timeout(limit), session)
                                client.subscribePayload(id, COMMAND_CHANNEL, timeout(limit), session)
                                    .also { payloadStreams[COMMAND_CHANNEL] = it }
                            }
                            val requestId = "mctk-cmd-${commandSerial.incrementAndGet()}"
                            val request = commandRequest(commandToken, requestId, step.text)
                            client.sendPayload(
                                id,
                                COMMAND_CHANNEL,
                                request.toByteArray(StandardCharsets.UTF_8),
                                timeout(limit),
                                session,
                            )
                            val reply = commandStream.await(timeout(limit), COMMAND_CHANNEL)
                            val output = verifyCommandReply(reply.data, requestId)
                            info("mcbot console command $requestId PASS output=${safeCommandOutput(output)}")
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
            if (stream != null && !Thread.currentThread().isInterrupted) {
                try {
                    client.unsubscribeMessages(stream, timeout())
                    info("mcbot 角色 $id 消息订阅已结束，收到 ${stream.delivered} 条，丢弃 ${stream.dropped} 条")
                } catch (e: Exception) {
                    if (failure == null) throw e
                    failure.addSuppressed(e)
                }
            }
            if (!Thread.currentThread().isInterrupted) {
                registeredChannels.toList().forEach { channel ->
                    try {
                        client.unregisterChannel(id, channel, timeout(), session)
                    } catch (e: Exception) {
                        if (failure == null) throw e
                        failure.addSuppressed(e)
                    }
                }
                payloadStreams.values.toList().forEach { payload ->
                    try {
                        client.unsubscribe(payload, timeout())
                    } catch (e: Exception) {
                        if (failure == null) throw e
                        failure.addSuppressed(e)
                    }
                }
                telemetryStreams.values.toList().forEach { telemetry ->
                    try {
                        client.unsubscribe(telemetry, timeout())
                    } catch (e: Exception) {
                        if (failure == null) throw e
                        failure.addSuppressed(e)
                    }
                }
            }
        }
    }

    private fun verifyCommandReply(data: ByteArray, requestId: String): String {
        val reply = data.toString(StandardCharsets.UTF_8)
        val fields = reply.split(':', limit = 4)
        check(fields.size >= 4 && fields[0] == "E2E_CMD_DONE" && fields[1] == requestId) {
            "console 命令回执格式或请求标识无效"
        }
        check(fields[2] == "PASS") { "服务端 console 命令拒绝：${safeCommandOutput(fields[3])}" }
        return fields[3]
    }

    private fun safeCommandOutput(output: String): String =
        output.replace('\r', ' ').replace('\n', ' ').take(512)

    private fun commandRequest(token: String, id: String, command: String): String {
        require(':' !in token && ':' !in id) { "命令通道令牌或请求标识格式无效" }
        return "E2E_CMD:$token:$id:$command"
    }

    private companion object {
        const val COMMAND_CHANNEL = "mc-testkit:cmd"
    }
}
