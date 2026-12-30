package top.wcpe.mc.testkit.bot.mcbot.ipc

internal const val IPC_VERSION = 1L
internal val requiredActions = listOf("switch_item", "command")

internal const val WAIT_MESSAGE = "wait_message"
internal val messageActions = requiredActions + WAIT_MESSAGE
private val lifecycleEvents = listOf("login", "spawned", "respawned")

/** 固定版本由制品解析器校验。这里核对同一进程在各阶段报告的版本。 */
internal fun McbotFrame.handshakeVersion(expected: String? = null): String {
    val version = this["application_version"] as? String
    check(this["transport"] == "stdio-json" && !version.isNullOrBlank()) {
        "mcbot 缺少应用版本或传输通道错误"
    }
    check((this["supported_ipc_versions"] as? List<*>)?.contains(IPC_VERSION) == true) {
        "mcbot 不支持 IPC v$IPC_VERSION"
    }
    if (expected != null) {
        check(version == expected) { "mcbot 协商的应用版本不匹配" }
        check(this["ipc_version"] == IPC_VERSION) { "mcbot 协商的 IPC 版本不匹配" }
    }
    return version
}

internal fun McbotFrame.checkCapabilities(protocol: Long, applicationVersion: String, messages: Boolean) {
    val caps = this["capabilities"] as? Map<*, *> ?: error("mcbot 缺少能力清单")
    check(
        this["ipc_version"] == IPC_VERSION && this["game_protocol"] == protocol &&
            caps["application_version"] == applicationVersion && caps["transport"] == "stdio-json" &&
            caps["ipc_version"] == IPC_VERSION && caps["scope"] == "offline" &&
            caps["game_protocol"] == protocol && caps["protocol_supported"] == true,
    ) { "mcbot 能力清单与协商版本或游戏协议 $protocol 不符" }
    check((caps["events"] as? List<*>)?.containsAll(lifecycleEvents) == true) {
        "mcbot 缺少登录或出生事件"
    }
    // 离线查询时所有依赖连接的动作均不可用，只核对协议支持和异步回执能力。
    val actions = (caps["actions"] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
    if (messages) {
        val categories = (caps["event_stream"] as? Map<*, *>)?.get("categories") as? List<*>
        val history = caps["message_history"] as? Map<*, *>
        check(
            (caps["events"] as? List<*>)?.containsAll(listOf("message", "subscribed", "unsubscribed")) == true &&
                categories?.contains("message") == true && (history?.get("max_messages") as? Long ?: 0) > 0,
        ) { "mcbot 缺少消息订阅或历史能力，请使用 v0.35.0 或更高版本" }
    }
    for (name in if (messages) messageActions else requiredActions) {
        check(actions.any { it["name"] == name && it["protocol_supported"] == true && it["supports_async"] == true }) {
            "mcbot 缺少 $name 异步动作能力"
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
    "ACTION_REQUEST_NOT_FOUND", "ACTION_CANCELLED", "ACTION_TIMEOUT", "ACTION_CONNECTION_ENDED",
)

private val McbotFrame.errorCode: String?
    get() = (this["error_code"] as? String)?.takeIf { it in errorCodes }

internal fun McbotFrame.failure(operation: String): IllegalStateException =
    IllegalStateException("mcbot $operation 失败" + (errorCode?.let { " ($it)" } ?: ""))

/** 仅连接交付前的明确临时失败可由编排器在首次入服预算内重试。 */
internal class McbotConnectException(val errorCode: String?, val retryable: Boolean) :
    IllegalStateException("mcbot connect_failed" + (errorCode?.let { " ($it)" } ?: ""))

internal fun McbotFrame.connectFailure(): McbotConnectException {
    val code = errorCode
    val temporary = code == "CONNECT_FAILED" || code == "CONNECT_TIMEOUT"
    return McbotConnectException(code, temporary && this["retryable"] == true)
}
