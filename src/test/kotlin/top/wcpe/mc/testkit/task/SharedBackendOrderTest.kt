package top.wcpe.mc.testkit.task

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.DisplayName
import top.wcpe.mc.testkit.McTestkitPlugin
import top.wcpe.mc.testkit.contract.McTestkitTaskNames
import top.wcpe.mc.testkit.dsl.McTestkitExtension
import top.wcpe.mc.testkit.topology.TopologyResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「共用同一后端的场景串行」（ADR-0026）顺序边计算的单元测试。
 *
 * 被测对象是纯函数 [sharedBackendOrderEdges] 与 [scenarioRuntimeTaskNames]：给定拓扑与场景声明顺序，
 * 算出应挂哪些 `mustRunAfter` 边。纯函数便于穷举，也避免用 TestKit 去间接推断顺序（`mustRunAfter`
 * 是只写 API，读不回来；`--dry-run` 的输出顺序也不反映它）。
 */
class SharedBackendOrderTest {

    private fun extension(): McTestkitExtension {
        val project = ProjectBuilder.builder().build()
        project.plugins.apply(McTestkitPlugin::class.java)
        return project.extensions.getByType(McTestkitExtension::class.java)
    }

    @Test
    @DisplayName("两个场景共用同一后端时应产生跨场景串行边与机器人先后约束")
    fun chainScenariosSharingOneBackend() {
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        ext.scenario("first") { backend = "s1" }
        ext.scenario("second") { backend = "s1" }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        // 后声明场景的每个运行期任务都要排在前一个场景全部运行期任务之后
        assertEquals(
            scenarioRuntimeTaskNames(ext.declaredScenarios[0]),
            edges["e2eSecond"],
            "第二个场景的入口任务应排在前一个场景全部运行期任务之后",
        )
        // prepare 是实际踩踏点：它既排在前一个场景的 prepare 之后，也排除其运行期任务之后
        assertTrue(
            edges["prepareE2eSecond"].orEmpty().containsAll(scenarioRuntimeTaskNames(ext.declaredScenarios[0])),
            "后一个场景的 prepare 不应与前一个场景任何一步重叠，实际：${edges["prepareE2eSecond"]}",
        )
        // 后一个场景的机器人必须等前一个场景整段结束，否则会先超时退出
        assertEquals(
            scenarioRuntimeTaskNames(ext.declaredScenarios[0]),
            edges["launchSecondBot"],
            "后一个场景的机器人应排在前一个场景全部运行期任务之后",
        )
    }

    @Test
    @DisplayName("首个场景的机器人不应被跨场景边约束，只需等本场景 prepare")
    fun leaveFirstScenarioBotUnconstrained() {
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        ext.scenario("first") { backend = "s1" }
        ext.scenario("second") { backend = "s1" }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        // 首个场景的机器人等自己 prepare 已由 dependsOn 保证，无需 mustRunAfter；更不该被挂到后一个场景上
        assertTrue(
            edges["launchFirstBot"].isNullOrEmpty(),
            "首个场景的机器人无需跨场景串行边，实际：${edges["launchFirstBot"]}",
        )
    }

    @Test
    @DisplayName("场景分属不同后端时不应产生任何顺序约束")
    fun keepDistinctBackendsUnconstrained() {
        val ext = extension()
        ext.backend("alpha") { version = "1.20.1" }
        ext.backend("beta") { version = "1.20.1" }
        ext.scenario("onAlpha") { backend = "alpha" }
        ext.scenario("onBeta") { backend = "beta" }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        assertTrue(
            edges.isEmpty(),
            "不同后端有独立目录与端口，不应被串行，实际：$edges",
        )
    }

    @Test
    @DisplayName("三个场景共用同一后端时应按全序对串行（c 排在 a 与 b 之后，不只相邻链）")
    fun chainThreeScenariosAlongOneBackend() {
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        ext.scenario("a") { backend = "s1" }
        ext.scenario("b") { backend = "s1" }
        ext.scenario("c") { backend = "s1" }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)
        val declared = ext.declaredScenarios

