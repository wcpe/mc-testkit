package top.wcpe.mc.testkit.bot.mcbot.ipc

import groovy.json.JsonOutput
import top.wcpe.mc.testkit.provision.JsonLite
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal typealias McbotFrame = Map<String, Any?>

private const val COMMAND_LIMIT = 1024 * 1024
private const val EVENT_LIMIT = 2 * COMMAND_LIMIT

internal fun encodeCommand(fields: McbotFrame): ByteArray {
    require(fields.values.none { it is String && it.length > COMMAND_LIMIT }) { "mcbot 命令超限" }
    val bytes = (JsonOutput.toJson(fields) + "\n").toByteArray()
    require(bytes.size - 1 <= COMMAND_LIMIT) { "mcbot 命令超限" }
    return bytes
}

/** 按 UTF-8 字节计数，行尾不占额度。回调返回 false 后由调用方继续排空原始管道。 */
internal fun readEvents(input: InputStream, accept: (McbotFrame) -> Boolean) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    val line = ByteArrayOutputStream()
    while (true) {
        val count = input.read(buffer)
        if (count < 0) {
            check(line.size() == 0) { "mcbot 事件帧被截断" }
            return
        }
        var start = 0
        for (i in 0 until count) {
            if (buffer[i] == '\n'.code.toByte()) {
                line.write(buffer, start, i - start)
                if (!accept(decodeEvent(line.toByteArray()))) return
                line.reset()
                start = i + 1
            } else {
                val size = line.size() + i - start + 1
                check(size <= EVENT_LIMIT || size == EVENT_LIMIT + 1 && buffer[i] == '\r'.code.toByte()) {
                    "mcbot 事件帧超限"
                }
            }
        }
        line.write(buffer, start, count - start)
    }
}

private fun decodeEvent(bytes: ByteArray): McbotFrame {
    // 解析异常可能包含原始输入或命令参数，禁止透传异常链。
    try {
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        val frame = JsonLite.asObject(JsonLite.parse(text))
        require(frame["event"] is String)
        require("request_id" !in frame || frame["request_id"] is String)
        return frame
    } catch (_: Exception) {
        error("mcbot 事件帧格式错误")
    } catch (_: StackOverflowError) {
        error("mcbot 事件嵌套过深")
    }
}
