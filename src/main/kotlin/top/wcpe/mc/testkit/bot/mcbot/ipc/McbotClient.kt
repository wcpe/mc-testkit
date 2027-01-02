package top.wcpe.mc.testkit.bot.mcbot.ipc

import top.wcpe.mc.testkit.bot.BotEvent
import top.wcpe.mc.testkit.dsl.McbotInventory
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * 每个进程只绑定一个客户端。独占标准输入输出，不读取标准错误，也不接管进程监管。
 * 动作完成仅证明客户端执行结束，业务结果仍由服务端桩判定。
 */
internal class McbotClient(process: Process) : AutoCloseable {
    private class Request(
        val key: String,
        val cmd: String,
        val id: String?,
        val protocol: Long?,
        val stream: McbotStream?,
        val required: Set<String>,
    ) {
        val done = CompletableFuture<McbotFrame>()
        var round = 1L
        var transitionTrigger = false
        var restoring = false
        var generation: Long? = null
        var connectionCheck: String? = null
        var accepted = false
        var session: McbotSession? = null
        var username: String? = null
        var reconnect: ReconnectAttempt? = null
    }

    private class Deadline(timeoutMs: Long) {
        private val start = System.nanoTime()
        private val budget = TimeUnit.MILLISECONDS.toNanos(timeoutMs)

        init {
            require(timeoutMs > 0) { "mcbot 超时必须为正数" }
        }

        fun remaining(): Long = budget - (System.nanoTime() - start)

        fun remainingMs(): Long = TimeUnit.NANOSECONDS.toMillis(remaining()).coerceAtLeast(1L)

        fun <T> await(operation: String, done: CompletableFuture<T>): T {
            try {
                return done.get(remaining(), TimeUnit.NANOSECONDS)
            } catch (failure: ExecutionException) {
                throw failure.cause ?: failure
            } catch (_: TimeoutException) {
                throw TimeoutException("mcbot $operation 超时")
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            }
        }
    }

    private class Reply(val frame: McbotFrame, val session: McbotSession?)

    private class Write(val bytes: ByteArray, val request: Request?)

    private val stdin = process.outputStream
    private val stdout = process.inputStream
    private val writes = ArrayBlockingQueue<Write>(MAX_PENDING)
    private val serial = AtomicLong()
    private val ready = CompletableFuture<Unit>()

    // 锁只保护协议状态与非阻塞入队。读写管道、等待应答均在锁外进行。
    private val lock = Any()
    private val pending = mutableMapOf<String, Request>()
    private val spawned = mutableMapOf<String, Request>()
    private val subscriptions = mutableMapOf<String, McbotStream>()
    private lateinit var applicationVersion: String
    private var negotiated = false
    private var quitting = false
    private var failure: IllegalStateException? = null
    private val writer = thread(name = "mcbot-stdin", isDaemon = true) { writeLoop() }
    private val reader = thread(name = "mcbot-stdout", isDaemon = true) { readLoop() }

    fun negotiate(timeoutMs: Long, expectedVersion: String? = null) {
        val deadline = Deadline(timeoutMs)
        deadline.await("ready", ready)
        check(expectedVersion == null || applicationVersion == expectedVersion) { "mcbot 进程与已校验的程序版本不一致" }
        request(deadline, "negotiate", mapOf("ipc_versions" to listOf(IPC_VERSION)))
    }

    /** 在同一临界区获取资源计数，不保留角色身份、请求内容或订阅正文。 */
    fun resourceCounts(): McbotResources = synchronized(lock) {
        McbotResources(spawned.size, pending.size, subscriptions.size)
    }

    /** 边界采样只统计当前角色，不能将其他玩家仍在等待的请求视为泄漏。 */
    fun resourceCounts(id: String): McbotResources = synchronized(lock) {
        McbotResources(
            if (id in spawned) 1 else 0,
            pending.values.count { it.id == id },
            subscriptions.values.count { it.id == id },
        )
    }

    fun ping(timeoutMs: Long) {
        request(Deadline(timeoutMs), "ping", emptyMap())
    }

    /** 先用所有角色的动作并集检查进程。登录时仍单独检查每个角色及其新连接。 */
    fun preflight(protocol: Int, required: Set<String>, timeoutMs: Long) {
        preflight(protocol, required, Deadline(timeoutMs))
    }

    private fun preflight(protocol: Int, actions: Set<String>, deadline: Deadline) {
        require(actions.all { it in ipcActions }) { "mcbot 场景声明了不受支持的动作" }
        val peerActions = actions.filterNot { it in telemetryRequirements }.toSet()
        request(
            deadline,
            "capabilities",
            mapOf("required_actions" to peerActions),
            protocol = protocol.toLong(),
            required = actions,
        )
    }

    /** 旧调用按消息开关选择默认动作。显式传入时只允许本场景声明的动作，空集表示仅出生。 */
    fun spawn(
        id: String,
        username: String,
        address: String,
        protocol: Int,
        timeoutMs: Long,
        messages: Boolean = false,
        required: Set<String> = if (messages) messageActions.toSet() else requiredActions.toSet(),
    ): McbotSession {
        val deadline = Deadline(timeoutMs)
        require(id.isNotBlank() && username.isNotBlank() && address.isNotBlank() && protocol > 0) { "mcbot 连接参数无效" }
        val actions = required.toSet()
        preflight(protocol, actions, deadline)
        val reply = request(
            deadline,
            "spawn",
            mapOf("username" to username, "addr" to address, "lifecycle_events" to true),
            id,
            protocol.toLong(),
            required = actions,
        )
        return checkNotNull(reply.session) { "mcbot 缺少已通过预检的会话" }
    }

