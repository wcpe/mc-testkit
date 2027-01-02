pluginManagement {
    repositories {
        maven("https://maven.wcpe.top/repository/maven-public/") {
            content { includeGroupByRegex("top[.]wcpe[.].*") }
        }
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "mc-testkit-network-forensics"
