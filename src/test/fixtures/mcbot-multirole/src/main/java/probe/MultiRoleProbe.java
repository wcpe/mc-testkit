package probe;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** 只根据本轮入服、命令执行时的实际槽位、聊天及离场事件判定。 */
public final class MultiRoleProbe extends McTestkitHarnessPlugin {
    private static final Map<String, String> ROLES = Map.of(
        "Admin", "admin", "Target", "target", "Worker1", "worker", "Worker2", "worker", "Worker3", "worker"
    );
    private static final Map<String, Integer> SLOTS = Map.of("admin", 1, "target", 2, "worker", 3);
    private final String mode = System.getenv("PROBE_MODE");
    private final Map<String, Player> joined = new HashMap<>();
    private final Set<String> first = new HashSet<>();
    private final Set<String> second = new HashSet<>();
    private final Set<String> chatted = new HashSet<>();
    private final Set<String> quit = new HashSet<>();

    @Override protected void onHarnessEnabled() {
        runLater(1200L, () -> {
            synchronized (this) {
                if (!isFinished()) fail("多角色动作或离场未完成", details());
            }
        });
    }

    @EventHandler public synchronized void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String name = player.getName();
        if (!ROLES.containsKey(name) || joined.putIfAbsent(name, player) != null) {
            fail("身份不符或重复登录", details());
            return;
        }
        sendReady(player);
    }

    @Override public synchronized boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String name = sender.getName();
        String role = ROLES.get(name);
        if (!(sender instanceof Player player) || joined.get(name) != player || args.length != 2 ||
            !args[0].equals(role) || player.getInventory().getHeldItemSlot() != SLOTS.get(role)) {
            fail("命令身份或角色参数不符", details());
            return true;
        }
        boolean valid = switch (args[1]) {
            case "0" -> first.add(name);
            case "1" -> first.size() == ROLES.size() && second.add(name);
            default -> false;
        };
        if (!valid) {
            fail("未到齐即推进或重复执行", details());
            return true;
        }
        if (name.equals("Target") && args[1].equals("0")) {
            if ("timeout".equals(mode)) return true;
            if ("disconnect".equals(mode)) {
                player.kickPlayer("probe disconnect");
                return true;
            }
        }
        player.sendMessage("ROLE_SLOT:" + role + ":" + args[1] + ":" + player.getInventory().getHeldItemSlot());
        return true;
    }

    @EventHandler public synchronized void onChat(AsyncPlayerChatEvent event) {
        Player player = event.getPlayer();
        String name = player.getName();
        String role = ROLES.get(name);
        if (joined.get(name) != player || second.size() != ROLES.size() ||
            !event.getMessage().equals(role + "-ready") || !chatted.add(name)) {
            fail("聊天顺序、内容或身份不符", details());
            return;
        }
        player.sendMessage("ROLE_CHAT:" + role);
    }

    @EventHandler public synchronized void onQuit(PlayerQuitEvent event) {
        String name = event.getPlayer().getName();
        if (joined.get(name) != event.getPlayer() || !quit.add(name) || !chatted.contains(name)) {
            fail("角色未完成聊天即离场", details());
        } else if (quit.size() == ROLES.size()) {
            pass("服务端确认全部角色按轮次行动并离场", details());
        }
    }

    private Map<String, String> details() {
        return Map.of("game", getServer().getMinecraftVersion(), "joined", String.valueOf(joined.size()),
            "first", String.valueOf(first.size()), "second", String.valueOf(second.size()),
            "chat", String.valueOf(chatted.size()), "quit", String.valueOf(quit.size()));
    }
}
