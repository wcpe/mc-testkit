import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

// mc-testkit：Minecraft 插件端到端测试编排 Gradle 插件。
// 形态：java-gradle-plugin + kotlin-dsl（纯 Kotlin + KTS）；服务端/代理由插件内置模块自下载/运行（ADR-0001），Kotlin 版本锁见 ADR-0005。
plugins {
    `kotlin-dsl`
    `maven-publish`
    // Kotlin 代码风格门禁：ktlint（插件版本固定，见 .claude/rules/static-analysis.md）。
    // 风格用 intellij_idea（与本仓既有 IntelliJ 格式一致，见 .editorconfig）。
    // 插件把 ktlintCheck 挂到 check → build 上，故 ./gradlew build 即跑风格检查；ktlintFormat 自动修。
    id("org.jlleitschuh.gradle.ktlint") version "12.1.1"
}

// 版本号唯一真源：根 VERSION 文件（架构不变量，禁止在别处硬编码版本）。
group = "top.wcpe.mc"
version = file("VERSION").readText().trim()

repositories {
    mavenCentral()
    gradlePluginPortal()
}

dependencies {
    // 真实 YAML 读写：代理 config.yml 的对象化生成、后端 spigot.yml / paper-global.yml 的
    // 加载→深合并→写回（取代字符串/正则替换）。版本锁定且与 Gradle 8.x 运行时一致，避免插件类加载器冲突。
    implementation("org.yaml:snakeyaml:2.2")
    implementation("org.jetbrains.pty4j:pty4j:0.13.13") {
        // pty4j 0.13.13 的发布物由 Kotlin 2.1 编译；本项目源码/API 仍必须锁 Kotlin 1.9。
        // 只跳过外部库元数据检查，不改变本项目源码的语言/API/字节码版本。
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }
    implementation("org.jline:jline-terminal:3.30.16")
    // 原生 provider 必须是「已按 JLine 3.30 运行期约定注册」的构件：3.30 只用
    // `META-INF/jline/providers/{name}` 按名加载 provider，而 terminal-jna 只带了旧路径
    // （`META-INF/services/org/jline/terminal/provider/jna`），运行期加载不到它——实测 Windows 下
    // JLine 因此退化成 dumb 终端（客户端会拒绝 attach）。terminal-jni 已按约定注册，其原生库由
    // jline-native 提供（随 jline-terminal 传递进来，含 Windows x86_64 DLL）。
    implementation("org.jline:jline-terminal-jni:3.30.16")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    // Gradle TestKit：以消费者视角驱动插件，校验任务注册与配置期行为（集成测试）
    testImplementation(gradleTestKit())
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// 对外契约①：插件 id 与实现类（一经发布即契约，见 docs/API.md）。
gradlePlugin {
    plugins {
        create("mcTestkit") {
            id = "top.wcpe.mc-testkit"
            implementationClass = "top.wcpe.mc.testkit.McTestkitPlugin"
            displayName = "mc-testkit"
            description = "Minecraft 插件端到端测试编排 Gradle 插件（内置服务端/代理下载与运行）"
        }
    }
}

// Kotlin 语言/API 版本锁 1.9：保证构件同时被 K1（Gradle 8.x / Kotlin 1.9）与
// K2（Gradle 9.x / Kotlin 2.x）消费方加载（ADR-0005）。
// 注意：kotlin-dsl 插件会把语言/API 版本钉到 1.8（为预编译脚本前向兼容），需在**任务级**
// 显式覆盖才会生效（configureEach 晚于 kotlin-dsl 的配置，故此处会赢）。
//
// 目标字节码**显式钉到 Java 17**（语言/API 版本锁的同款理由，覆盖 gradle/java 层的默认）：
// 此前 jvmTarget 跟随构建机的 JDK——用 JDK 21 构建产出 Java 21 字节码（class major 65）与
// `org.gradle.jvm.version=21` 元数据，用 JDK 17 构建产出 Java 17；同一份源码在不同机器产出
// 不兼容的构件。实测 JDK 17 消费方解析已发布的 0.12.0 直接失败
// （"only compatible with JVM runtime version 21 or newer"）。钉死后构件与构建机脱钩：
// 消费方（Gradle 8.9 及插件的 CI 均为 JDK 17）稳定可用。
// 说明：实现用到 ProcessHandle / Process.pid()（Java 9+），故不能钉到 8；17 是 CI 与
// Gradle 8.9/9.x 的共同基线，取它作兼容下限。
val pluginJvmTarget = JavaVersion.VERSION_17

java {
    sourceCompatibility = pluginJvmTarget
    targetCompatibility = pluginJvmTarget
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        languageVersion.set(KotlinVersion.KOTLIN_1_9)
        apiVersion.set(KotlinVersion.KOTLIN_1_9)
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        // pty4j 0.13.13 的发布物由 Kotlin 2.1 编译；本项目源码/API 仍必须锁 Kotlin 1.9。
        // 只跳过外部库元数据检查，不改变本项目源码的语言/API/字节码版本。
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()

    // TestKit 在整批执行结束后才生成 XML。逐个记录消费工程测试，方便区分慢构建和停滞。
    beforeTest(
        closureOf<TestDescriptor> {
            if (className?.endsWith("FunctionalTest") == true || className?.endsWith(".RunOutputGuardTest") == true) {
                logger.lifecycle("正在测试 ${className?.substringAfterLast('.')}.$name")
            }
        },
    )
    // 只兜底尚未指定超时的用例，保留方法或类上显式的时限。
    systemProperty("junit.jupiter.execution.timeout.test.method.default", "5 m")

    // 测试会派生 JVM 子进程并按字节断言其输出落盘量；宿主 JDK_* / JAVA_TOOL_OPTIONS
    // 一旦存在，子 JVM 会先打一行「Picked up ...」横幅注记，把日志字节数抬高导致断言
    // 失真。这类变量是给宿主 JVM 用的，测试 fork 与子进程都不应继承。
    // Windows 环境变量名大小写不敏感（jdk_java_options / Java_Tool_Options 同样生效），
    // 故按忽略大小写谓词清键，覆盖任意大小写混合形态。
    listOf("JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS").forEach { name ->
        environment.keys.removeAll { key -> key.equals(name, ignoreCase = true) }
    }

    // 非交互式宿主可能设置 TERM=dumb。让伪终端冒烟测试中的 JLine 根据实际终端自行探测。
    environment.entries.removeAll { (key, value) -> key.equals("TERM", ignoreCase = true) && value == "dumb" }

    // TestKit 默认的 Gradle 用户主目录会在 build/tmp/test/work/.gradle-test-kit 下再造一份
    // 约 206M 的 Gradle 缓存（与 test-kit-home 内容相同）。把默认目录也指到共享位置，
    // 使「未显式设 withTestKitDir 的测试」与「显式设的测试」复用同一份缓存。
    systemProperty("org.gradle.testkit.dir", layout.buildDirectory.dir("test-kit-home/shared").get().asFile.absolutePath)
}

// 发布到 maven.wcpe.top；凭据走 Gradle 属性（~/.gradle/gradle.properties）或同名环境变量，不入库
// （见 SECURITY / static-analysis 规则）。
publishing {
    repositories {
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
