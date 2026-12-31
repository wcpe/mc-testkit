package top.wcpe.mc.testkit.task

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotFrame
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer
import top.wcpe.mc.testkit.bot.mcbot.ipc.awaitSuccess
import top.wcpe.mc.testkit.dsl.McbotSpec
import top.wcpe.mc.testkit.dsl.ScenarioSpec
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 反向交付回执，覆盖同一进程中请求乱序和相同连接代次。 */
@Timeout(15)
class McbotRolesTest {
    private val scenario = ScenarioSpec("party").apply {
        barrier("meet") { participants("left", "right") }
    }

    private fun McbotPeer.runPair(block: McbotSpec.(String) -> Unit): FutureTask<Unit> {
        negotiate()
        val roles = listOf("left", "right").map { id -> NativeRole(id, id, McbotSpec().apply { block(id) }) }
        return start { McbotRoles(this, scenario.name, 25565, 763, scenario.barriers, 10) {}.run(roles) }
    }

    private fun McbotPeer.pair(cmd: String): List<McbotFrame> {
        val frames = listOf(request(cmd), request(cmd))
        assertEquals(2, frames.map { it["request_id"] }.distinct().size)
        if (cmd != "capabilities" || frames.first()["id"] != null) {
            assertEquals(setOf("left", "right"), frames.map { it["id"] }.toSet())
        }
        return frames.reversed()
    }

    private fun McbotPeer.connectBoth(): Map<String, Any?> {
        for (query in pair("capabilities")) {
            assertFalse("barrier" in query["required_actions"].toString())
            send("""{"event":"capabilities","request_id":"${query["request_id"]}","ipc_version":1,"game_protocol":763,"capabilities":${McbotPeer.CAPABILITIES}}""")
        }
        val keys = pair("spawn").associate { it["id"] as String to it["request_id"] }
        for ((id, key) in keys) {
            send("""{"event":"connected","id":"$id","request_id":"$key","game_protocol":763,"generation":1}""")
            send("""{"event":"spawned","id":"$id","game_protocol":763,"generation":1,"spawn_round":1}""")
        }
        for (query in pair("capabilities")) {
            val identity = """"id":"${query["id"]}","generation":1,"request_id":"${query["request_id"]}""""
            send("""{"event":"capabilities",$identity,"ipc_version":1,"game_protocol":763,"capabilities":${McbotPeer.CONNECTION}}""")
        }
        return keys
    }

    private fun McbotPeer.finishAction(frame: McbotFrame, body: String = "") {
        val fields = """"id":"${frame["id"]}","generation":1,"request_id":"${frame["request_id"]}","action":"${frame["cmd"]}""""
        send("""{"event":"action",$fields,"status":"accepted"}""")
        send("""{"event":"action",$fields,"status":"completed","terminal":true$body}""")
    }

    private fun McbotPeer.streamReply(command: String) {
        for (frame in pair(command)) {
            val fields = """"id":"${frame["id"]}","generation":1,"request_id":"${frame["request_id"]}""""
            send("""{"event":"${command}d",$fields,"category":"message","subscription_id":"${frame["subscription_id"]}"}""")
        }
    }

    @Test
    @DisplayName("两名角色分别消费本场景就绪、汇合两次并按各自身份完成动作和离场")
    fun isolatesActionsAndReusesBarrier() = McbotPeer().use { peer ->
        val call = peer.runPair { id ->
            waitReady()
            repeat(2) {
                awaitBarrier("meet")
                switchItem(if (id == "left") 1 else 2)
            }
            disconnectAfterMs = 0
        }
        val keys = peer.connectBoth()
        peer.streamReply("subscribe")
        for (frame in peer.pair("wait_message")) {
            assertEquals("E2E_READY:party", frame["text"])
            assertEquals(0L, frame["after_cursor"])
            peer.finishAction(frame, ""","message":{"cursor":1,"spawn_round":1,"kind":"system","literal":true,"text":"E2E_READY:party"}""")
        }
        repeat(2) {
            for (frame in peer.pair("switch_item")) {
                assertEquals(if (frame["id"] == "left") 1L else 2L, frame["slot"])
                peer.finishAction(frame)
            }
        }
        peer.streamReply("unsubscribe")
        for (frame in peer.pair("disconnect")) {
            val id = frame["id"]
            peer.send("""{"event":"disconnected","id":"$id","generation":1,"request_id":"${keys[id]}"}""")
        }
        call.awaitSuccess()
        keys.keys.forEach { assertFailsWith<IllegalStateException> { peer.client.session(it) } }
    }

