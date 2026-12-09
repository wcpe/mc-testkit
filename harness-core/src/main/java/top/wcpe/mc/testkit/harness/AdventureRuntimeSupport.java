package top.wcpe.mc.testkit.harness;

import java.util.List;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;

/**
 * Adventure 与 Paper 专有命令反馈通道的静态调用面。
 *
 * <h2>为什么可以静态写</h2>
 * <p>{@code PlainTextComponentSerializer} 与 {@code Server#createCommandSender(Consumer)}
 * 在 compileOnly 的 paper-api / adventure 编译类路径上全部可见——按禁反射规则
 * 「编译期可见即静态调用 + 运行期守卫」，原先逐行文本重复 {@code Class.forName} +
 * {@code getMethod} 的写法既是违规反射，又是热路径不缓存的双重问题。</p>
 *
 * <h2>宿主差异守卫</h2>
 * <p>纯 Spigot 不带 adventure；老 Paper 没有 {@code createCommandSender}。这些
 * 「宿主 API 版本差异」无法用静态类型表达，但也不需要反射探测：首次执行
 * {@link #createCapturingSender} 时缺失的类型 / 方法会以 {@link NoClassDefFoundError} /
 * {@link NoSuchMethodError}（{@link LinkageError} 一族）抛出，调用方捕获后缓存否定结论
 * 并降级到真实 console sender——一个进程生命周期内宿主平台不变，否定结论可安全缓存。</p>
 */
final class AdventureRuntimeSupport {

    private AdventureRuntimeSupport() {
    }

    /**
     * 造一个能把命令输出采集成纯文本的 sender。
     *
     * <p>消费者收到的 {@code Component} 转成不带颜色码的纯文本：回执是给断言与日志看的，
     * 保留颜色码会让「输出里到底写了什么」更难读。空白行不入列，与原实现一致。</p>
     *
     * @param server   当前服务端（须为带 adventure 且实现了 createCommandSender 的 Paper 一族）
     * @param captured 收集命令输出的列表（按服务端调用顺序）
     * @return 捕获型 sender
     */
    static CommandSender createCapturingSender(Server server, List<String> captured) {
        return server.createCommandSender(component -> {
            String text = PlainTextComponentSerializer.plainText().serialize(component);
            if (text != null && !text.trim().isEmpty()) {
                captured.add(text.trim());
            }
        });
    }
}
