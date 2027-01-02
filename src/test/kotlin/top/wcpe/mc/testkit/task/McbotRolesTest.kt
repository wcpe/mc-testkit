package top.wcpe.mc.testkit.task

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotFrame
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotResources
import top.wcpe.mc.testkit.bot.mcbot.ipc.awaitSuccess
import top.wcpe.mc.testkit.dsl.McbotFailurePolicy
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

    private fun McbotPeer.runPair(
        log: (String) -> Unit = {},
        block: McbotSpec.(String) -> Unit,
    ): FutureTask<Unit> {
        negotiate()
        val roles = listOf("left", "right").map { id -> NativeRole(id, id, McbotSpec().apply { block(id) }) }
        return start { McbotRoles(this, scenario.name, 25565, 763, scenario.barriers, 10, info = log).run(roles) }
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
        fun capabilities(body: String) = body
            .replace("\"categories\":[", "\"categories\":[\"position_correction\",")
            .replace("\"events\":[", "\"events\":[\"telemetry\",")

        for (query in pair("capabilities")) {
            assertFalse("barrier" in query["required_actions"].toString())
            send("""{"event":"capabilities","request_id":"${query["request_id"]}","ipc_version":1,"game_protocol":763,"capabilities":${capabilities(McbotPeer.CAPABILITIES)}}""")
        }
        val keys = pair("spawn").associate { it["id"] as String to it["request_id"] }
        for ((id, key) in keys) {
            send("""{"event":"connected","id":"$id","request_id":"$key","game_protocol":763,"generation":1}""")
            send("""{"event":"spawned","id":"$id","game_protocol":763,"generation":1,"spawn_round":1}""")
        }
        for (query in pair("capabilities")) {
            val identity = """"id":"${query["id"]}","generation":1,"request_id":"${query["request_id"]}""""
            send("""{"event":"capabilities",$identity,"ipc_version":1,"game_protocol":763,"capabilities":${capabilities(McbotPeer.CONNECTION)}}""")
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

    @Test
    @DisplayName("已满足屏障的可隔离角色断线只终止本代等待，存活角色继续动作且隔离记录无原文")
    fun isolatesOneDisconnect() = McbotPeer().use { peer ->
        val log = java.util.concurrent.CopyOnWriteArrayList<String>()
        val call = peer.runPair(log::add) { id ->
            if (id == "left") failurePolicy = McbotFailurePolicy.ISOLATE
            awaitBarrier("meet")
            waitMessage("continue")
            switchItem(4)
            disconnectAfterMs = 0
        }
        val keys = peer.connectBoth()
        peer.streamReply("subscribe")
        val waits = peer.pair("wait_message").associateBy { it["id"] }
        peer.send("""{"event":"disconnected","id":"left","generation":1,"request_id":"${keys["left"]}","reason":"sentinel"}""")
        peer.finishAction(waits.getValue("right"), ""","message":{"cursor":1,"spawn_round":1,"kind":"system","literal":true,"text":"continue"}""")
        val action = peer.request("switch_item")
        assertEquals("right", action["id"])
        assertEquals(McbotResources(1, 1, 1), peer.client.resourceCounts())
        peer.finishAction(action)
        val end = peer.request("unsubscribe")
        peer.send("""{"event":"unsubscribed","id":"right","generation":1,"request_id":"${end["request_id"]}","category":"message","subscription_id":"${end["subscription_id"]}"}""")
        assertEquals("right", peer.request("disconnect")["id"])
        peer.send("""{"event":"disconnected","id":"right","generation":1,"request_id":"${keys["right"]}"}""")
        call.awaitSuccess()
        assertEquals(McbotResources(0, 0, 0), peer.client.resourceCounts())
        assertEquals(1, log.count { "left 已隔离 generation=1 reason=DISCONNECTED" in it })
        assertFalse(log.any { "sentinel" in it })
    }

    @Test
    @DisplayName("可隔离角色仍须完成所有已声明屏障，不能扣减参与者放行同伴")
    fun preservesUnfinishedBarrier() = McbotPeer().use { peer ->
        val call = peer.runPair { id ->
            if (id == "left") failurePolicy = McbotFailurePolicy.ISOLATE
            awaitBarrier("meet")
            if (id == "left") command("hold")
            awaitBarrier("meet")
            switchItem(3)
        }
        val keys = peer.connectBoth()
        peer.request("command")
        peer.send("""{"event":"disconnected","generation":1,"id":"left","request_id":"${keys["left"]}"}""")
        val cause = assertFailsWith<ExecutionException> { call.awaitSuccess() }
        assertTrue("角色 left 意外断开" in cause.stackTraceToString())
        peer.verifyNoExtraActions()
    }

    @Test
    @DisplayName("已交付角色的动作执行失败可以隔离，协议错误和超时仍中止全场")
    fun onlyIsolatesLocalActionFailure() {
        for (code in listOf("ACTION_EXECUTION_FAILED", "ACTION_TIMEOUT", "ipc_invalid_field")) {
            McbotPeer().use { peer ->
                val log = java.util.concurrent.CopyOnWriteArrayList<String>()
                val call = peer.runPair(log::add) { id ->
                    if (id == "left") failurePolicy = McbotFailurePolicy.ISOLATE
                    command("sentinel")
                }
                val keys = peer.connectBoth()
                val frames = peer.pair("command").associateBy { it["id"] }
                val request = frames.getValue("left")["request_id"]
                peer.send("""{"event":"action_error","id":"left","generation":1,"request_id":"$request","error_code":"$code","error":"sentinel"}""")
                if (code == "ACTION_EXECUTION_FAILED") {
                    assertEquals("left", peer.request("disconnect")["id"])
                    peer.send("""{"event":"disconnected","id":"left","generation":1,"request_id":"${keys["left"]}"}""")
                    peer.finishAction(frames.getValue("right"))
                    call.awaitSuccess()
                    assertTrue(log.single().endsWith("reason=$code"))
                } else {
                    val error = assertFailsWith<ExecutionException> { call.awaitSuccess() }
                    assertTrue(code in error.stackTraceToString())
                    assertEquals("right", peer.request("cancel")["id"])
                }
                assertFalse(log.any { "sentinel" in it })
            }
        }
    }

    @Test
    @DisplayName("一个角色遥测等待中掉线，同伴仍能收到本代校正并结束订阅")
    fun deliversTelemetryToSurvivor() = McbotPeer().use { peer ->
        val call = peer.runPair { id ->
            if (id == "left") failurePolicy = McbotFailurePolicy.ISOLATE
            waitPositionCorrection(2_000)
            switchItem(3)
        }
        val keys = peer.connectBoth()
        val streams = peer.pair("subscribe").associateBy { it["id"] }
        for ((id, frame) in streams) {
            val fields = """"id":"$id","generation":1,"request_id":"${frame["request_id"]}""""
            peer.send("""{"event":"subscribed",$fields,"category":"position_correction","subscription_id":"${frame["subscription_id"]}"}""")
        }
        peer.send("""{"event":"disconnected","id":"left","generation":1,"request_id":"${keys["left"]}"}""")
        val subscription = streams.getValue("right")["subscription_id"]
        val fields = """"id":"right","generation":1,"category":"position_correction","subscription_id":"$subscription""""
        // 旧轮次缺少姿态。如果被错误路由，解码会中止共享进程。
        peer.send("""{"event":"telemetry",$fields,"spawn_round":2}""")
        peer.send("""{"event":"telemetry",$fields,"spawn_round":1,"position":{"x":0.5,"y":70.0,"z":0.5,"yaw":0.0,"pitch":0.0}}""")
        val action = peer.request("switch_item")
        assertEquals("right", action["id"])
        peer.finishAction(action)
        val end = peer.request("unsubscribe")
        peer.send("""{"event":"unsubscribed",$fields,"request_id":"${end["request_id"]}"}""")
        call.awaitSuccess()
        assertEquals(McbotResources(1, 0, 0), peer.client.resourceCounts())
    }

    @Test
    @DisplayName("退订期间掉线不能覆盖已收到的超时或协议错误")
    fun preservesFailureBeforeLateDisconnect() {
        for (code in listOf("ACTION_TIMEOUT", "ipc_invalid_field")) {
            McbotPeer().use { peer ->
                val call = peer.runPair { id ->
                    if (id == "left") {
                        failurePolicy = McbotFailurePolicy.ISOLATE
                        waitReady()
                    }
                }
                val keys = peer.connectBoth()
                val sub = peer.request("subscribe")
                val fields = """"id":"left","generation":1,"request_id":"${sub["request_id"]}""""
                peer.send("""{"event":"subscribed",$fields,"category":"message","subscription_id":"${sub["subscription_id"]}"}""")
                val wait = peer.request("wait_message")
                peer.send("""{"event":"action_error","id":"left","generation":1,"request_id":"${wait["request_id"]}","error_code":"$code"}""")
                peer.request("unsubscribe")
                peer.send("""{"event":"disconnected","id":"left","generation":1,"request_id":"${keys["left"]}"}""")
                val error = assertFailsWith<ExecutionException> { call.awaitSuccess() }
                assertTrue(code in error.stackTraceToString())
            }
        }
    }

    @Test
    @DisplayName("隔离局部故障不能掩盖退订协议错误")
    fun preservesCleanupFailure() = McbotPeer().use { peer ->
        val call = peer.runPair { id ->
            if (id == "left") {
                failurePolicy = McbotFailurePolicy.ISOLATE
                waitReady()
            }
        }
        peer.connectBoth()
        val sub = peer.request("subscribe")
        val fields = """"id":"left","generation":1,"request_id":"${sub["request_id"]}""""
        peer.send("""{"event":"subscribed",$fields,"category":"message","subscription_id":"${sub["subscription_id"]}"}""")
        val wait = peer.request("wait_message")
        peer.send("""{"event":"action_error","id":"left","generation":1,"request_id":"${wait["request_id"]}","error_code":"ACTION_EXECUTION_FAILED"}""")
        val end = peer.request("unsubscribe")
        peer.send("""{"event":"protocol_error","id":"left","generation":1,"request_id":"${end["request_id"]}","error_code":"ipc_invalid_field"}""")
        val error = assertFailsWith<ExecutionException> { call.awaitSuccess() }
        assertTrue("ipc_invalid_field" in error.stackTraceToString())
    }

    @Test
    @DisplayName("共享进程失败时等候离场结果，文件迟到、始终缺失或探测异常都不能覆盖原始错误")
    fun preservesOriginalFailureDuringReportGrace() {
        val original = IllegalStateException("操作失败")
        var checks = 0
        val error = assertFailsWith<IllegalStateException> {
            withRoleFailureGrace({ ++checks >= 2 }, { throw original })
        }
        assertTrue(error === original)
        assertEquals(2, checks)
        val missing = assertFailsWith<IllegalStateException> {
            withRoleFailureGrace({ false }, { throw original }, graceMs = 10)
        }
        assertTrue(missing === original)
        val cleanup = assertFailsWith<IllegalStateException> {
            withRoleFailureGrace({ error("检查结果失败") }, { throw original })
        }
        assertTrue(cleanup === original)
        assertEquals(1, original.suppressed.size)
        withRoleFailureGrace({ error("成功时不应等待") }, {})
    }

    @Test
    @DisplayName("角色允许隔离也不能吞掉场景超时，两个在途动作在同一期限被取消")
    fun deadlineCancelsBoth() = McbotPeer().use { peer ->
        peer.negotiate()
        val roles = listOf("left", "right").map { id ->
            NativeRole(
                id,
                id,
                McbotSpec().apply {
                    if (id == "left") failurePolicy = McbotFailurePolicy.ISOLATE
                    switchItem(3, timeoutMs = 30_000)
                },
            )
        }
        val call = peer.start { McbotRoles(this, "timeout", 25565, 763, emptyList(), 2) {}.run(roles) }
        peer.connectBoth()
        val sent = peer.pair("switch_item").associate { it["id"] to it["request_id"] }
        val failure = assertFailsWith<ExecutionException> { call.get(5, TimeUnit.SECONDS) }
        assertTrue(generateSequence(failure.cause) { it.cause }.any { it is java.util.concurrent.TimeoutException })
        assertEquals(sent, peer.pair("cancel").associate { it["id"] to it["target_request_id"] })
        assertEquals(McbotResources(2, 0, 0), peer.client.resourceCounts())
        peer.client.close()
        assertEquals(McbotResources(0, 0, 0), peer.client.resourceCounts())
    }

    @Test
    @DisplayName("共享管道结束时所有角色停止，清空等待、订阅和会话，即使单角色允许隔离")
    fun eofStopsAllRoles() = McbotPeer().use { peer ->
        val call = peer.runPair { id ->
            if (id == "left") failurePolicy = McbotFailurePolicy.ISOLATE
            waitReady()
        }
        peer.connectBoth()
        peer.streamReply("subscribe")
        peer.pair("wait_message")
        assertEquals(McbotResources(2, 2, 2), peer.client.resourceCounts())
        peer.events.close()
        val error = assertFailsWith<ExecutionException> { call.awaitSuccess() }
        assertTrue("标准输出已结束" in error.stackTraceToString())
        assertEquals(McbotResources(0, 0, 0), peer.client.resourceCounts())
    }

    @Test
    @DisplayName("不能将全部原生角色标为可隔离，副本也不能绕过该约束")
    fun requiresMandatoryRole() {
        val declaration = ScenarioSpec("party").apply {
            bot("worker") {
                username = "Worker"
                count = 2
                mcbot { failurePolicy = McbotFailurePolicy.ISOLATE }
            }
        }
        val failure = assertFailsWith<IllegalArgumentException> { BotRuntime.select(declaration, "1.20.1", true) }
        assertTrue("不可隔离" in failure.message.orEmpty())
    }

    private fun McbotPeer.verifyNoExtraActions() {
        val ping = start { ping(McbotPeer.WAIT) }
        val frame = request("ping")
        send("""{"event":"pong","request_id":"${frame["request_id"]}"}""")
        ping.awaitSuccess()
    }
}
