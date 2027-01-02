package top.wcpe.mc.testkit.bot.mcbot.ipc

internal const val IPC_VERSION = 1L
internal val requiredActions = listOf("switch_item", "command")
internal val playerActions = listOf("chat", "look", "move_to")
internal val payloadActions = listOf("register_channel", "unregister_channel", "send_payload")
internal val telemetryRequirements = listOf("inventory", "reconnect", "telemetry:position_correction", "telemetry:block_change", "state")

internal const val WAIT_MESSAGE = "wait_message"
internal val messageActions = requiredActions + playerActions + WAIT_MESSAGE
internal val ipcActions = messageActions + payloadActions + telemetryRequirements + listOf("respawn", "interact_entity")
private val lifecycleEvents = listOf("login", "connected", "spawned", "respawned", "disconnected")
private val messageEvents = listOf("message", "subscribed", "unsubscribed")

/** 固定版本由制品解析器校验。这里核对同一进程在各阶段报告的版本。 */
internal fun McbotFrame.handshakeVersion(expected: String? = null): String {
    val version = this["application_version"] as? String
    check(this["transport"] == "stdio-json" && !version.isNullOrBlank()) {
        "mcbot 缺少应用版本或传输通道错误"
    }
    check((this["supported_ipc_versions"] as? List<*>)?.contains(IPC_VERSION) == true) {
        "mcbot 控制协议版本无交集，需要 IPC v$IPC_VERSION"
    }
    if (expected != null) {
        check(version == expected) { "mcbot 协商的应用版本不匹配" }
        check(this["ipc_version"] == IPC_VERSION) { "mcbot 协商的 IPC 版本不匹配" }
    }
    return version
}

internal fun McbotFrame.checkCapabilities(
    protocol: Long,
    applicationVersion: String,
    required: Set<String>,
    id: String?,
    generation: Long?,
) {
    val stage = if (id == null) "离线预检" else "连接预检"
    if (this["event"] != "capabilities") {
        // 旧进程可能只返回拒绝的下标，始终从本次请求中定位，不能回显对端的动作名。
        val index = this["required_action_index"] as? Long
        val name = index?.takeIf { it in 0L until required.size.toLong() }?.let { required.elementAt(it.toInt()) }
        throw failure(stage + (name?.let { " 动作 $it" } ?: ""))
    }
    val caps = this["capabilities"] as? Map<*, *> ?: error("mcbot $stage 缺少能力清单")
    check(this["id"] == id) { "mcbot $stage 角色标识不匹配" }
    val scope = if (id == null) "offline" else "connection"
    check(caps["scope"] == scope) { "mcbot $stage 能力范围不符" }
    // 无动作的查询遇到已断开的角色时，对端可返回不带代次的连接清单。
    if (id != null) check(caps["connection_state"] == "connected") { "mcbot $stage 连接已失效 (ACTION_NOT_CONNECTED)" }
    check(this["generation"] == generation) { "mcbot $stage 连接代次不匹配" }
    check(caps["application_version"] == applicationVersion) { "mcbot $stage 应用版本与进程不符" }
    check(this["ipc_version"] == IPC_VERSION && caps["ipc_version"] == IPC_VERSION && caps["transport"] == "stdio-json") {
        "mcbot $stage IPC 版本或传输通道不匹配"
    }
    check(this["game_protocol"] == protocol && caps["game_protocol"] == protocol && caps["protocol_supported"] == true) {
        "mcbot $stage 不支持或未选中目标游戏协议 $protocol，请检查后端版本"
    }
    if (id != null) check(caps["session_ready"] == true) { "mcbot $stage 会话暂未就绪 (ACTION_NOT_READY)" }
    caps.checkEvents(stage, required)
    caps.checkActions(stage, required, id != null)
}

private fun Map<*, *>.checkEvents(stage: String, required: Set<String>) {
    val events = (this["events"] as? List<*>).orEmpty()
    fun requireEvent(name: String) = check(name in events) { "mcbot $stage 缺少事件 $name" }

    lifecycleEvents.forEach(::requireEvent)
    if (required.isNotEmpty()) requireEvent("action")
    if (WAIT_MESSAGE in required) {
        messageEvents.forEach(::requireEvent)
        val categories = (this["event_stream"] as? Map<*, *>)?.get("categories") as? List<*>
        val history = this["message_history"] as? Map<*, *>
        check(categories?.contains("message") == true && (history?.get("max_messages") as? Long ?: 0) > 0) {
            "mcbot $stage 缺少消息订阅或历史能力，请使用 v0.35.0 或更高版本"
        }
    }
    if (required.any { it in payloadActions }) {
        requireEvent("payload")
        requireEvent("subscribed")
        requireEvent("unsubscribed")
        val stream = this["event_stream"] as? Map<*, *>
        val categories = stream?.get("categories") as? List<*>
        check(stream?.get("payload_encoding") == "base64") { "mcbot $stage 缺少 payload 的 Base64 编码能力" }
        check(categories?.contains("payload") == true) { "mcbot 缺少插件消息订阅能力，请使用支持 IPC payload 的固定发行版" }
    }
    required.filter { it in telemetryRequirements }.forEach { requirement ->
        if (requirement == "reconnect") {
            requireEvent("reconnect")
            return@forEach
        }
        if (requirement == "inventory") {
            requireEvent("inventory")
            requireEvent("subscribed")
            requireEvent("unsubscribed")
        } else {
            requireEvent("telemetry")
        }
        val category = requirement.removePrefix("telemetry:")
        val categories = (this["event_stream"] as? Map<*, *>)?.get("categories") as? List<*>
        check(categories?.contains(category) == true) { "mcbot 缺少 $category 遥测能力，请使用支持状态订阅的固定发行版" }
    }
}

