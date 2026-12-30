package top.wcpe.mc.testkit.bot.mcbot.ipc

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import top.wcpe.mc.testkit.bot.BotEvent
import top.wcpe.mc.testkit.bot.mcbot.ipc.McbotPeer.Companion.WAIT
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

@Timeout(20)
class McbotSessionTest {
    @Test
    @DisplayName("共享进程中单角色释放只等待原连接终态，另一角色的动作继续完成")
    fun closesOnlyTheSelectedRole() = McbotPeer().use { peer ->
        peer.negotiate()
        val original = peer.spawn()
        val b = peer.client.session("b")
        val second = peer.start { spawn("a", "DemoAlpha", "example.com:25565", 763, WAIT) }
        peer.capabilities()
        val key = peer.request("spawn")["request_id"]
        peer.send("""{"event":"connected","request_id":"$key","id":"a","generation":2,"game_protocol":763}""")
        peer.send("""{"event":"spawned","id":"a","generation":2,"spawn_round":1,"game_protocol":763}""")
        peer.connection(generation = 2, id = "a")
        second.awaitSuccess()
        val a = peer.client.session("a")
        assertEquals(BotEvent.Connection.State.SPAWNED, b.lifecycle.state)
        assertEquals(original, b.lifecycle.requestId)
        val command = peer.start { command("a", "probe", WAIT) }
        val commandKey = peer.request("command")["request_id"]
        val closing = peer.start { b.close() }
        val disconnect = peer.request("disconnect")
        assertEquals("b", disconnect["id"])
        assertFalse("generation" in disconnect)
        assertFailsWith<IllegalStateException> { peer.client.command("b", "probe", WAIT) }
        peer.send("""{"event":"disconnected","id":"b","generation":1,"request_id":"wrong"}""")
        peer.send("""{"event":"disconnected","id":"b","generation":3,"request_id":"$original"}""")
        peer.send("""{"event":"action","action":"command","id":"a","generation":2,"request_id":"$commandKey","status":"accepted"}""")
        peer.send("""{"event":"action","action":"command","id":"a","generation":2,"request_id":"$commandKey","status":"completed","terminal":true}""")
        command.awaitSuccess()
        assertEquals(BotEvent.Action("a", 2L, commandKey as String, "command", BotEvent.Action.Status.COMPLETED), a.lastAction)
        assertFalse(closing.isDone)
        peer.send("""{"event":"disconnected","id":"b","generation":1,"request_id":"$original","terminal":true,"reason":"disconnect"}""")
        closing.awaitSuccess()
        assertEquals(BotEvent.Connection.State.DISCONNECTED, b.lifecycle.state)
        assertEquals(null, b.lastAction)
        b.close()
        val next = peer.start { switchItem("a", 4, WAIT) }
        val request = peer.request("switch_item")
        assertEquals("a", request["id"])
        for (status in listOf("accepted", "completed")) {
            peer.send("""{"event":"action","action":"switch_item","id":"a","generation":2,"request_id":"${request["request_id"]}","status":"$status","terminal":${status == "completed"}}""")
        }
        next.awaitSuccess()
        assertEquals("switch_item", a.lastAction?.action)
    }

    @Test
    @DisplayName("过期会话和上一代回执不能关闭同名新角色，重生只更新本轮状态")
    fun staleSessionCannotDisconnectReplacement() = McbotPeer().use { peer ->
        peer.negotiate()
        val oldKey = peer.spawn()
        val previous = peer.client.session("b")
        peer.send("""{"event":"disconnected","id":"b","generation":1,"request_id":"$oldKey","terminal":true}""")
        previous.ended.get(3, TimeUnit.SECONDS)
        val currentKey = peer.spawn(2)
        val current = peer.client.session("b")
        assertNotSame(previous, current)
        previous.close()
        assertFailsWith<IllegalStateException> { peer.client.command("b", "old", WAIT, owner = previous) }
        assertFailsWith<IllegalStateException> { peer.client.subscribeMessages("b", WAIT, owner = previous) }
        peer.send("""{"event":"respawned","id":"b","generation":1,"game_protocol":763,"spawn_round":3}""")
        peer.send("""{"event":"respawned","id":"b","generation":2,"game_protocol":763,"spawn_round":2}""")
        peer.send("""{"event":"disconnected","id":"b","generation":1,"request_id":"$oldKey"}""")
        val command = peer.start { switchItem("b", 2, WAIT) }
        val request = peer.request("switch_item")
        peer.action(request["request_id"], "switch_item", "accepted", generation = 2)
        peer.action(request["request_id"], "switch_item", "completed", generation = 2)
        command.awaitSuccess()
        assertEquals(BotEvent.Connection("b", 2L, currentKey, 2L, BotEvent.Connection.State.RESPAWNED), current.lifecycle)
        assertEquals(BotEvent.Connection.State.DISCONNECTED, previous.lifecycle.state)
    }

    @Test
    @DisplayName("拒绝不同角色重复使用同一登录名，已连接角色仍可控制")
    fun rejectsDuplicateUsernameWithoutDisturbingOriginal() = McbotPeer().use { peer ->
        peer.negotiate()
        peer.spawn()
        val original = peer.client.session("b")
        val join = peer.start { spawn("another", "demobot", "example.com:25565", 763, WAIT) }
        peer.capabilities()
        val failure = assertFailsWith<ExecutionException> { join.awaitSuccess() }
        assertTrue("用户名已占用" in failure.cause?.message.orEmpty())
        val action = peer.start { switchItem("b", 3, WAIT, owner = original) }
        val slot = peer.request("switch_item")
        peer.action(slot["request_id"], "switch_item", "accepted")
        peer.action(slot["request_id"], "switch_item", "completed")
        action.awaitSuccess()
    }

    @Test
    @DisplayName("进程异常终止唤醒并发关闭者，重复关闭不会再发断开命令")
    fun processTerminationWakesConcurrentClosers() = McbotPeer().use { peer ->
        peer.negotiate()
        peer.spawn()
        val session = peer.client.session("b")
        val first = peer.start { session.close() }
        peer.request("disconnect")
        val other = peer.start {
            try {
                session.close()
            } catch (failure: IllegalStateException) {
                assertTrue("标准输出" in failure.message.orEmpty())
            }
        }
        val ping = peer.start { ping(WAIT) }
        val key = peer.request("ping")["request_id"]
        peer.send("""{"event":"pong","request_id":"$key"}""")
        ping.awaitSuccess()
        peer.events.close()
        assertFailsWith<ExecutionException> { first.awaitSuccess() }
        other.awaitSuccess()
        assertEquals(BotEvent.Connection.State.PROCESS_ENDED, session.lifecycle.state)
        session.close()
    }
}