    /** 仅在收到与连接代次匹配的首次出生事件后交付角色。 */
    fun session(id: String): McbotSession = synchronized(lock) {
        val active = spawned[id] ?: throw (failure ?: McbotRoleFailure.disconnected())
        check(!active.restoring) { "mcbot 新世界尚未就绪" }
        active.session?.takeUnless { it.disconnecting } ?: error("mcbot 角色尚未出生或已断开")
    }

    fun switchServer(
        owner: McbotSession,
        command: String,
        ready: String,
        timeoutMs: Long,
        recover: ((Long) -> McbotSession)? = null,
    ): McbotSession {
        require(command.isNotBlank()) { "mcbot 切服命令不能为空" }
        return changeWorld(owner, command, ready, timeoutMs, recover)
    }

    fun respawn(owner: McbotSession, ready: String, timeoutMs: Long): McbotSession =
        changeWorld(owner, null, ready, timeoutMs, null)

    // 先登记目标边界，再发唯一一次触发动作。新世界必须重新预检，且只能消费本轮的业务就绪。
    private fun changeWorld(
        owner: McbotSession,
        command: String?,
        ready: String,
        timeoutMs: Long,
        recover: ((Long) -> McbotSession)?,
    ): McbotSession {
        val deadline = Deadline(timeoutMs)
        val pending = owner.expectTransfer(allowDisconnect = recover != null, respawn = command == null)
        try {
            if (command == null) {
                request(deadline, "respawn", emptyMap(), owner.id, owner = owner, transitionTrigger = true)
            } else {
                request(deadline, "command", mapOf("text" to command), owner.id, owner = owner, transitionTrigger = true)
            }
            val round = deadline.await(if (command == null) "重生" else "切服", pending)
            val current = if (round == null) {
                // 代理断开连接时最多新建一次相同身份，不能重新执行触发命令或先前动作。
                checkNotNull(recover)(deadline.remainingMs()).also {
                    check(it.id == owner.id && it.generation > owner.generation) { "接管没有产生同角色的新连接" }
                }
            } else {
                val (active, next) = synchronized(lock) {
                    val active = checkNotNull(spawned[owner.id]?.takeIf { it.generation == owner.generation && it.round == round }) {
                        "目标世界已失效"
                    }
                    active to checkNotNull(active.session)
                }
                val actions = active.required.filterNot { it in telemetryRequirements }
                val fields = mapOf("required_actions" to actions)
                request(deadline, "capabilities", fields, owner.id, active.protocol, required = active.required, owner = next)
                next
            }
            val arrival = round ?: 1L
            awaitWorldState(current, deadline)
            val stream = subscribeMessages(current.id, deadline.remainingMs(), owner = current)
            try {
                check(stream.round == arrival) { "切服后出生轮次已改变" }
                waitMessage(stream, McbotMatch(ready), 0, deadline.remainingMs())
                check(current.lifecycle.round == arrival && !current.ended.isDone) { "目标就绪消息已失效" }
            } finally {
                if (!Thread.currentThread().isInterrupted) unsubscribe(stream, deadline.remainingMs())
            }
            return publishWorld(current, arrival)
        } finally {
            owner.cancelTransfer(pending)
        }
    }

    fun reconnect(owner: McbotSession, delayMs: Long, attempts: Int, timeoutMs: Long): McbotSession {
        val active = synchronized(lock) {
            checkNotNull(spawned[owner.id]?.takeIf { it.session === owner && !owner.disconnecting }) { "重连的原连接已失效" }
        }
        check("reconnect" in active.required) { "场景未预检重连能力" }
        val deadline = Deadline(timeoutMs)
        val reply = request(
            deadline,
            "disconnect",
            mapOf("generation" to owner.generation, "reconnect" to mapOf("delay_ms" to delayMs, "max_attempts" to attempts)),
            owner.id,
            protocol = active.protocol,
            required = active.required,
            owner = owner,
        )
        val current = checkNotNull(reply.session) { "重连未产生新会话" }
        awaitWorldState(current, deadline)
        return publishWorld(current, 1L)
    }

    /** 只允许完成本轮核验的调用方开放动作，不能放行核验期间再次切换的会话。 */
    private fun publishWorld(current: McbotSession, round: Long): McbotSession = synchronized(lock) {
        val active = checkNotNull(spawned[current.id]) { "新连接已结束" }
        check(active.session === current && active.round == round && !current.ended.isDone) { "目标世界已失效" }
        active.restoring = false
        current
    }

