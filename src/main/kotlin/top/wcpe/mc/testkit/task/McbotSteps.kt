package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotClient
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotMatch
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotSession
import top.wcpe.mc.testkit.contract.McTestkitControlProtocol
import top.wcpe.mc.testkit.dsl.McbotStep
import top.wcpe.mc.testkit.dsl.stepLocation
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val CONTROL_TIMEOUT_MS = 10_000L

/** 执行期独占本轮订阅和消费游标，不把会话状态带入 Gradle 配置缓存。 */
internal class McbotSteps(
    private val client: McbotClient,
    private val scenario: String,
    private val actions: List<McbotStep>,
    private val remaining: () -> Long,
) {
    private val firstWait = actions.indexOfFirst { it is McbotStep.Wait }
    val needsMessages = firstWait >= 0

    private fun timeout(limit: Long = CONTROL_TIMEOUT_MS): Long {
        val budget = minOf(remaining(), limit)
        if (budget <= 0) throw TimeoutException("mcbot 动作已超时")
        return budget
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
        var cursor = 0L
        var failure: Throwable? = null
        try {
            actions.forEachIndexed { index, step ->
                atStep(id, index) {
                    // 取游标与随后发出的动作共用一个步骤时限，不能复用动作前的旧回复。
                    var limit = step.timeoutMs
                    if (stream != null && step !is McbotStep.Wait && actions.getOrNull(index + 1) is McbotStep.WaitMessage) {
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
                    info("mcbot 消息订阅已结束，收到 ${stream.delivered} 条，丢弃 ${stream.dropped} 条")
                } catch (e: Exception) {
                    if (failure == null) throw e
                    failure.addSuppressed(e)
                }
            }
        }
    }
}
