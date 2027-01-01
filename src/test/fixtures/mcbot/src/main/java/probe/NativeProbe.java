package probe;

import java.util.Map;
import net.kyori.adventure.text.Component;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** 只依据本服观察到的身份、指令执行时的实际槽位和退出事件判定。 */
public final class NativeProbe extends McTestkitHarnessPlugin {
    private final String mode = System.getenv("NATIVE_PROBE_MODE");
    private volatile boolean actionBarSent;
    private volatile boolean ready;
    private volatile boolean joined;
    private volatile int count;
    private volatile int observed = -1;

    @Override protected void onHarnessEnabled() {
        if (!getServer().getMinecraftVersion().equals(System.getenv("NATIVE_PROBE_VERSION"))) {
            fail("实际服务端版本与场景声明不一致");
            return;
        }
        runLater(800L, () -> { if (!isFinished()) fail("未在时限内完成离场"); });
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        if (!event.getPlayer().getName().equals("NativeBot") || joined) {
            fail("非预期身份或重复登录");
            return;
        }
        if (event.getPlayer().getInventory().getHeldItemSlot() == 5) {
            fail("起始槽位与目标槽位相同，无法验证切换");
            return;
        }
        joined = true;
        Player player = event.getPlayer();
        if ("basic".equals(mode)) return;
        // 故意先发相同前缀和同文动作栏。任何一条都不得解除系统消息等待。
        player.sendMessage("E2E_READY:native-probe-other");
        player.sendActionBar(Component.text("E2E_READY:native-probe"));
        if ("no-ready".equals(mode)) return;
        if ("delayed".equals(mode)) {
            player.getScheduler().runDelayed(this, task -> signal(player), null, 35L);
        } else {
            signal(player);
        }
    }

    private void signal(Player player) {
        if (player.getInventory().getHeldItemSlot() != 0 || count != 0) {
            fail("业务就绪前已执行动作");
            return;
        }
        ready = true;
        sendReady(player);
        // 过期的同文系统消息不能作为后续指令的响应。
        if ("stale".equals(mode)) player.sendMessage("NATIVE_SLOT:5");
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (sender instanceof Player && sender.getName().equals("NativeBot") && joined && args.length == 0) {
            observed = ((Player) sender).getInventory().getHeldItemSlot();
            count++;
            if (!"basic".equals(mode)) {
                Player player = (Player) sender;
                if (!"no-bar".equals(mode)) {
                    player.sendActionBar(Component.text("NATIVE_SLOT:" + observed));
                    actionBarSent = true;
                }
                if (!"stale".equals(mode)) player.sendMessage("NATIVE_SLOT:" + observed);
            }
        }
        return true;
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        if (!event.getPlayer().getName().equals("NativeBot")) return;
        int finalSlot = event.getPlayer().getInventory().getHeldItemSlot();
        Map<String, String> details = Map.of("joined", String.valueOf(joined), "commands", String.valueOf(count),
            "heldSlot", String.valueOf(observed), "quit", "true", "version", getServer().getMinecraftVersion(),
            "readySent", String.valueOf(ready), "actionBarSent", String.valueOf(actionBarSent),
            "finalSlot", String.valueOf(finalSlot));
        boolean complete = "basic".equals(mode) ? finalSlot == 5 : ready && !"stale".equals(mode) && finalSlot == 6;
        if (joined && count == 1 && observed == 5 && complete) {
            pass("服务端确认玩家动作顺序、命令与离场", details);
        } else {
            fail("动作缺失、重复或槽位不符", details);
        }
    }
}
