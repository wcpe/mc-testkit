package top.wcpe.mc.testkit.task

import org.gradle.api.GradleException
import top.wcpe.mc.testkit.dsl.ExpectedBackendExit
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 只观察本轮启动的 Process。标记不能用来查找、停止进程，也不能代替存活服结果。 */
internal class ClusterExit(
    private val reports: ClusterResults,
    private val expected: ExpectedBackendExit,
    private val process: Process,
) {
    val backend = expected.backend
    private val directory = reports.file(backend).parentFile
    private val armed = File(directory, "$backend.armed")
    private val fault = File(directory, "$backend.fault")
    private val receipt = File(directory, "$backend.exit")
    private val identity = "${process.pid()}:${expected.exitCode}"

    fun arm() {
        reports.requireNoVerdicts()
        check(process.isAlive && !fault.exists()) { "默认服已经结束或存在过期故障记录" }
        Files.writeString(armed.toPath(), identity, StandardOpenOption.CREATE_NEW)
    }

    fun awaitExit(timeoutMs: Long) {
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) throw TimeoutException("等待默认服 $backend 退出超时")
        check(confirmed()) { "默认服退出尚未确认" }
    }

    fun confirmed(): Boolean {
        check(!reports.file(backend).exists()) { "预期退出的后端 $backend 不能提交场景结论" }
        if (process.isAlive) return false
        val code = recordExit()
        check(code == expected.exitCode) { "后端 $backend 非预期退出，实际退出码 $code" }
        requireTriggered()
        return true
    }

    fun requireTriggered() {
        check(!armed.exists() && fault.isFile && fault.readText() == identity) { "缺少本轮 $backend 触发故障的记录" }
    }

    private fun recordExit(): Int {
        val code = process.exitValue()
        if (!receipt.exists()) {
            Files.writeString(receipt.toPath(), "backend=$backend\nexitCode=$code\n", StandardOpenOption.CREATE_NEW)
        }
        return code
    }

    /** 在常规收尾前撤销尚未使用的触发标记，避免把收尾造成的退出当作故障。 */
    fun disarm() {
        Files.deleteIfExists(armed.toPath())
        // 目标服拒绝、取消或机器人超时时也保留已退出主服的实际退出码。
        if (!process.isAlive) recordExit()
    }
}

/** Gradle 任务边界保留中断异常，不能让已处理中断的标志阻止后续收尾任务取得文件锁。 */
internal inline fun withClusterExit(exit: ClusterExit?, run: () -> Unit) {
    var failure: Throwable? = null
    try {
        exit?.arm()
        run()
    } catch (cause: Throwable) {
        failure = cause
        if (cause is InterruptedException) {
            // Gradle 会把直接抛出的 InterruptedException 转成线程中断，导致后续清理任务也无法取锁。
            Thread.interrupted()
            throw GradleException("集群等待已取消，开始收尾", cause)
        }
        throw cause
    } finally {
        try {
            exit?.disarm()
        } catch (cleanup: Exception) {
            if (failure == null) throw cleanup
            failure.addSuppressed(cleanup)
        }
    }
}