    private fun disconnect(session: McbotSession) {
        val deadline = Deadline(5000L)
        synchronized(lock) {
            // disconnect 帧只接受 id。持锁核对实际会话并排队，旧引用不得影响同名新连接。
            if (spawned[session.id]?.session !== session) return
            if (!quitting && !session.disconnecting) {
                val bytes = encodeCommand(
                    mapOf("cmd" to "disconnect", "id" to session.id, "ipc_version" to IPC_VERSION, "request_id" to nextKey()),
                )
                check(writes.offer(Write(bytes, null))) { "mcbot 断开队列已满" }
                session.disconnecting = true
            }
        }
        // 断开终态沿用最初的 spawn 请求号，不能按 disconnect 的新请求号等待。
        deadline.await("disconnect", session.ended)
    }

    fun subscribeMessages(id: String, timeoutMs: Long, capture: Boolean = false, owner: McbotSession? = null): McbotMessages {
        val stream = synchronized(lock) {
            val active = spawned[id] ?: throw (failure ?: McbotRoleFailure.disconnected())
            McbotMessages(id, checkNotNull(active.generation), active.round, nextKey(), if (capture) McbotInbox() else null)
        }
        val fields = mapOf("category" to "message", "subscription_id" to stream.subscription)
        request(Deadline(timeoutMs), "subscribe", fields, id, stream = stream, owner = owner)
        return stream
    }

    fun subscribePayload(id: String, channel: String, timeoutMs: Long, owner: McbotSession? = null): McbotPayloads {
        val stream = synchronized(lock) {
            val active = spawned[id] ?: throw (failure ?: McbotRoleFailure.disconnected())
            McbotPayloads(id, checkNotNull(active.generation), active.round, nextKey(), channel)
        }
        val fields = mapOf("category" to "payload", "channel" to channel, "subscription_id" to stream.subscription)
        request(Deadline(timeoutMs), "subscribe", fields, id, stream = stream, owner = owner)
        return stream
    }

    fun subscribeTelemetry(
        id: String,
        category: String,
        timeoutMs: Long,
        owner: McbotSession? = null,
    ): McbotTelemetry {
        require(category == "position_correction" || category == "block_change") { "mcbot 遥测类别不受支持" }
        val stream = synchronized(lock) {
            val active = spawned[id] ?: throw (failure ?: McbotRoleFailure.disconnected())
            McbotTelemetry(id, checkNotNull(active.generation), active.round, nextKey(), category)
        }
        val fields = mapOf("category" to category, "subscription_id" to stream.subscription)
        request(Deadline(timeoutMs), "subscribe", fields, id, stream = stream, owner = owner)
        return stream
    }

    fun unsubscribeMessages(stream: McbotMessages, timeoutMs: Long) {
        unsubscribe(stream, timeoutMs)
    }

    fun unsubscribe(stream: McbotStream, timeoutMs: Long) {
        val fields = mapOf("subscription_id" to stream.subscription)
        request(Deadline(timeoutMs), "unsubscribe", fields, stream.id, stream = stream)
        // 即使最后一个步骤没有消费队列，也不能把订阅溢出当作完整交付。
        if (stream is McbotPayloads) stream.checkOverflow()
    }

    fun registerChannel(id: String, channel: String, timeoutMs: Long, owner: McbotSession? = null) {
        request(Deadline(timeoutMs), "register_channel", mapOf("channel" to channel, "generation" to generation(id)), id, owner = owner)
    }

    fun unregisterChannel(id: String, channel: String, timeoutMs: Long, owner: McbotSession? = null) {
        request(Deadline(timeoutMs), "unregister_channel", mapOf("channel" to channel, "generation" to generation(id)), id, owner = owner)
    }

    fun nextCommandId(): String = "mctk-cmd-" + serial.incrementAndGet()

    fun sendPayload(
        id: String,
        channel: String,
        data: ByteArray,
        timeoutMs: Long,
        owner: McbotSession? = null,
        listener: McbotPayloads? = null,
    ) {
        require(data.size <= 32767) { "插件消息超过发送上限" }
        request(
            Deadline(timeoutMs),
            "send_payload",
            mapOf(
                "channel" to channel,
                "generation" to generation(id),
                "data_base64" to java.util.Base64.getEncoder().encodeToString(data),
            ),
            id,
            stream = listener,
            owner = owner,
        )
    }

