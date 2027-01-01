import top.wcpe.mc.testkit.dsl.McTestkitExtension

buildscript {
    val metadata = java.util.Properties()
    val file = file("../../../../build/pluginUnderTestMetadata/plugin-under-test-metadata.properties")
    check(file.isFile) { "请先在根工程执行 pluginUnderTestMetadata" }
    file.inputStream().use { metadata.load(it) }
    dependencies { classpath(files(metadata.getProperty("implementation-classpath").split(File.pathSeparator))) }
}

plugins { java }
apply(plugin = "top.wcpe.mc-testkit")

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

sourceSets.main { java.srcDir("src/main/java"); java.srcDir("../../../../harness-core/src/main/java") }
dependencies {
    val localApi = providers.environmentVariable("NATIVE_PROBE_API_DIR").orNull
    if (localApi != null) {
        compileOnly(fileTree(localApi) { include("**/*.jar") })
    } else {
        compileOnly("dev.folia:folia-api:1.20.1-R0.1-SNAPSHOT")
        compileOnly("net.kyori:adventure-text-serializer-plain:4.14.0")
    }
}
tasks.compileJava { options.encoding = "UTF-8"; options.release.set(17); options.compilerArgs.add("-proc:none") }

val target = providers.gradleProperty("target").orElse("folia").get()
val testPort = providers.gradleProperty("testPort").orNull?.toInt()
val binary = providers.environmentVariable("NATIVE_PROBE_BIN").orNull?.let { file(it) }
val fixedVersion = providers.gradleProperty("mcbotVersion").orElse("v0.37.0").get()
val template = providers.environmentVariable("NATIVE_PROBE_TEMPLATE").orNull
val probe = tasks.jar

configure<McTestkitExtension> {
    backend("server") {
        platform = if (target == "folia") folia else paper
        version = if (target == "folia") "1.20.1" else "1.21.1"
        javaVersion = if (target == "folia") 17 else 21
        port = testPort
        jvmArg("-XX:ActiveProcessorCount=2")
        if (template != null) templateDirectory(template)
    }
    scenario("plugin-payload") {
        backend = "server"
        resultTimeoutSeconds = 100
        bot {
            username = "PayloadBot"
            mcbot {
                version = fixedVersion
                executable = binary
                waitSpawn()
                waitReady()
                registerChannel("mc-testkit:payload")
                sendPayload("mc-testkit:payload", byteArrayOf(0, 1, 2))
                waitPayload("mc-testkit:payload", byteArrayOf(3, 4, 5), timeoutMs = 30_000)
                sendPayload("mc-testkit:payload", byteArrayOf(5, 0, -1))
                waitPayload("mc-testkit:payload", byteArrayOf(-128, 0, 7), timeoutMs = 30_000)
                unregisterChannel("mc-testkit:payload")
                waitMessage("PAYLOAD_UNREGISTERED", timeoutMs = 10_000)
                disconnectAfterMs = 0
            }
        }
    }
    dependencies { pluginUnderTest(from = probe) }
}
