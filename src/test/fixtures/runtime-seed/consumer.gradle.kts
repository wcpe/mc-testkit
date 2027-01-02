import top.wcpe.mc.testkit.McTestkitPlugin
import top.wcpe.mc.testkit.dsl.McTestkitExtension
import java.security.MessageDigest

buildscript {
    dependencies {
        classpath(files(System.getenv("KIT_CP").split(File.pathSeparator)))
    }
}

apply<McTestkitPlugin>()
val artifact = buildscript.configurations.getByName("classpath").files.single { it.name.startsWith("mc-testkit-") }
val digest = MessageDigest.getInstance("SHA-256").digest(artifact.readBytes()).joinToString("") { "%02x".format(it) }
check(digest == System.getenv("KIT_SHA"))
val hasSeed = runCatching { McTestkitPlugin::class.java.classLoader.loadClass("top.wcpe.mc.testkit.task.RuntimeSeed") }.isSuccess
check(hasSeed == System.getenv("HAS_SEED").toBoolean())
logger.lifecycle("KIT $digest seed=$hasSeed")

configure<McTestkitExtension> {
    backend("main") {
        platform = if (System.getenv("FLAVOR") == "paper") paper else folia
        version = System.getenv("GAME")
        javaVersion = System.getenv("JDK").toInt()
        port = System.getenv("PROBE_PORT").toInt()
        templateDirectory("server")
        jvmArg("-XX:ActiveProcessorCount=2")
        jvmArg("-XX:TieredStopAtLevel=1")
        jvmArg("-Xmx1100m")
        jvmArg("-Dterminal.jline=false")
    }
    scenario("smoke") {
        backend = "main"
        resultTimeoutSeconds = 480
    }
    dependencies {
        pluginUnderTest(from = file("SeedProbe.jar"))
        plugin(from = file("SeedPeer.jar"))
    }
}

tasks.matching { it.name == "prepareE2eSmoke" }.configureEach {
    doFirst { file("prepare.ms").writeText(System.currentTimeMillis().toString()) }
}