    /** 增量只负责唤醒，每次重查先核对玩家窗口 0，再按需读取当前活动容器。 */
    fun inventory(owner: McbotSession, expected: McbotInventory, wait: Boolean, timeoutMs: Long): InventorySnapshot {
        val deadline = Deadline(timeoutMs)
        val stream = McbotInventoryStream(owner.id, owner.generation, owner.lifecycle.round, nextKey())
        val fields = mapOf("category" to stream.category, "subscription_id" to stream.subscription)
        request(deadline, "subscribe", fields, owner.id, stream = stream, owner = owner)
        try {
            while (deadline.remaining() > 0) {
                val frame = request(
                    deadline,
                    "inventory",
                    mapOf("generation" to owner.generation),
                    owner.id,
                    stream = stream,
                    owner = owner,
                ).frame
                val result = if (expected.container) {
                    val number = (frame["inventory"] as? Map<*, *>)?.get("active_window_id") as? Long
                    frame.inventorySnapshot()
                    if (number == null || number !in 1L..Int.MAX_VALUE.toLong()) {
                        null
                    } else {
                        request(
                            deadline,
                            "inventory",
                            mapOf("generation" to owner.generation, "window_id" to number),
                            owner.id,
                            stream = stream,
                            owner = owner,
                        ).frame.inventorySnapshot(number)
                    }
                } else {
                    frame.inventorySnapshot()
                }
                if (result != null && stream.current(result) && result.matches(expected)) {
                    unsubscribe(stream, deadline.remainingMs())
                    check(!owner.ended.isDone && owner.lifecycle.round == stream.round) { "背包所属连接或出生轮次已失效" }
                    return result
                }
                check(wait) { "mcbot 背包快照未满足条件，修订号 ${result?.revision}" }
                if (!stream.awaitChange(deadline.remaining())) break
            }
            throw TimeoutException("mcbot 等待背包变化超时")
        } finally {
            // 超时或调用线程中断时也必须移除本地路由。尽力发送退订，但不延长业务等待。
            synchronized(lock) {
                stream.close()
                if (subscriptions.remove(stream.subscription) === stream && !quitting && failure == null) {
                    val command = mapOf(
                        "cmd" to "unsubscribe",
                        "request_id" to nextKey(),
                        "ipc_version" to IPC_VERSION,
                        "id" to stream.id,
                        "generation" to stream.generation,
                        "subscription_id" to stream.subscription,
                    )
                    if (!writes.offer(Write(encodeCommand(command), null))) stop(IllegalStateException("mcbot 取消队列已满"))
                }
            }
        }
    }

    private fun generation(id: String): Long = synchronized(lock) {
        spawned[id]?.generation ?: throw (failure ?: McbotRoleFailure.disconnected())
    }

    /** 在发起动作前取得连接的接收进度。实时队列可能丢样本，不能用最后一个推送代替。 */
    fun messageCursor(stream: McbotMessages, timeoutMs: Long): Long {
        val event = request(Deadline(timeoutMs), "capabilities", emptyMap(), stream.id, stream = stream)
        return stream.snapshotCursor(event.frame)
    }

    fun waitMessage(stream: McbotMessages, match: McbotMatch, afterCursor: Long, timeoutMs: Long): Long {
        require(afterCursor >= 0) { "mcbot 消息游标不能为负" }
        val fields = match.fields(stream.round, afterCursor)
        val event = request(Deadline(timeoutMs), WAIT_MESSAGE, fields, stream.id, stream = stream)
        return match.matchedCursor(event.frame, stream.round, afterCursor)
    }

    private fun awaitWorldState(owner: McbotSession, deadline: Deadline) {
        val round = owner.lifecycle.round
        while (deadline.remaining() > 0) {
            val frame = request(deadline, "state", mapOf("generation" to owner.generation), owner.id, owner = owner).frame
            if (frame.readyPosition(round) != null) return
            Thread.sleep(minOf(50L, deadline.remainingMs()))
        }
        throw TimeoutException("mcbot 新世界位置快照未就绪")
    }

    /** 轮询服务端权威状态快照，避免只依赖可能早于订阅到达的增量校正事件。 */
    fun waitStateAt(
        id: String,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        timeoutMs: Long,
        owner: McbotSession? = null,
    ) {
        require(listOf(x, y, z, radius).all(Double::isFinite) && radius >= 0.0) { "mcbot 状态目标无效" }
        val deadline = Deadline(timeoutMs)
        val bound = owner ?: session(id)
        val round = bound.lifecycle.round
        while (true) {
            val frame = request(
                deadline,
                "state",
                mapOf("generation" to generation(id)),
                id,
                owner = bound,
            ).frame
            val position = frame.readyPosition(round)
            if (position != null) {
                val (px, py, pz) = position
                val dx = px - x
                val dy = py - y
                val dz = pz - z
                if (dx * dx + dy * dy + dz * dz <= radius * radius) return
            }
            Thread.sleep(minOf(100L, deadline.remainingMs()))
        }
    }

    /** 只允许用产生目标的同一条有效订阅执行，旧订阅即使编号复用也不能发送动作。 */
    fun interactEntity(owner: McbotSession, stream: McbotPayloads, entityId: Int, timeoutMs: Long) {
        require(entityId >= 0) { "实体编号无效" }
        request(Deadline(timeoutMs), "interact_entity", mapOf("entity" to entityId), owner.id, stream = stream, owner = owner)
    }

    fun switchItem(id: String, slot: Int, timeoutMs: Long, stream: McbotMessages? = null, owner: McbotSession? = null) {
        require(slot in 0..8) { "mcbot 快捷栏槽位须为 0 到 8" }
        request(Deadline(timeoutMs), "switch_item", mapOf("slot" to slot), id, stream = stream, owner = owner)
    }

    fun command(id: String, text: String, timeoutMs: Long, stream: McbotMessages? = null, owner: McbotSession? = null) {
        require(text.isNotBlank()) { "mcbot 命令不能为空" }
        request(Deadline(timeoutMs), "command", mapOf("text" to text), id, stream = stream, owner = owner)
    }

    fun chat(id: String, text: String, timeoutMs: Long, stream: McbotMessages? = null, owner: McbotSession? = null) {
        require(text.isNotEmpty()) { "mcbot 聊天内容不能为空" }
        request(Deadline(timeoutMs), "chat", mapOf("message" to text), id, stream = stream, owner = owner)
    }