        assertEquals(scenarioRuntimeTaskNames(declared[0]), edges["e2eB"], "b 应排在 a 之后")
        // mustRunAfter 不传递：c 必须直接排在 a 与 b 之后（而非仅经 b 传递），否则选择性运行
        // a、c 而跳过 b 时链断裂、a 与 c 并行踩踏。
        assertEquals(
            scenarioRuntimeTaskNames(declared[0]) + scenarioRuntimeTaskNames(declared[1]),
            edges["e2eC"],
            "c 应直接排在 a 与 b 之后（全序对，不经中间场景传递）",
        )
    }

    @Test
    @DisplayName("跳过中间同后端场景的选择性运行：两端场景之间仍有直接串行边")
    fun keepDirectEdgeWhenMiddleScenarioSkipped() {
        // 评审实锤的形态：stressA(s1,s2)、directX(s2)、stressB(s2,s3)——s2 组内声明顺序
        // [stressA, directX, stressB]。只跑 `./gradlew e2eStressAStress e2eStressBStress` 时
        // directX 不在执行图：若只把相邻场景连成链（stressA→directX→stressB），链断裂、
        // 两个压测并行、在共享后端 s2 上互清目录互争端口。全序对边让 stressB 直接排在 stressA 之后。
        val ext = extension()
        ext.backend("s1") {
            version = "1.20.1"
            port = 25571
        }
        ext.backend("s2") {
            version = "1.20.1"
            port = 25572
        }
        ext.backend("s3") {
            version = "1.20.1"
            port = 25573
        }
        ext.scenario("stressA") {
            backends("s1", "s2")
            stress {
                botsPerServer = 1
                durationSeconds = 10
            }
        }
        ext.scenario("directX") { backend = "s2" }
        ext.scenario("stressB") {
            backends("s2", "s3")
            stress {
                botsPerServer = 1
                durationSeconds = 10
            }
        }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        assertTrue(
            edges["e2eStressBStress"].orEmpty().contains("e2eStressAStress"),
            "跳过中间 directX 只跑两个压测时，stressB 必须直接排在 stressA 之后（不依赖 directX 在图），" +
                "实际：${edges["e2eStressBStress"]}",
        )
        // 中间场景的边也仍然存在（全量运行时三者的完整顺序不变）
        assertTrue(
            edges["e2eDirectX"].orEmpty().contains("e2eStressAStress"),
            "directX 仍应排在 stressA 之后，实际：${edges["e2eDirectX"]}",
        )
    }

    @Test
    @DisplayName("未显式声明 backend 的场景应归到首个后端并参与串行")
    fun groupImplicitBackendScenarios() {
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        // 两个场景都不写 backend = ，按契约取首个后端
        ext.scenario("x")
        ext.scenario("y")

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        assertTrue(
            edges["e2eY"].orEmpty().contains("e2eX"),
            "未声明后端的场景同属首个后端，应串行，实际：${edges["e2eY"]}",
        )
    }

    @Test
    @DisplayName("经代理场景应按其路由到的后端归组，且经代理入口任务在链上")
    fun groupViaProxyScenariosByRoutedBackend() {
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        ext.proxy("wf") { routesTo("s1") }
        ext.scenario("direct") { backend = "s1" }
        ext.scenario("throughProxy") { via = "wf" }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        assertTrue(
            edges["e2eThroughProxy"].orEmpty().contains("e2eDirect"),
            "经代理的场景与其路由到的后端共用目录/端口，应串行，实际：${edges["e2eThroughProxy"]}",
        )
        // 经代理场景的直连入口 e2e<Key> 与经代理入口 e2e<Key>Via<Proxy> 写同一运行目录，两者都要在链上
        assertTrue(
            edges["e2eThroughProxyViaWf"].orEmpty().contains("e2eDirect"),
            "经代理入口任务应排在前一个场景之后，实际：${edges["e2eThroughProxyViaWf"]}",
        )
    }

    @Test
    @DisplayName("不同代理名 + 不同后端名的两个经代理场景仍应串行（代理运行目录全局唯一）")
    fun serializeScenariosAcrossDifferentProxies() {
        // 代理运行目录恒为 run-proxy，与代理名无关：wf1 与 wf2 写的是同一个目录，
        // stageProxyRuntime 每轮都整删重建。若按代理名分组，两个场景会落进不同组、无边、并行，
        // 然后互相删掉对方刚铺好的配置（表现为随机 bind failed 或请求转发到错误后端）。
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        ext.backend("s2") { version = "1.20.1" }
        ext.proxy("wf1") { routesTo("s1") }
        ext.proxy("wf2") { routesTo("s2") }
        ext.scenario("a") {
            backend = "s1"
            via = "wf1"
        }
        ext.scenario("b") {
            backend = "s2"
            via = "wf2"
        }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        assertTrue(
            edges["e2eB"].orEmpty().contains("e2eA"),
            "两个经代理场景共用同一个 run-proxy 目录，必须串行（不能按代理名分组），实际：${edges["e2eB"]}",
        )
    }

    @Test
    @DisplayName("经代理场景与不经代理场景之间不强制串行（后者不碰 run-proxy）")
    fun doNotSerializeProxyWithDirectScenarios() {
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        ext.backend("s2") { version = "1.20.1" }
        ext.proxy("wf") { routesTo("s1") }
        ext.scenario("proxied") {
            backend = "s1"
            via = "wf"
        }
        ext.scenario("plain") { backend = "s2" }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        // 后端的边由 scenariosByBackend 决定（两者后端不同，无边）；
        // 代理的边只应纳入经代理那一个场景，不该把 plain 也拖进代理链
        assertTrue(
            edges["e2ePlain"].orEmpty().isEmpty(),
            "不经代理的场景不碰 run-proxy，不该因为另一个场景经代理就被串到其后，实际：${edges["e2ePlain"]}",
        )
    }

    @Test
    @DisplayName("单场景不应产生任何顺序约束")
    fun leaveSingleScenarioUnconstrained() {
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        ext.scenario("only") { backend = "s1" }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        assertTrue(edges.isEmpty(), "单场景无需串行，实际：$edges")
    }

    @Test
    @DisplayName("运行期任务名应覆盖 prepare、机器人、进程驱动、直连、一键入口、集群与压测")
    fun coverAllRuntimeTaskKinds() {
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        ext.scenario("demo") { backend = "s1" }

        val names = scenarioRuntimeTaskNames(ext.declaredScenarios[0])

        assertEquals(
            listOf(
                McTestkitTaskNames.prepare("demo"),
                McTestkitTaskNames.launchBot("demo"),
                McTestkitTaskNames.launchDriver("demo"),
                McTestkitTaskNames.verify("demo"),
                McTestkitTaskNames.withBot("demo"),
                McTestkitTaskNames.withDriver("demo"),
                McTestkitTaskNames.cluster("demo"),
                McTestkitTaskNames.stress("demo"),
            ),
            names,
        )
    }

    @Test
    @DisplayName("声明 via 的场景应额外把经代理入口任务列入运行期任务")
    fun includeViaProxyEntryTask() {
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        ext.proxy("wf") { routesTo("s1") }
        ext.scenario("proxied") {
            backend = "s1"
            via = "wf"
        }

        val names = scenarioRuntimeTaskNames(ext.declaredScenarios[0])

        assertTrue(
            McTestkitTaskNames.verifyVia("proxied", "wf") in names,
            "经代理入口任务必须在运行期任务集内，实际：$names",
        )
        // 未声明 via 时不应凭空多出经代理入口任务
        val extDirect = extension()
        extDirect.backend("s1") { version = "1.20.1" }
        extDirect.scenario("plain") { backend = "s1" }
        assertTrue(
            scenarioRuntimeTaskNames(extDirect.declaredScenarios[0]).none { "Via" in it },
            "未声明 via 时不应出现经代理入口任务",
        )
    }

    @Test
    @DisplayName("同一场景的经代理入口应排在直连入口之后（两者写同一运行目录、争同一端口）")
    fun serializeViaEntryAfterDirectEntryOfSameScenario() {
        val ext = extension()
        ext.backend("s1") { version = "1.20.1" }
        ext.proxy("wf") { routesTo("s1") }
        ext.scenario("proxied") {
            backend = "s1"
            via = "wf"
        }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        // 单场景不存在跨场景边，但同场景双入口必须串行：
        // `./gradlew e2eProxied e2eProxiedViaWf` 时两个入口写同一运行目录、同一结果文件、争同一后端端口，
        // 并行即互清目录、互争端口。方向取「经代理排在直连之后」——直连更轻，先跑完先释放。
        assertTrue(
            edges["e2eProxiedViaWf"].orEmpty().contains("e2eProxied"),
            "经代理入口应排在同场景直连入口之后，实际：${edges["e2eProxiedViaWf"]}",
        )
    }

    @Test
    @DisplayName("共享非首后端的两个压测场景必须串行（不能只按首后端归组）")
    fun serializeStressScenariosSharingNonFirstBackend() {
        // 反例（未修前并行）：stressA backends(s1,s2) 归 s1 组，stressB backends(s2,s3) 归 s2 组——
        // 两组无交集、无边，于是并行。两者在共享后端 s2 上互清运行目录（FileAlreadyExistsException）、
        // 互争端口。集群/压测的全部 backendRefs 都是真实踩踏点，归组一个都不能漏。
        // 用**不经代理**的压测场景隔离验证后端归组（若同经一个代理，代理串行组会把它俩串起来、
        // 掩盖后端归组的缺口）。
        val ext = extension()
        ext.backend("s1") {
            version = "1.20.1"
            port = 25571
        }
        ext.backend("s2") {
            version = "1.20.1"
            port = 25572
        }
        ext.backend("s3") {
            version = "1.20.1"
            port = 25573
        }
        ext.scenario("stressA") {
            backends("s1", "s2")
            stress {
                botsPerServer = 1
                durationSeconds = 10
            }
        }
        ext.scenario("stressB") {
            backends("s2", "s3")
            stress {
                botsPerServer = 1
                durationSeconds = 10
            }
        }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        assertTrue(
            edges["e2eStressBStress"].orEmpty().contains("e2eStressAStress"),
            "共享 s2 的两个压测场景必须串行，实际：${edges["e2eStressBStress"]}",
        )
    }

    @Test
    @DisplayName("后端集合无交集的压测场景之间不应产生后端串行边")
    fun keepDisjointStressScenariosUnconstrainedOnBackend() {
        val ext = extension()
        ext.backend("s1") {
            version = "1.20.1"
            port = 25571
        }
        ext.backend("s2") {
            version = "1.20.1"
            port = 25572
        }
        ext.backend("s3") {
            version = "1.20.1"
            port = 25573
        }
        ext.backend("s4") {
            version = "1.20.1"
            port = 25574
        }
        ext.scenario("stressA") {
            backends("s1", "s2")
            stress {
                botsPerServer = 1
                durationSeconds = 10
            }
        }
        ext.scenario("stressB") {
            backends("s3", "s4")
            stress {
                botsPerServer = 1
                durationSeconds = 10
            }
        }

        val edges = sharedBackendOrderEdges(TopologyResolver.resolve(ext), ext.declaredScenarios)

        // 后端集合无交集且两场景都不经代理（压测 via 可选，本例不声明，绕开代理串行组）：后端边应为空。
        // 注意：两者若都经代理仍会经 run-proxy 串行组串起来——那是代理目录的约束，不是后端的。
        assertTrue(
            edges["e2eStressBStress"].orEmpty().isEmpty(),
            "后端集合无交集的压测不该因后端被串行，实际：${edges["e2eStressBStress"]}",
        )
    }
}
