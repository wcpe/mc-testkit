package com.example.e2e

import java.io.File
import java.nio.file.Files
import java.util.UUID

/** 仅适用于本机离线双服示例。两端分别核对预定身份，结果里不保存玩家标识。 */
internal class TakeoverTrial(
    private val node: String,
    private val result: File,
    private val planned: List<String>,
) {
    private val armed = File(result.parentFile, "hub.armed")
    private val fault = File(result.parentFile, "hub.fault")
    private val expected = UUID.nameUUIDFromBytes("OfflinePlayer:KitRecovery".toByteArray())
    private var joined = false
    private var acted = false

    @Synchronized
    fun join(name: String, id: UUID) {
        check(!joined && node in setOf("hub", "game") && result.name == "$node.properties") { "后端或到达轮次错误" }
        check(name == "KitRecovery" && planned == listOf(name) && id == expected) { "接管身份与本轮计划不符" }
        if (node == "hub") {
            check(armed.isFile && !fault.exists()) { "默认服未获本轮故障许可" }
        } else {
            check(fault.isFile && !armed.exists()) { "目标服没有本轮故障证据" }
        }
        joined = true
    }

    /** 只能消费当前 JVM 的一次性许可。这里不查找或操作任何外部进程。 */
    @Synchronized
    fun trigger(id: UUID, slot: Int, pid: Long) {
        check(node == "hub" && joined && !acted && id == expected && slot == 2) { "默认服的故障触发条件不符" }
        check(armed.isFile && armed.readText() == "$pid:$EXIT_CODE" && !fault.exists()) { "故障许可与本轮默认服不符" }
        // 原生驱动执行期间编排线程可能正在等待 IPC，必须在触发端同步拦截提前落盘的结果。
        check(!File(result.parentFile, "game.properties").exists()) { "存活服在故障触发前已写出结果" }
        Files.move(armed.toPath(), fault.toPath())
        acted = true
    }

    @Synchronized
    fun verify(id: UUID, slot: Int): Map<String, String> {
        check(node == "game" && joined && !acted && id == expected && slot == 6 && fault.isFile) {
            "存活服身份、故障记录或接管后动作不符"
        }
        acted = true
        return mapOf("backendName" to node, "sameIdentity" to "true", "heldSlot" to slot.toString(), "commands" to "1")
    }

    companion object {
        const val EXIT_CODE = 70
    }
}