private fun Map<*, *>.checkActions(stage: String, required: Set<String>, connected: Boolean) {
    val actions = (this["actions"] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
    for (name in required) {
        if (name in telemetryRequirements) continue
        val action = actions.singleOrNull { it["name"] == name }
        check(action != null && action["protocol_supported"] == true && action["supports_async"] == true) {
            "mcbot $stage 缺少 $name 异步动作能力 (ACTION_UNSUPPORTED)"
        }
        // 离线时所有依赖连接的动作都不可用。出生后还要检查本代会话的实际准入结果。
        if (connected && action["available"] != true) {
            val code = (action["unavailable_reason"] as? String)?.takeIf { it in errorCodes }
            error("mcbot $stage 动作 $name 不可用" + (code?.let { " ($it)" } ?: ""))
        }
    }
}

// 子进程的 error、reason 以及未知错误码均可能包含敏感信息。
private val errorCodes = setOf(
    "ipc_version_unsupported", "ipc_negotiation_required", "ipc_version_mismatch", "ipc_invalid_field",
    "game_protocol_unsupported", "game_protocol_mismatch", "ipc_busy", "invalid_json", "input_error",
    "INVALID_CONFIG", "DUPLICATE_ID", "CONNECT_FAILED", "CONNECT_TIMEOUT", "CONNECT_CANCELLED", "CONNECT_ENDED",
    "COMMAND_CANCELLED", "DUPLICATE_REQUEST_ID", "ACTION_REQUEST_ID_REQUIRED", "ACTION_UNSUPPORTED",
    "ACTION_INVALID_ARGUMENT", "ACTION_NOT_CONNECTED", "ACTION_NOT_READY", "ACTION_EXECUTION_FAILED",
    "ipc_generation_mismatch", "subscription_conflict", "subscription_not_found", "subscription_limit",
    "MESSAGE_CURSOR_INVALID", "MESSAGE_CURSOR_EXPIRED", "MESSAGE_WAIT_LIMIT",
    "RECONNECT_EXHAUSTED", "RECONNECT_FAILED", "RESTORE_FAILED", "ACTION_WORLD_CHANGED",
    "ACTION_REQUEST_NOT_FOUND", "ACTION_CANCELLED", "ACTION_TIMEOUT", "ACTION_CONNECTION_ENDED",
)

private val McbotFrame.errorCode: String?
    get() = (this["error_code"] as? String)?.takeIf { it in errorCodes }

/** 只有明确归属于单个连接的错误才有资格按角色隔离，不透传对端错误正文。 */
internal class McbotRoleFailure(val code: String, message: String) : IllegalStateException(message) {
    companion object {
        fun disconnected() = McbotRoleFailure("DISCONNECTED", "mcbot disconnected，连接已断开")
    }
}

internal fun McbotFrame.failure(operation: String): IllegalStateException =
    IllegalStateException("mcbot $operation 失败" + (errorCode?.let { " ($it)" } ?: ""))

/** 只对请求号、身份和连接代次均已核实的动作回执分类。 */
internal fun McbotFrame.actionFailure(operation: String): IllegalStateException = when (val code = errorCode) {
    "ACTION_CONNECTION_ENDED", "ACTION_EXECUTION_FAILED" -> McbotRoleFailure(code, "mcbot $operation 失败 ($code)")
    else -> failure(operation)
}

/** 仅连接交付前的明确临时失败可由编排器在首次入服预算内重试。 */
internal class McbotConnectException(val errorCode: String?, val retryable: Boolean) :
    IllegalStateException("mcbot connect_failed" + (errorCode?.let { " ($it)" } ?: ""))

internal fun McbotFrame.connectFailure(): McbotConnectException {
    val code = errorCode
    val temporary = code == "CONNECT_FAILED" || code == "CONNECT_TIMEOUT"
    return McbotConnectException(code, temporary && this["retryable"] == true)
}
