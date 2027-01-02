package fixture

import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.plugin.java.JavaPlugin
import org.tabooproject.reflex.AnalyseMode
import org.tabooproject.reflex.ReflexClass
import org.tabooproject.reflex.ReflexClassMap
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

class SeedPeer : JavaPlugin()

class SeedProbe : JavaPlugin(), Listener {
    override fun onEnable() {
        server.pluginManager.registerEvents(this, this)
    }

    @EventHandler
    fun loaded(event: ServerLoadEvent) {
        if (event.type != ServerLoadEvent.LoadType.STARTUP) return
        val result = File(System.getenv("MC_TESTKIT_E2E_RESULT_FILE"))
        val ready = System.currentTimeMillis()
        val outcome = runCatching {
            check(System.getenv("MC_TESTKIT_E2E_SCENARIO") == "smoke")
            check(server.name.equals(System.getenv("FLAVOR"), true)) { server.name }
            check(server.bukkitVersion.substringBefore('-') == System.getenv("GAME"))
            check(server.ip == "127.0.0.1")
            val peer = checkNotNull(server.pluginManager.getPlugin("SeedPeer"))
            check(peer.isEnabled)
            val owner = System.getenv("OWNER")
            check(File("cache/owner").readText() == owner)
            val state = File(dataFolder, "private")
            check(!state.exists())
            state.parentFile.mkdirs()
            state.writeText(owner)
            val scan = verifyScan(listOf(javaClass, peer.javaClass))
            check(scan == System.getenv("SCAN")) { "扫描结果与预期不符 $scan" }
            "status=PASS\nmessage=${server.name} ${server.bukkitVersion} $owner $scan"
        }.getOrElse {
            logger.log(java.util.logging.Level.SEVERE, "种子验证失败", it)
            "status=FAIL\nmessage=${it.javaClass.simpleName}"
        }
        result.parentFile.mkdirs()
        val tmp = File(result.parentFile, "probe.tmp")
        tmp.writeText("$outcome\nready=$ready\n")
        Files.move(tmp.toPath(), result.toPath(), ATOMIC_MOVE)
        server.shutdown()
    }

    // 两个已启用插件的真实类图。额外反向扫描只作确定性校验，不计为读取缓存的性能收益。
    private fun verifyScan(plugins: List<Class<*>>): String {
        val file = File("cache/taboolib/sample/binary/classes.bin")
        val classes = plugins.associate { it.name to ReflexClass.of(it, AnalyseMode.ASM_ONLY, false) }
        val bytes = ReflexClassMap.serializeDeterministicToBytes(classes)
        check(bytes.contentEquals(ReflexClassMap.serializeDeterministicToBytes(classes.entries.reversed().associate { it.toPair() })))
        val hit = file.isFile
        if (!hit) {
            file.parentFile.mkdirs()
            file.writeBytes(bytes)
        }
        val actual = file.readBytes()
        check(bytes.contentEquals(actual))
        val restored = ReflexClassMap.deserializeFromBytes(actual, null)
        check(restored.keys == classes.keys && classes.keys.all { restored[it] != null })
        return if (hit) "reuse" else "rebuild"
    }
}
