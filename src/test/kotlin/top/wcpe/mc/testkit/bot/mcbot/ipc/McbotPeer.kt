package top.wcpe.mc.testkit.bot.mcbot.ipc

import top.wcpe.mc.testkit.provision.JsonLite
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 仅模拟双向字节管道。请求标识取自实际发送的帧，不假设客户端发号顺序。 */
internal class McbotPeer(private val version: String = "v0.35.0") : Process(), AutoCloseable {
    val events = PipedOutputStream()
    private val stdout = PipedInputStream(events, 8192)
    private val requests = LinkedBlockingQueue<Map<String, Any?>>()
    val stdinClosed = CountDownLatch(1)

    @Volatile
    var beforeFlush: () -> Unit = {}

    private val stdin = object : ByteArrayOutputStream() {
        override fun flush() {
            beforeFlush()
            val line = toString(Charsets.UTF_8)
            reset()
            if (line.isEmpty()) return
            check(line.endsWith('\n') && line.count { it == '\n' } == 1)
            requests.add(JsonLite.asObject(JsonLite.parse(line)))
        }

        override fun close() {
            stdinClosed.countDown()
        }
    }

    val client = McbotClient(this)

    override fun getInputStream() = stdout
    override fun getOutputStream() = stdin
    override fun getErrorStream() = error("客户端不得读取标准错误")
    override fun waitFor() = error("等待进程由监管器负责")
    override fun exitValue() = error("退出码由监管器检查")
    override fun destroy() = error("客户端不得接管进程清理")

    fun send(json: String) {
        events.write("$json\r\n".toByteArray())
        events.flush()
    }

    fun request(command: String): Map<String, Any?> {
        val frame = assertNotNull(requests.poll(3, TimeUnit.SECONDS), "未收到 $command")
        assertEquals(command, frame["cmd"])
        assertTrue((frame["request_id"] as String).isNotBlank())
        if (command != "negotiate") assertEquals(1L, frame["ipc_version"])
        return frame
    }

    fun start(block: McbotClient.() -> Unit): FutureTask<Unit> {
        val result = FutureTask { client.block() }
        thread(isDaemon = true) { result.run() }
        return result
    }

    fun negotiate() {
        send(READY.replace("v0.35.0", version))
        val call = start { negotiate(WAIT) }
        val hello = request("negotiate")
        assertEquals(listOf(1L), hello["ipc_versions"])
        send("""{"event":"negotiated","request_id":"${hello["request_id"]}","ipc_version":1,$VERSION}""".replace("v0.35.0", version))
        call.awaitSuccess()
    }

    fun capabilities(
        body: String = CAPABILITIES,
        messages: Boolean = false,
        required: List<String> = actions(messages),
        protocol: Long = 763,
    ) {
        val query = request("capabilities")
        assertEquals(null, query["id"])
        assertEquals(protocol, query["game_protocol"])
        assertEquals(required, query["required_actions"])
        replyCapabilities(query, body, protocol)
    }

    fun connection(
        generation: Long = 1,
        id: String = "b",
        required: List<String> = actions(false),
        protocol: Long = 763,
        body: String = CONNECTION,
    ) {
        val query = request("capabilities")
        assertEquals(id, query["id"])
        assertTrue("generation" !in query, "能力查询不接受代次参数")
        assertEquals(protocol, query["game_protocol"])
        assertEquals(required, query["required_actions"])
        replyCapabilities(query, body, protocol, """"id":"$id","generation":$generation,""")
    }

    private fun replyCapabilities(query: McbotFrame, body: String, protocol: Long, identity: String = "") {
        val caps = body.replace("v0.35.0", version)
        send("""{"event":"capabilities","ipc_version":1,"game_protocol":$protocol,"request_id":"${query["request_id"]}",$identity"capabilities":$caps}""")
    }

    fun join(
        generation: Long = 1,
        messages: Boolean = false,
        required: List<String> = actions(messages),
    ): Pair<FutureTask<Unit>, String> {
        val call = start { spawn("b", "DemoBot", "example.com:25565", 763, WAIT, messages, required.toSet()) }
        capabilities(messages = messages, required = required)
        val spawn = request("spawn")
        assertEquals(true, spawn["lifecycle_events"])
        assertEquals("b", spawn["id"])
        assertEquals("DemoBot", spawn["username"])
        assertEquals("example.com:25565", spawn["addr"])
        assertEquals(763L, spawn["game_protocol"])
        val key = spawn["request_id"] as String
        val fields = """"id":"b","request_id":"$key","generation":$generation,"game_protocol":763"""
        send("""{"event":"login","sequence":1,$fields}""")
        send("""{"event":"connected","sequence":2,$fields}""")
        return call to key
    }

    fun spawn(
        generation: Long = 1,
        messages: Boolean = false,
        required: List<String> = actions(messages),
    ): String {
        val (call, key) = join(generation, messages, required)
        send("""{"event":"spawned","id":"b","generation":$generation,"game_protocol":763,"spawn_round":1,"sequence":3}""")
        connection(generation, required = required)
        call.awaitSuccess()
        return key
    }

    fun action(key: Any?, name: String, status: String, generation: Long = 1, terminal: Boolean = status != "accepted") {
        send("""{"event":"action","id":"b","generation":$generation,"request_id":"$key","action":"$name","status":"$status","terminal":$terminal}""")
    }

    override fun close() {
        events.close()
        client.close()
    }

    companion object {
        const val WAIT = 5_000L
        const val VERSION = """"transport":"stdio-json","application_version":"v0.35.0","supported_ipc_versions":[1]"""
        const val READY = """{"event":"ready",$VERSION}"""
        fun actions(messages: Boolean): List<String> {
            return if (messages) {
                listOf("switch_item", "command", "chat", "look", "move_to", "wait_message")
            } else {
                listOf("switch_item", "command")
            }
        }

        val CAPABILITIES = """{
            "scope":"offline","transport":"stdio-json","application_version":"v0.35.0",
            "connection_state":"offline","session_ready":false,
            "ipc_version":1,"game_protocol":763,"protocol_supported":true,
            "actions":[{"name":"switch_item","supports_async":true,"protocol_supported":true,"available":false},
                       {"name":"command","supports_async":true,"protocol_supported":true,"available":false},
                       {"name":"chat","supports_async":true,"protocol_supported":true,"available":false},
                       {"name":"move_to","supports_async":true,"protocol_supported":true,"available":false},
                       {"name":"look","supports_async":true,"protocol_supported":true,"available":false},
                       {"name":"wait_message","supports_async":true,"protocol_supported":true,"available":false}],
            "event_stream":{"categories":["message"]},"message_history":{"max_messages":128},
            "events":["login","connected","spawned","respawned","disconnected","action","message","subscribed","unsubscribed"]
        }""".replace("\n", "")
        val CONNECTION = CAPABILITIES.replace("\"scope\":\"offline\"", "\"scope\":\"connection\"")
            .replace("\"connection_state\":\"offline\"", "\"connection_state\":\"connected\"")
            .replace("\"session_ready\":false", "\"session_ready\":true")
            .replace("\"available\":false", "\"available\":true")
    }
}

internal fun FutureTask<Unit>.awaitSuccess() {
    get(3, TimeUnit.SECONDS)
}