    fun moveTo(
        id: String,
        x: Double,
        y: Double,
        z: Double,
        radius: Double,
        timeoutMs: Long,
        stream: McbotStream? = null,
        owner: McbotSession? = null,
    ) {
        request(
            Deadline(timeoutMs),
            "move_to",
            mapOf("x" to x, "y" to y, "z" to z, "radius" to radius),
            id,
            stream = stream,
            owner = owner,
        )
    }

    fun look(
        id: String,
        yaw: Double,
        pitch: Double,
        timeoutMs: Long,
        stream: McbotStream? = null,
        owner: McbotSession? = null,
    ) {
        request(
            Deadline(timeoutMs),
            "look",
            mapOf("yaw" to yaw, "pitch" to pitch),
            id,
            stream = stream,
            owner = owner,
        )
    }

    /** 等待对应的退出回执，读线程继续排空管道直到文件尾或显式关闭。 */
    fun quit(timeoutMs: Long) {
        request(Deadline(timeoutMs), "quit", emptyMap())
    }

    private fun request(
        deadline: Deadline,
        cmd: String,
        fields: McbotFrame,
        id: String? = null,
        protocol: Long? = null,
        stream: McbotStream? = null,
        required: Set<String> = emptySet(),
        owner: McbotSession? = null,
        transitionTrigger: Boolean = false,
    ): Reply {
        val request = Request(nextKey(), cmd, id, protocol, stream, required)
        val frame = buildMap {
            putAll(fields)
            put("cmd", cmd)
            put("request_id", request.key)
            if (cmd != "negotiate") put("ipc_version", IPC_VERSION)
            if (id != null) put("id", id)
            if (protocol != null && cmd != "disconnect") put("game_protocol", protocol)
            if (stream != null && cmd in STREAM_WITH_GENERATION) put("generation", stream.generation)
            if (cmd in ipcActions && cmd !in telemetryRequirements) {
                put("timeout_ms", TimeUnit.NANOSECONDS.toMillis(deadline.remaining()).coerceIn(1L, MAX_ACTION_MS))
            }
        }
        val bytes = encodeCommand(frame)
        synchronized(lock) {
            failure?.let { throw it }
            check(!quitting) { "mcbot 正在退出" }
            check(pending.size < MAX_PENDING) { "mcbot 在途请求过多" }
            if (cmd == "negotiate") {
                check(!negotiated && pending.isEmpty()) { "mcbot 重复协商" }
            } else {
                check(negotiated) { "mcbot 尚未完成协商" }
            }
            check(id == null || spawned[id]?.session?.disconnecting != true) { "mcbot 角色正在断开" }
            if (spawned[id]?.restoring == true) {
                // 业务动作在当前世界快照和就绪核验结束前均不得入队。
                check(cmd in RESTORE_COMMANDS && (cmd != "subscribe" || stream is McbotMessages)) {
                    "mcbot 世界恢复期间禁止发送动作"
                }
            }
            if (cmd == "capabilities" && owner != null) request.generation = owner.generation
            if (cmd == "spawn") {
                val username = fields["username"] as String
                val duplicate = (spawned.values.asSequence() + pending.values.asSequence()).any {
                    it.cmd == cmd && (it.id == id || username.equals(it.username, ignoreCase = true))
                }
                check(!duplicate) { "mcbot 标识或用户名已占用" }
                request.username = username
            }
            // 动作帧没有代次字段，必须在入队的同一临界区挡住旧会话。
            if ((owner != null || stream != null) && spawned[id] == null) throw McbotRoleFailure.disconnected()
            check(owner == null || spawned[id]?.session === owner) { "mcbot 角色会话已失效" }
            if (cmd in ipcActions || cmd == "subscribe") {
                val active = spawned[id] ?: throw (failure ?: McbotRoleFailure.disconnected())
                val action = if (cmd == "subscribe") {
                    when (fields["category"]) {
                        "inventory" -> "inventory"
                        "payload" -> payloadActions.first()
                        "message" -> WAIT_MESSAGE
                        else -> null
                    }
                } else {
                    cmd
                }
                if (action != null) {
                    check(action in active.required) { "mcbot 动作 $action 未通过本次场景预检" }
                }
                request.generation = active.generation
            }
            if (stream != null) {
                val active = spawned[id]
                check(id == stream.id) { "订阅不属于当前角色" }
                check(active?.generation == stream.generation && (cmd == "unsubscribe" || active.round == stream.round)) {
                    "mcbot 消息连接代次或出生轮次已失效"
                }
                if (cmd == "subscribe") {
                    fun duplicate(other: McbotStream?): Boolean =
                        other != null && other.id == id && other.category == stream.category &&
                            (stream !is McbotPayloads || other !is McbotPayloads || stream.channel == other.channel)
                    check(
                        subscriptions.values.none(::duplicate) &&
                            pending.values.none { it.cmd == cmd && duplicate(it.stream) },
                    ) { "mcbot ${stream.category} 订阅已存在" }
                } else {
                    check(subscriptions[stream.subscription] === stream) { "mcbot ${stream.category} 订阅已结束" }
                }
                request.generation = stream.generation
            }
            request.transitionTrigger = transitionTrigger
            if (request.generation != null) request.round = checkNotNull(spawned[id]).round
            if (deadline.remaining() <= 0) throw TimeoutException("mcbot $cmd 超时")
            if (Thread.currentThread().isInterrupted) throw InterruptedException("mcbot $cmd 已中断")
            check(writes.offer(Write(bytes, request))) { "mcbot 写入队列已满" }
            if (transitionTrigger) checkNotNull(spawned[id]).restoring = true
            if (cmd == "disconnect") {
                val former = checkNotNull(owner)
                request.reconnect = ReconnectAttempt(former)
                request.username = spawned[id]?.username
                former.disconnecting = true
            }
            pending[request.key] = request
            if (cmd == "quit") quitting = true
        }
        try {
            return Reply(deadline.await(cmd, request.done), request.session)
        } finally {
            synchronized(lock) {
                if (pending.remove(request.key) != null) abandon(request)
            }
        }
    }

