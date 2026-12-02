package top.wcpe.mc.testkit.harness;

/**
 * 常驻批量模式「重指场景」命令的解析逻辑，纯 JDK、零 Bukkit 依赖。
 *
 * <p>抽成独立类是为了能在纯 JUnit 里真正验证：{@code McTestkitHarnessPlugin}
 * 继承 {@code JavaPlugin}，而 paper-api 是 {@code compileOnly}，测试类路径上没有它，
 * 无法直接实例化插件类。命令解析是常驻批量地基里唯一有真正分支的部分
 * （缺参数 / 空白 / 多段路径），它的边界错了会让 rearm 静默切错场景，
 * 因此必须在这里钉死，而不是留在插件私有方法里测不到。
 *
 * <p>命令形态：{@code mc-testkit-rearm <newScenarioId> <resultFilePath>}。
 * 场景 id 不得含空白；结果文件路径是<b>其余全部内容</b>（故其中可含空格）。
 */
final class PersistentBatchRearm {

    /** 重指内部命令前缀（带尾随空格），插件据此短路识别而不下发 console。 */
    static final String COMMAND_PREFIX = "mc-testkit-rearm ";

    private PersistentBatchRearm() {
    }

    /** 解析结果：重指目标场景 id 与结果文件路径。 */
    static final class Target {
        final String scenarioId;
        final String resultFilePath;

        Target(String scenarioId, String resultFilePath) {
            this.scenarioId = scenarioId;
            this.resultFilePath = resultFilePath;
        }
    }

    /**
     * 判断一条 console 命令是否为常驻批量重指请求。
     *
     * @param command 已去前导 {@code /} 的命令
     * @return 是重指请求返回 true
     */
    static boolean isRearmCommand(String command) {
        return command != null && command.startsWith(COMMAND_PREFIX);
    }

    /**
     * 解析重指命令的参数。
     *
     * <p>在<b>首个</b>空白处切分：第一段是场景 id，其余全部内容是结果文件路径
     * （故路径里若含空格也能原样保留，与 {@code E2E_CMD} 命令体的「冒号原样保留」同一思路）。
     *
     * @param command 已去前导 {@code /} 的完整命令（须先经 {@link #isRearmCommand} 确认）
     * @return 解析出的重指目标；参数缺失或任一段为空白时返回 {@code null}（调用方据此回执格式错误）
     */
    static Target parse(String command) {
        if (!isRearmCommand(command)) {
            return null;
        }
        String args = command.substring(COMMAND_PREFIX.length()).trim();
        if (args.isEmpty()) {
            return null;
        }
        // 首个空白处切成 2 段：场景 id 不得含空白，路径是其余全部内容
        String[] parts = args.split("\\s+", 2);
        if (parts.length < 2 || parts[0].isEmpty() || parts[1].trim().isEmpty()) {
            return null;
        }
        return new Target(parts[0], parts[1].trim());
    }
}
