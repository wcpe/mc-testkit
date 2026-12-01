package top.wcpe.mc.testkit.harness;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 常驻批量「重指场景」命令解析的契约。
 *
 * <p>这组测试钉住的是常驻批量地基里唯一有真正分支的解析逻辑。它的边界错了
 * 不会让服务端崩溃，只会让 rearm <b>静默切错场景</b>——于是一次判定的结论写进
 * 上一场景的结果文件，两个场景的结论互相覆盖，外部看到的「全绿」里有假绿。
 * 这种静默失真比直接失败危险得多，因此每个分支都必须在这里钉死。
 *
 * <p>命令形态：{@code mc-testkit-rearm <newScenarioId> <resultFilePath>}。
 * 场景 id 不得含空白；结果文件路径是其余全部内容（其中可含空格）。
 */
class PersistentBatchRearmTest {

    @Test
    @DisplayName("标准重指命令被识别并解析出场景与结果文件")
    void parsesStandardRearmCommand() {
        String command = "mc-testkit-rearm scenario-b /var/e2e/results/b.properties";
        assertTrue(PersistentBatchRearm.isRearmCommand(command));

        PersistentBatchRearm.Target target = PersistentBatchRearm.parse(command);
        assertEquals("scenario-b", target.scenarioId);
        assertEquals("/var/e2e/results/b.properties", target.resultFilePath);
    }

    @Test
    @DisplayName("结果文件路径里的空格原样保留（其余全部内容）")
    void resultFilePathPreservesSpaces() {
        // 与 E2E_CMD 命令体「冒号原样保留」同一思路：路径是首段之后的全部内容，
        // 不能按段数切——否则含空格的路径会被截断成第一段，rearm 写到错误位置。
        PersistentBatchRearm.Target target =
            PersistentBatchRearm.parse("mc-testkit-rearm scenario-c /var/e2e/my results/c.properties");

        assertEquals("scenario-c", target.scenarioId);
        assertEquals("/var/e2e/my results/c.properties", target.resultFilePath,
            "路径里的空格必须原样保留，否则结果文件写到错误位置");
    }

    @Test
    @DisplayName("缺结果文件路径时解析失败（返回 null）而不是猜一个默认路径")
    void missingResultFilePathIsRejected() {
        // 只给了场景 id：rearm 缺一半参数，宁可如实判失败也不猜——
        // 猜一个默认路径会让结论写进上一场景的文件，造成静默串场。
        assertNull(PersistentBatchRearm.parse("mc-testkit-rearm scenario-b"));
    }

    @Test
    @DisplayName("完全没有参数时解析失败")
    void noArgsIsRejected() {
        assertNull(PersistentBatchRearm.parse("mc-testkit-rearm "));
        assertNull(PersistentBatchRearm.parse("mc-testkit-rearm   "));
    }

    @Test
    @DisplayName("场景 id 为空白时解析失败")
    void blankScenarioRejected() {
        // 多个前导空格后场景 id 实际为空：trim 后首段是路径本身，参数错位，
        // 这种形态必须判失败而不是把路径误当场景 id。
        assertNull(PersistentBatchRearm.parse("mc-testkit-rearm    "));
    }

    @Test
    @DisplayName("结果文件路径为纯空白时解析失败")
    void blankResultPathIsRejected() {
        assertNull(PersistentBatchRearm.parse("mc-testkit-rearm scenario-b    "));
    }

    @Test
    @DisplayName("非重指命令不被误识别")
    void nonRearmCommandNotMatched() {
        assertFalse(PersistentBatchRearm.isRearmCommand("give player minecraft:stone"));
        assertFalse(PersistentBatchRearm.isRearmCommand("mc-testkit-rearm"));
        assertFalse(PersistentBatchRearm.isRearmCommand(null));
        assertNull(PersistentBatchRearm.parse("give player minecraft:stone"));
        assertNull(PersistentBatchRearm.parse(null));
    }

    @Test
    @DisplayName("前缀后多空格分隔也能正确解析")
    void extraWhitespaceBetweenArgs() {
        // 输入可能带多个空格：解析按空白压缩，不应因空格数不同而失败。
        PersistentBatchRearm.Target target =
            PersistentBatchRearm.parse("mc-testkit-rearm   scenario-d    /var/e2e/d.properties");

        assertEquals("scenario-d", target.scenarioId);
        assertEquals("/var/e2e/d.properties", target.resultFilePath);
    }

    @Test
    @DisplayName("persistentBatch 布尔解析：true/1/yes 启用，其余一律不启用")
    void persistentBatchFlagParsing() {
        // 启用的三种写法（大小写不敏感、去空白）
        assertTrue(McTestkitEnv.parsePersistentBatchFlag("true"));
        assertTrue(McTestkitEnv.parsePersistentBatchFlag("TRUE"));
        assertTrue(McTestkitEnv.parsePersistentBatchFlag(" true "));
        assertTrue(McTestkitEnv.parsePersistentBatchFlag("1"));
        assertTrue(McTestkitEnv.parsePersistentBatchFlag("yes"));
        assertTrue(McTestkitEnv.parsePersistentBatchFlag("YES"));
        assertTrue(McTestkitEnv.parsePersistentBatchFlag(" yes "));

        // 默认必须落在「每场景起停」车道：null / 空 / 任何非标值都不启用
        assertFalse(McTestkitEnv.parsePersistentBatchFlag(null));
        assertFalse(McTestkitEnv.parsePersistentBatchFlag(""));
        assertFalse(McTestkitEnv.parsePersistentBatchFlag("false"));
        assertFalse(McTestkitEnv.parsePersistentBatchFlag("0"));
        assertFalse(McTestkitEnv.parsePersistentBatchFlag("no"));
        assertFalse(McTestkitEnv.parsePersistentBatchFlag("enable"),
            "非标值不得悄悄切进常驻模式，否则编排随手一写就改变了车道语义");
    }

    @Test
    @DisplayName("CI 未注入 PERSISTENT_BATCH 时 isPersistentBatch 为 false（不误切常驻）")
    void persistentBatchDefaultsToFalseWhenEnvUnset() {
        // CI 环境不设 MC_TESTKIT_E2E_PERSISTENT_BATCH：必须安全落在默认车道。
        // 这条与 ResultWriterTest 里的「serveIdleDetectionIsFalseWhenScenarioEnvUnset」同型——
        // 未下发开关时不得误判进特殊模式。
        assertFalse(McTestkitEnv.isPersistentBatch(),
            "未下发 PERSISTENT_BATCH 时必须落在每场景起停车道");
    }
}
