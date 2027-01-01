pluginManagement {
    repositories {
        maven("https://maven.wcpe.top/repository/maven-public/") {
            content { includeGroupByRegex("top[.]wcpe[.].*") }
        }
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "mc-testkit-consumer"
include("harness")

// 新的网络场景与基础模板分开编译，以便固定的旧插件仍能使用已有直连任务。
if (providers.gradleProperty("network").orNull == "true") {
    rootProject.buildFileName = "network.gradle.kts"
}