    // 超时或调用方取消后不重放。取消本身使用新的请求标识，不能延长原调用的等待。
    private fun abandon(request: Request) {
        request.done.cancel(false)
        if (quitting) return
        val fields = when (request.cmd) {
            "spawn", "disconnect" -> mapOf("cmd" to "disconnect")
            WAIT_MESSAGE -> mapOf("cmd" to "cancel", "target_request_id" to request.key, "generation" to request.generation)
            "subscribe" -> mapOf(
                "cmd" to "unsubscribe",
                "subscription_id" to request.stream?.subscription,
                "generation" to request.generation,
            )
            in telemetryRequirements -> return
            in ipcActions -> mapOf("cmd" to "cancel", "target_request_id" to request.key)
            else -> return
        }
        val bytes = encodeCommand(fields + mapOf("request_id" to nextKey(), "id" to request.id, "ipc_version" to IPC_VERSION))
        if (!writes.offer(Write(bytes, null))) stop(IllegalStateException("mcbot 取消队列已满"))
    }

    private fun nextKey() = "req-" + serial.incrementAndGet()

    private fun receive(event: McbotFrame): Boolean = synchronized(lock) {
        if (failure != null) return false
        val type = event["event"]
        if (event["fatal"] == true) throw event.failure("IPC")
        if (!ready.isDone) {
            check(type == "ready") { "mcbot 首帧必须是 ready" }
            applicationVersion = event.handshakeVersion()
            ready.complete(Unit)
            return true
        }
        val key = event["request_id"] as? String
        val id = event["id"] as? String
        val generation = event["generation"] as? Long
        if (type == "inventory" && key == null) {
            val listener = subscriptions[event["subscription_id"] as? String] as? McbotInventoryStream
            listener?.receive(event)
            return true
        }
        if (type == "telemetry") {
            val listener = subscriptions[event["subscription_id"] as? String] as? McbotTelemetry
            listener?.receive(event)
            return true
        }
        if (type == "message" || type == "payload") {
            subscriptions.values.firstOrNull { it.matches(event) }?.receive(event)
            return true
        }
        if (type == "respawned") {
            val active = spawned[id] ?: pending.values.firstOrNull { it.id == id && it.connectionCheck != null }
            val round = event["spawn_round"] as? Long
            if (
                active != null && active.generation == generation && round != null && round > active.round &&
                event["game_protocol"] == active.protocol
            ) {
                active.round = round
                active.session?.let { previous ->
                    active.session = McbotSession(previous.id, previous.generation, active.key, ::disconnect).apply { respawn(round) }
                    previous.respawn(round, event["reason"] as? String)
                    previous.retire()
                    invalidateWorld(previous, round)
                }
            }
            return true
        }
        if (type == "disconnected") {
            val active = spawned[id]
            if (active != null && active.generation == generation && (key == null || key == active.key)) {
                spawned.remove(id)
                subscriptions.entries.removeIf {
                    if (it.value.id != id) return@removeIf false
                    it.value.close(McbotRoleFailure.disconnected())
                    true
                }
                active.session?.finish()
                pending.values.filter { it.id == id && it.generation == generation }.forEach {
                    finish(it, McbotRoleFailure.disconnected())
                }
                return true
            }
        }
        // 策略命令在旧代断开之后继续存活，单次拨号失败不代表本次策略的终态。
        val reconnect = if (type == "spawned" && key == null) {
            pending.values.firstOrNull { it.reconnect != null && it.id == id && it.generation == generation }
        } else {
            pending[key]?.takeIf { it.reconnect != null }
        }
        if (reconnect != null && reconnect.id == id) {
            try {
                val transition = checkNotNull(reconnect.reconnect)
                if (type in ERRORS) throw event.failure("重连")
                if (transition.receive(event, reconnect.protocol)) {
                    checkConnection(reconnect)
                }
                reconnect.generation = transition.connected
            } catch (invalid: IllegalStateException) {
                finish(reconnect, invalid)
                abandon(reconnect)
            }
            return true
        }
        // 连接预检只有能力回执与拒绝帧使用新请求号，生命周期仍按原出生请求分流。
        if (key != null && (type == "capabilities" || type in ERRORS)) {
            val preflight = pending[key]?.takeIf { it.cmd == "capabilities" && it.stream == null }
                ?: pending.values.firstOrNull { it.connectionCheck == key }
            if (preflight != null) {
                receiveCapabilities(preflight, event)
                return true
            }
        }
        // 首次位置确认不带请求标识。仅在对应 connected 已绑定代次后才有资格预检连接。
        val request = if ((type == "spawned" || type == "disconnected") && key == null && generation != null) {
            pending.values.firstOrNull { it.cmd == "spawn" && it.id == id && it.generation == generation }
        } else {
            pending[key]
        }
        if (request == null) {
            if (type == "exiting") throw event.failure("意外退出")
            if (key == null && type in ERRORS) throw event.failure("IPC")
            return true
        }
        if (id != null && id != request.id) return true
        if ("generation" in event && request.generation != null && request.generation != generation) return true
        // 有些协议回执不携带轮次，只能结合请求号和本地所有者检查；若携带则必须一致。
        if (type in ROUND_REPLIES && "spawn_round" in event && event["spawn_round"] != request.round) return true
        when {
            type == "action_error" && request.cmd in ipcActions && id == request.id &&
                generation != null && generation == request.generation -> finish(request, event.actionFailure(request.cmd))
            type in ERRORS -> finish(request, event.failure(request.cmd))
            type == "pong" && request.cmd == "ping" -> finish(request)
            request.stream != null && type in STREAM_REPLIES && id == request.id && generation == request.generation ->
                receiveStreamReply(request, request.stream, event)
            type == "negotiated" && request.cmd == "negotiate" -> {
                event.handshakeVersion(applicationVersion)
                negotiated = true
                finish(request)
            }
            type == "connect_failed" && request.cmd == "spawn" && request.generation == null ->
                finish(request, event.connectFailure())
            request.cmd == "spawn" && id == request.id -> when (type) {
                "connect_failed", "disconnected" -> finish(request, event.failure(request.cmd))
                "connected" -> {
                    check(generation != null && generation > 0 && event["game_protocol"] == request.protocol) {
                        "mcbot 连接代次或游戏协议无效"
                    }
                    request.generation = generation
                }
                "spawned" -> if (
                    generation != null && generation == request.generation && event["game_protocol"] == request.protocol &&
                    event["spawn_round"] == 1L && request.connectionCheck == null
                ) {
                    checkConnection(request)
                }
            }
            type == "action" && request.cmd in ipcActions && event["action"] == request.cmd &&
                id == request.id && generation == request.generation -> receiveAction(request, event)
            type == "inventory" && request.cmd == "inventory" && id == request.id && generation == request.generation &&
                event["subscription_id"] == null -> finish(request, reply = event)
            type == "state" && request.cmd == "state" && id == request.id && generation == request.generation ->
                finish(request, reply = event)
            type == "exiting" && request.cmd == "quit" -> {
                check(event["reason"] == "quit") { "mcbot 退出原因不符" }
                finish(request)
                return false
            }
        }
        true
    }

