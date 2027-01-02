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
val fixedVersion = providers.gradleProperty("mcbotVersion").orElse("v0.38.1").get()
val template = providers.environmentVariable("NATIVE_PROBE_TEMPLATE").orNull
val probe = tasks.jar

val portBase = testPort ?: 25680
val route = providers.gradleProperty("probeMode").orElse("cluster").get()
val proxyFiles = providers.environmentVariable("NATIVE_PROXY_TEMPLATE").orNull

configure<McTestkitExtension> {
    for ((index, name) in listOf("first", "second").withIndex()) {
        backend(name) {
            platform = if (target == "folia") folia else paper
            version = if (target == "folia") "1.20.1" else "1.21.1"
            javaVersion = if (target == "folia") 17 else 21
            port = portBase + index
            env("PROBE_ROUTE_MODE", route)
            jvmArg("-XX:ActiveProcessorCount=2")
            if (template != null) templateDirectory(template)
        }
    }
    proxy("gate") {
        platform = if (route == "invalid") velocity else bungeecord
        port = portBase + 2
        javaVersion = 17
        jvmArg("-XX:ActiveProcessorCount=2")
        if (proxyFiles != null) templateDirectory(proxyFiles)
        if (route == "single") routesTo("first") else routesTo("first", "second")
    }
    scenario("proxy-probe") {
        if (route == "single") backend = "first" else backends("first", "second")
        via = "gate"
        resultTimeoutSeconds = 180
        bot {
            username = "ProxyProbe"
            mcbot {
                version = fixedVersion
                executable = binary
                waitReady()
                if (route != "single") {
                    registerChannel("probe:world")
                    switchServer(
                        target = "second",
                        readyMessage = "PROBE_TARGET",
                        command = "probechange",
                        timeoutMs = if (route == "cancel") 5_000 else 60_000,
                    )
                    sendPayload("probe:world", byteArrayOf(1, 0, 2))
                    waitPayload("probe:world", byteArrayOf(5, 0, 6))
                    unregisterChannel("probe:world")
                }
                switchItem(4)
                command("probecheck")
            }
        }
    }
    dependencies { pluginUnderTest(from = probe) }
}