    @Test
    @DisplayName("命令与等待之间有屏障时从命令前的各自游标开始，保留汇合期间的回复")
    fun capturesCursorBeforeCommandAcrossBarrier() = McbotPeer().use { peer ->
        val call = peer.runPair {
            command("probe")
            awaitBarrier("meet")
            waitMessage("ACK")
        }
        peer.connectBoth()
        peer.streamReply("subscribe")
        val cursors = mapOf("left" to 5L, "right" to 9L)
        for (query in peer.pair("capabilities")) {
            val id = query["id"] as String
            val fields = """"id":"$id","generation":1,"request_id":"${query["request_id"]}","ipc_version":1"""
            val caps = """{"scope":"connection","connection_state":"connected","message_history":{"cursor":${cursors[id]}}}"""
            peer.send("""{"event":"capabilities",$fields,"capabilities":$caps}""")
        }
        peer.pair("command").forEach { peer.finishAction(it) }
        for (wait in peer.pair("wait_message")) {
            val cursor = cursors.getValue(wait["id"] as String)
            assertEquals(cursor, wait["after_cursor"])
            peer.finishAction(wait, ""","message":{"cursor":${cursor + 1},"spawn_round":1,"kind":"system","literal":true,"text":"ACK"}""")
        }
        peer.streamReply("unsubscribe")
        call.awaitSuccess()
    }

    @Test
    @DisplayName("一个角色的动作失败应中止另一角色的等待，保留首个失败步骤且不泄露参数")
    fun preservesRoleFailure() = McbotPeer().use { peer ->
        val call = peer.runPair { id ->
            if (id == "right") command("sentinel")
            awaitBarrier("meet")
            switchItem(2)
        }
        peer.connectBoth()
        val cmd = peer.request("command")
        assertEquals("right", cmd["id"])
        peer.send("""{"event":"action_error","id":"right","generation":1,"request_id":"${cmd["request_id"]}","error":"sentinel"}""")
        val failure = assertFailsWith<ExecutionException> { call.get(3, TimeUnit.SECONDS) }
        assertTrue("角色 right 第 1 步 command" in failure.stackTraceToString())
        assertFalse("sentinel" in failure.stackTraceToString())
        peer.verifyNoExtraActions()
    }

    @Test
    @DisplayName("屏障内断线立即唤醒主控，取消其它角色的在途动作")
    fun disconnectInterruptsPeerRequest() = McbotPeer().use { peer ->
        val call = peer.runPair { id ->
            if (id == "right") chat("pending")
            awaitBarrier("meet")
        }
        val keys = peer.connectBoth()
        val chat = peer.request("chat")
        peer.send("""{"event":"disconnected","generation":1,"id":"left","request_id":"${keys["left"]}"}""")
        val error = assertFailsWith<ExecutionException> { call.get(3, TimeUnit.SECONDS) }
        assertTrue("角色 left 意外断开" in error.stackTraceToString())
        assertEquals(chat["request_id"], peer.request("cancel")["target_request_id"])
        peer.verifyNoExtraActions()
    }

    @Test
    @DisplayName("主动中断场景与角色失败区分，两个在途请求均撤销且工作线程退出")
    fun interruptsAllRoles() = McbotPeer().use { peer ->
        peer.negotiate()
        val roles = listOf("left", "right").map { id -> NativeRole(id, id, McbotSpec().apply { switchItem(3) }) }
        val job = FutureTask { McbotRoles(peer.client, "cancel", 25565, 763, emptyList(), 10) {}.run(roles) }
        val caller = thread(isDaemon = true) { job.run() }
        peer.connectBoth()
        val sent = peer.pair("switch_item").associate { it["id"] to it["request_id"] }
        caller.interrupt()
        val error = assertFailsWith<ExecutionException> { job.get(3, TimeUnit.SECONDS) }
        assertTrue(error.cause is InterruptedException)
        assertEquals(sent, peer.pair("cancel").associate { it["id"] to it["target_request_id"] })
        // 执行器进入终态与底层线程完成最后一次返回之间可能相差一个调度周期。
        Thread.getAllStackTraces().keys.filter { it.name == "mc-testkit-mcbot-cancel" }.forEach {
            it.join(1000)
            assertFalse(it.isAlive)
        }
        peer.verifyNoExtraActions()
    }

    private fun McbotPeer.verifyNoExtraActions() {
        val ping = start { ping(McbotPeer.WAIT) }
        val frame = request("ping")
        send("""{"event":"pong","request_id":"${frame["request_id"]}"}""")
        ping.awaitSuccess()
    }
}
