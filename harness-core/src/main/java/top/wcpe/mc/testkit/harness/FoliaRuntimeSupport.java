package top.wcpe.mc.testkit.harness;

import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.RegionScheduler;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;

/**
 * Folia 专有调度器的静态调用面。
 *
 * <h2>为什么可以静态写</h2>
 * <p>harness-core 以 folia-api 为 compileOnly 编译依赖，三个调度器类型与
 * {@code Server#getGlobalRegionScheduler()} 等访问器在编译期全部可见——按禁反射规则
 * 「编译期可见即静态调用 + 运行期守卫」，反射属违规。运行期守卫在调用方：
 * 非 Folia 服务端（Paper / Spigot）的 {@code Server} 实现没有这些方法，
 * 首次执行此处任一方法会抛 {@link NoSuchMethodError}（{@link LinkageError} 一族），
 * 调用方捕获后缓存否定结论并降级走 Bukkit 调度器——一个进程生命周期内宿主平台不变，
 * 否定结论可安全缓存。</p>
 *
 * <h2>为什么参数全是 Object 而在内部 cast</h2>
 * <p>基类（McTestkitHarnessPlugin）必须在非 Folia 宿主上正常加载。若本门面的公开签名
 * 出现 Folia 类型，调用点的 invokedynamic / invokestatic 描述符会把这些类型写进
 * 基类常量池，验证器在检查实参可赋予形参时会被迫加载它们——基类在 Paper / Spigot 上
 * 连加载都过不去。签名全部 Object 化后，基类常量池里只有 java/lang 与 bukkit 类型；
 * Folia 类型的解析被推迟到本类真正被执行的那一刻（只发生在 Folia 宿主或调用方
 * 探测 try 之内），cast 代价忽略不计（调度投递本就远低于 tick 粒度瓶颈）。</p>
 */
final class FoliaRuntimeSupport {

    private FoliaRuntimeSupport() {
    }

    static Object globalRegionScheduler(Server server) {
        return server.getGlobalRegionScheduler();
    }

    static Object asyncScheduler(Server server) {
        return server.getAsyncScheduler();
    }

    static Object regionScheduler(Server server) {
        return server.getRegionScheduler();
    }

    /** GlobalRegionScheduler.run(Plugin, Consumer&lt;ScheduledTask&gt;)：立即在全局区域线程执行。 */
    static void run(Object scheduler, Plugin plugin, Runnable task) {
        ((GlobalRegionScheduler) scheduler).run(plugin, ignored -> task.run());
    }

    /** GlobalRegionScheduler.runDelayed(Plugin, Consumer&lt;ScheduledTask&gt;, long)；delay 须 &gt;= 1。 */
    static void runDelayed(Object scheduler, Plugin plugin, Runnable task, long delayTicks) {
        ((GlobalRegionScheduler) scheduler).runDelayed(plugin, ignored -> task.run(), Math.max(1L, delayTicks));
    }

    /** AsyncScheduler.runNow(Plugin, Consumer&lt;ScheduledTask&gt;)：不占主线程 / 区域线程的异步执行。 */
    static void runNow(Object scheduler, Plugin plugin, Runnable task) {
        ((AsyncScheduler) scheduler).runNow(plugin, ignored -> task.run());
    }

    /** RegionScheduler.execute(Plugin, Location, Runnable)：按位置解析所属区域线程执行。 */
    static void execute(Object scheduler, Plugin plugin, Location location, Runnable task) {
        ((RegionScheduler) scheduler).execute(plugin, location, task);
    }
}
