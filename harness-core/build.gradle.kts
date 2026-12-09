// harness-core：mc-testkit E2E 桩插件公共协议胶水库（共享胶水构件）。
//
// 形态说明：
// - **刻意纯 Java、零 Kotlin 依赖**：消费方（如 MultiCurrencyEconomy 的 e2e-harness）插件 jar 内
//   若带 kotlin.* 引用，需额外打包 kotlin-stdlib 并冒 Paper 插件类加载器找不到
//   kotlin/jvm/internal/Intrinsics 的风险；纯 Java 库可被 Kotlin / Java 两种桩直接依赖。
// - paper-api 仅 compileOnly：Bukkit 基类（McTestkitHarnessPlugin）运行期由真实服务端提供，
//   库本身与纯 JDK 部分（McTestkitEnv / McTestkitResultWriter）不依赖任何 Bukkit 类。
// - 发布到 maven.wcpe.top，凭据走 Gradle 属性 / 环境变量（与根工程同款约定，不入库）。
import org.gradle.api.attributes.java.TargetJvmVersion

plugins {
    `java-library`
    `maven-publish`
}

group = "top.wcpe.mc"
// 0.5.0：常驻批量复用桩地基——判定后复位不关服（finish 分流）、结果文件运行期重指
// （rearmScenario）、onScenarioRearmed per-scenario bootstrap 接缝。属于**新增能力**，按语义化版本升 minor。
version = "0.5.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

java {
    // 字节码锁 Java 8（见下方 JavaCompile release），以覆盖 FR-21 旧版服务端
    withSourcesJar()
}

dependencies {
    // folia-api 取代 paper-api 作为 compileOnly：它是 paper-api 的超集（Folia 是 Paper 分支，
    // 多出 RegionScheduler / AsyncScheduler / GlobalRegionScheduler 等专有类型）。
    // 静态调用面（FoliaRuntimeSupport / AdventureRuntimeSupport）编译期需要这些类型可见；
    // 运行期不随构件分发（compileOnly 不传递），非 Folia 宿主靠链接守卫降级。
    compileOnly("dev.folia:folia-api:1.20.1-R0.1-SNAPSHOT")
    // adventure-text-serializer-plain 在 paper-api/folia-api 里只是 BOM 约束而非真实依赖，
    // 命令反馈的纯文本转换编译期需要它可见（运行期由 Paper 一族服务端提供）。
    compileOnly("net.kyori:adventure-text-serializer-plain:4.14.0")

    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // 常驻批量复位/重指的真实测试要实例化插件基类：需 Bukkit 类型在测试类路径上。
    // 仅测试期可见，不进主构件的传递依赖（compileOnly 不变），对消费方零影响。
    testImplementation("io.papermc.paper:paper-api:1.20.1-R0.1-SNAPSHOT")
}

// 产出 Java 8 兼容字节码：同一 harness 可在 Paper 1.7.10（Java 8）～ 1.21（Java 21）加载。
// 旧版本烟雾（FR-21 8 代表版本）依赖此基线；升到 17 会让 1.7–1.16 起服时 UnsupportedClassVersionError。
// compile classpath 仍按 JVM 17 解析 paper-api（其 POM 声明 TargetJvmVersion=17），否则 release=8 会解析失败。
// 仅主构件锁 Java 8 字节码；测试编译脱离该限制——常驻批量复位/重指的真实实例测试
// 要实例化 Bukkit 类型（paper-api 仅兼容 JVM 17），release=8 会让 testCompileClasspath 解析失败。
// 主构件的发布字节码不受影响（compileJava 仍 release=8）。
tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    if (name == "compileJava") {
        options.release.set(8)
    }
}

// compileClasspath 与测试两条 classpath 都按 JVM 17 解析 paper-api（其 POM 声明 TargetJvmVersion=17），
// 否则 release=8 会解析失败。测试 classpath 同样需要：它要真正加载 Bukkit 类型跑实例测试。
listOf("compileClasspath", "testCompileClasspath", "testRuntimeClasspath").forEach {
    configurations.named(it) {
        attributes {
            attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
        }
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            artifactId = "harness-core"
        }
    }
    repositories {
        // 本地发布入口：`./gradlew publishToMavenLocal` 后可被同机其它工程
        // 以 `mavenLocal()` 解析。开发期用它验证桩与胶水层的联动，
        // 不必每改一次就推到远端仓库。
        mavenLocal()
        maven {
            name = "wcpe"
            url = uri(
                if (version.toString().endsWith("SNAPSHOT")) {
                    "https://maven.wcpe.top/repository/maven-snapshots/"
                } else {
                    "https://maven.wcpe.top/repository/maven-releases/"
                },
            )
            credentials {
                username = providers.gradleProperty("WCPE_MAVEN_USERNAME").orNull
                    ?: providers.environmentVariable("WCPE_MAVEN_USERNAME").orNull
                password = providers.gradleProperty("WCPE_MAVEN_PASSWORD").orNull
                    ?: providers.environmentVariable("WCPE_MAVEN_PASSWORD").orNull
            }
        }
    }
}