    // 读线程只做非阻塞失效处理。切换命令本身、连接控制和已在途的退订仍有各自的终态。
    private fun invalidateWorld(previous: McbotSession, round: Long) {
        val expired = pending.values.filter {
            it.id == previous.id && it.generation == previous.generation && it.round < round &&
                !it.transitionTrigger && it.cmd != "unsubscribe" && it.cmd != "disconnect"
        }
        for (old in expired) {
            finish(old, IllegalStateException("mcbot 出生轮次已变化"))
            abandon(old)
        }
        val retired = subscriptions.values.filter {
            it.id == previous.id && it.generation == previous.generation && it.round < round
        }
        for (stream in retired) {
            stream.close(IllegalStateException("mcbot 出生轮次已变化"))
            if (pending.values.any { it.cmd == "unsubscribe" && it.stream === stream }) continue
            subscriptions.remove(stream.subscription)
            val fields = mapOf(
                "cmd" to "unsubscribe",
                "id" to stream.id,
                "generation" to stream.generation,
                "request_id" to nextKey(),
                "subscription_id" to stream.subscription,
                "ipc_version" to IPC_VERSION,
            )
            check(writes.offer(Write(encodeCommand(fields), null))) { "mcbot 退订队列已满" }
        }
    }

    // 读线程只入队。保留原出生请求及其时限，断线仍按原请求号关联，超时或中断走原断开路径。
    private fun checkConnection(request: Request) {
        val key = nextKey()
        val fields = mapOf(
            "cmd" to "capabilities",
            "request_id" to key,
            "ipc_version" to IPC_VERSION,
            "id" to request.id,
            "game_protocol" to request.protocol,
            "required_actions" to request.required.filterNot { it in telemetryRequirements },
        )
        check(writes.offer(Write(encodeCommand(fields), request))) { "mcbot 写入队列已满" }
        request.connectionCheck = key
    }

    private fun receiveCapabilities(request: Request, event: McbotFrame) {
        try {
            event.checkCapabilities(checkNotNull(request.protocol), applicationVersion, request.required, request.id, request.generation)
            if (request.cmd == "spawn" || request.reconnect != null) {
                val id = checkNotNull(request.id)
                val session = McbotSession(id, checkNotNull(request.generation), request.key, ::disconnect)
                if (request.round > 1) session.respawn(request.round)
                request.restoring = request.reconnect != null
                request.session = session
                spawned[id] = request
            }
            finish(request)
        } catch (invalid: IllegalStateException) {
            finish(request, invalid)
            if (request.cmd == "spawn" || request.reconnect != null) abandon(request)
        }
    }

