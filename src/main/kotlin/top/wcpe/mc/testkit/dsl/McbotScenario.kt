package top.wcpe.mc.testkit.dsl

/**
 * 可复用的原生场景或片段。仅在 [McbotSpec.include] 时展开，任务只接收声明数据。
 * 每次展开都使用外层 bot 的身份，不创建新连接。
 */
fun interface McbotScenario {
    fun McbotSpec.declare(context: McbotRoleContext)
}

/** 当前片段的声明上下文。匿名 bot 的角色标识与直连运行时一致，取场景名。 */
class McbotRoleContext internal constructor(
    private val spec: McbotSpec,
    private val parameters: Map<String, String>,
) {
    val scenario: String get() = spec.scenarioName
    val role: String get() = spec.roleName

    /** 读取本次传入的必填参数。参数名和值均不进入诊断。 */
    fun parameter(name: String): String =
        parameters[name]?.takeIf { name.isNotBlank() && it.isNotBlank() }
            ?: spec.invalid("parameter", "缺少必填参数或参数为空白")

    /** 按十进制读取整数，具体取值范围仍由相应动作校验。 */
    fun intParameter(name: String): Int =
        parameter(name).toIntOrNull() ?: spec.invalid("intParameter", "参数必须为整数")
}

internal fun stepLocation(scenario: String, role: String, index: Int, action: String): String =
    "mcbot 场景 ${safeLabel(scenario)} 角色 ${safeLabel(role)} 第 ${index + 1} 步 $action"

// 场景和角色是公开标识。拒绝把路径、控制字符或形如键值对的内容拼进诊断。
private fun safeLabel(value: String): String =
    value.takeIf { it.length in 1..128 && it.all { ch -> ch.isLetterOrDigit() || ch in "._-" } } ?: "<已隐藏>"
