package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotClient
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotMatch
import top.wcpe.mc.testkit.contract.McTestkitControlProtocol
import top.wcpe.mc.testkit.dsl.McbotStep

/** 执行期独占本轮订阅和消费游标，不把会话状态带入 Gradle 配置缓存。 */
internal class McbotSteps(
    private val client: McbotClient,
    private val scenario: String,
    private val actions: List<McbotStep>,
    private val remaining: () -> Long,
) {
    val needsMessages = actions.any { it is McbotStep.Wait }

    private fun timeout() = remaining().coerceAtMost(10_000L)

    fun execute(id: String, info: (String) -> Unit) {
        val stream = if (needsMessages) client.subscribeMessages(id, timeout()) else null
        var cursor = 0L
        var failure: Throwable? = null
        try {
            actions.forEachIndexed { index, step ->
                try {
                    // 动作后的响应不能复用旧消息。就绪标记从本轮开头回看，包括订阅前到达的历史。
                    if (stream != null && step !is McbotStep.Wait && actions.getOrNull(index + 1) is McbotStep.WaitMessage) {
                        cursor = maxOf(cursor, client.messageCursor(stream, timeout()))
                    }
                    when (step) {
                        is McbotStep.SwitchItem -> client.switchItem(id, step.slot, timeout(), stream)
                        is McbotStep.Command -> client.command(id, step.text, timeout(), stream)
                        is McbotStep.Wait -> {
                            val match = when (step) {
                                is McbotStep.WaitReady -> McbotMatch("${McTestkitControlProtocol.READY}:$scenario")
                                is McbotStep.WaitMessage -> McbotMatch(step.text, step.kind.wire, step.contains)
                            }
                            cursor = client.waitMessage(checkNotNull(stream), match, cursor, minOf(remaining(), step.timeoutMs))
                        }
                    }
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    throw GradleException("mcbot 场景 $scenario 角色 $id 第 ${index + 1} 步 ${step.javaClass.simpleName} 失败", e)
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