    private fun receiveStreamReply(request: Request, stream: McbotStream, event: McbotFrame) {
        if (request.cmd == "capabilities" && event["event"] == "capabilities") {
            finish(request, reply = event)
            return
        }
        if (!stream.matches(event)) return
        when {
            request.cmd == "subscribe" && event["event"] == "subscribed" -> subscriptions[stream.subscription] = stream
            request.cmd == "unsubscribe" && event["event"] == "unsubscribed" -> {
                if (stream is McbotMessages) stream.recordDrops(event)
                subscriptions.remove(stream.subscription)
                // 正常退订允许调用方读完已收到的消息，失效与断连才清空收件箱。
                if (stream !is McbotMessages) stream.close(IllegalStateException("订阅已取消"))
            }
            else -> return
        }
        finish(request)
    }

    private fun receiveAction(request: Request, event: McbotFrame) {
        val status = event["status"]
        val outcome = when {
            status == "accepted" && event["terminal"] != true -> BotEvent.Action.Status.ACCEPTED
            event["terminal"] != true -> return
            status == "completed" && request.accepted -> BotEvent.Action.Status.COMPLETED
            status == "failed" -> BotEvent.Action.Status.FAILED
            status == "cancelled" -> BotEvent.Action.Status.CANCELLED
            status == "timeout" -> BotEvent.Action.Status.TIMEOUT
            else -> return finish(request, IllegalStateException("mcbot 动作终态无效或缺少受理回执"))
        }
        spawned[request.id]?.takeIf { it.round == request.round }?.session?.action(request.key, request.cmd, outcome)
        when (outcome) {
            BotEvent.Action.Status.ACCEPTED -> request.accepted = true
            BotEvent.Action.Status.COMPLETED -> finish(request, reply = event)
            BotEvent.Action.Status.TIMEOUT -> finish(request, event.failure(request.cmd + " timeout"))
            else -> finish(request, event.actionFailure(request.cmd + " " + status))
        }
    }

    private fun finish(request: Request, error: IllegalStateException? = null, reply: McbotFrame = emptyMap()) {
        pending.remove(request.key)
        if (error == null) request.done.complete(reply) else request.done.completeExceptionally(error)
    }

    private fun writeLoop() {
        try {
            stdin.use { output ->
                while (!Thread.currentThread().isInterrupted) {
                    val write = writes.take()
                    if (write.request?.done?.isDone == true) continue
                    output.write(write.bytes)
                    output.flush()
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: IOException) {
            stop(IllegalStateException("mcbot 标准输入写入失败"))
        }
    }

    private fun readLoop() {
        try {
            stdout.use { input ->
                try {
                    readEvents(input, ::receive)
                    stop(IllegalStateException("mcbot 标准输出已结束"))
                } catch (invalid: IllegalStateException) {
                    stop(invalid)
                }
                // 即使协商失败或帧损坏也要继续读取，否则子进程可能堵在写管道上。
                input.transferTo(OutputStream.nullOutputStream())
            }
        } catch (_: IOException) {
            stop(IllegalStateException("mcbot 标准输出读取失败"))
        }
    }

    private fun stop(cause: IllegalStateException) {
        synchronized(lock) {
            if (failure != null) return
            failure = cause
            ready.completeExceptionally(cause)
            pending.values.forEach { it.done.completeExceptionally(cause) }
            pending.clear()
            spawned.values.forEach { it.session?.finish(cause) }
            spawned.clear()
            subscriptions.values.forEach { it.close(cause) }
            subscriptions.clear()
            writes.clear()
        }
        writer.interrupt()
    }

    override fun close() {
        stop(IllegalStateException("mcbot 客户端已关闭"))
        reader.interrupt()
        stdout.close()
    }

    companion object {
        const val MAX_PENDING = 32
        private const val MAX_ACTION_MS = 86_400_000L
        private val ROUND_REPLIES = setOf("inventory", "action", "action_error")
        private val RESTORE_COMMANDS = setOf("state", "capabilities", "subscribe", "unsubscribe", WAIT_MESSAGE)
        private val STREAM_WITH_GENERATION = setOf("subscribe", "unsubscribe", WAIT_MESSAGE)
        private val STREAM_REPLIES = setOf("subscribed", "unsubscribed", "capabilities")
        private val ERRORS = setOf("protocol_error", "action_error")
    }
}

internal data class McbotResources(val connections: Int, val requests: Int, val subscriptions: Int)

/** 同一连接可以多次切换世界。即便坐标完全相同，也只接纳当前出生轮次的权威读数。 */
internal fun McbotFrame.readyPosition(round: Long): Triple<Double, Double, Double>? {
    val state = this["state"] as? Map<*, *> ?: error("mcbot 状态快照缺少 state")
    if (state["status"] != "ready" || state["ready"] != true || state["spawn_round"] != round) return null
    if ("spawn_round" in this && this["spawn_round"] != round) return null
    val point = state["position"] as? Map<*, *> ?: return null
    return Triple(
        point.positionNumber("x") ?: return null,
        point.positionNumber("y") ?: return null,
        point.positionNumber("z") ?: return null,
    )
}
