package top.wcpe.mc.testkit.task

import top.wcpe.mc.testkit.contract.McTestkitResultFile
import top.wcpe.mc.testkit.dsl.ExpectedBackendExit
import top.wcpe.mc.testkit.verify.ResultReader
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 独立目录避免与普通场景、旧集群和压测文件重名。旧文件必须在所有进程启动前清除。 */
internal class ClusterResults(root: File, scenario: String, private val names: List<String>) {
    private val directory = File(root, "cluster-$scenario")

    fun file(name: String): File = File(directory, McTestkitResultFile.fileName(name))

    fun readyFile(name: String): File = File(directory, "$name.ready")

    fun requireNoVerdicts() {
        for (name in names) {
            check(!file(name).exists()) { "后端 $name 在故障授权前已写出结果" }
        }
    }

    fun prepare(expected: ExpectedBackendExit? = null) {
        check(directory.mkdirs() || directory.isDirectory) { "无法创建逐服结果目录" }
        if (expected != null) {
            for (suffix in listOf("armed", "fault", "exit")) {
                val previous = File(directory, "${expected.backend}.$suffix")
                check(!previous.exists() || previous.delete()) { "无法清理上轮后端故障记录" }
            }
        }
        names.forEach {
            clearPreviousScenarioResult(directory, it)
            val ready = readyFile(it)
            check(!ready.exists() || ready.delete()) { "无法清理上轮后端就绪标记：$it" }
        }
    }

    // 端口可连时 Paper 可能仍在加载世界，等所有桩进入可接收玩家的阶段再允许转服。
    fun awaitReady(seconds: Long, health: () -> Unit) = waitForAll(seconds, "就绪标记", health) { name ->
        if (file(name).isFile) {
            ResultReader.read(directory, name)
            error("集群后端 $name 在机器人启动前已结束")
        }
        readyFile(name).isFile
    }

    fun await(seconds: Long, exit: ClusterExit? = null, health: () -> Unit) = waitForAll(seconds, "结果", health) { name ->
        if (exit != null && name == exit.backend) return@waitForAll exit.confirmed()
        if (!file(name).isFile) return@waitForAll false
        ResultReader.read(directory, name)
        // 不缓存触发故障之前的成功结论，避免稍后的主服退出使其变成有效接管。
        exit?.requireTriggered()
        true
    }

    private fun waitForAll(seconds: Long, label: String, health: () -> Unit, complete: (String) -> Boolean) {
        val started = System.nanoTime()
        val pending = names.toMutableSet()
        while (pending.isNotEmpty()) {
            health()
            for (name in pending.toList()) {
                if (complete(name)) pending.remove(name)
            }
            if (pending.isEmpty()) break
            if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(seconds)) {
                throw TimeoutException("集群缺少后端$label：${pending.joinToString()}")
            }
            Thread.sleep(100)
        }
        health()
    }
}
