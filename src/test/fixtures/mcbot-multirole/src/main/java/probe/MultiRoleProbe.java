package probe;

import java.io.IOException;
import java.nio.file.Files;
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
    private final boolean isolate = "isolate".equals(mode) || "slow".equals(mode);
    private final Set<String> parked = new HashSet<>();
    private boolean injected;
    private int burst;
    private final Map<String, Player> joined = new HashMap<>();
    private final Set<String> first = new HashSet<>();
    private final Set<String> second = new HashSet<>();
    private final Set<String> chatted = new HashSet<>();
    private final Set<String> quit = new HashSet<>();

    @Override protected void onHarnessEnabled() {
        if ("slow".equals(mode)) {
            getServer().getMessenger().registerOutgoingPluginChannel(this, "probe:burst");
        }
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
        // 五人均已加入后，在各自区域的下一次调度再发就绪信号，避免尚在登录时提前推进。
        if (joined.size() == ROLES.size()) {
            for (Player member : joined.values()) {
                member.getScheduler().run(this, task -> {
                    if (!isFinished() && member.isOnline()) sendReady(member);
                }, null);
            }
        }
    }

    @Override public synchronized boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String name = sender.getName();
        String role = ROLES.get(name);
        if (!(sender instanceof Player player) || joined.get(name) != player || args.length != 2 ||
            !args[0].equals(role) || player.getInventory().getHeldItemSlot() != SLOTS.get(role)) {
            fail("命令身份或角色参数不符", details());
            return true;
        }
        if (args[1].equals("park") && ("cancel".equals(mode) || "eof".equals(mode))) {
            if (first.size() != ROLES.size() || !parked.add(name)) {
                fail("未到齐或重复挂起", details());
            } else if (parked.size() == ROLES.size()) {
                try {
                    Files.createFile(resultFile.toPath().resolveSibling("roles-parked"));
                } catch (IOException error) {
                    fail("无法登记本轮挂起信号", details());
                }
            }
            return true;
        }
        if (isolate && args[1].equals("fault") && name.equals("Target") && first.size() == ROLES.size() && !injected) {
            injected = true;
            if ("slow".equals(mode)) {
                if (!player.getListeningPluginChannels().contains("probe:burst")) {
                    fail("目标角色未注册突发频道", details());
                    return true;
                }
                for (int index = 0; index < 48; index++) {
                    player.sendPluginMessage(this, "probe:burst", new byte[]{(byte) index});
                    burst++;
                }
                sendControlMessage(player, "BURST_END");
            } else {
                player.kickPlayer("probe disconnect");
            }
            return true;
        }
        boolean valid = switch (args[1]) {
            case "0" -> first.add(name);
            case "1" -> first.size() == ROLES.size() && (!isolate || (quit.contains("Target") && !name.equals("Target")))
                && second.add(name);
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
        if (joined.get(name) != player || second.size() != expectedSurvivors() || !second.contains(name) ||
            !event.getMessage().equals(role + "-ready") || !chatted.add(name)) {
            fail("聊天顺序、内容或身份不符", details());
            return;
        }
        player.sendMessage("ROLE_CHAT:" + role);
    }

    @EventHandler public synchronized void onQuit(PlayerQuitEvent event) {
        String name = event.getPlayer().getName();
        if (isFinished()) return;
        if (joined.get(name) != event.getPlayer() || !quit.add(name)) {
            fail("离场身份无效", details());
        } else if (isolate && name.equals("Target")) {
            if (!injected || quit.size() != 1 || !second.isEmpty() || ("slow".equals(mode) && burst != 48)) {
                fail("目标角色未按计划离场", details());
                return;
            }
            // 跨区域投递只通过各自玩家调度器，不在离场线程直接操作同伴。
            joined.forEach((id, player) -> {
                if (!id.equals("Target")) {
                    player.getScheduler().run(this, task -> sendControlMessage(player, "TARGET_LEFT"), null);
                }
            });
        } else if (!chatted.contains(name)) {
            fail("角色未完成聊天即离场", details());
        } else if (quit.size() == ROLES.size() && chatted.size() == expectedSurvivors()) {
            pass("服务端确认指定角色按轮次行动并离场", details());
        }
    }

    private int expectedSurvivors() {
        return isolate ? ROLES.size() - 1 : ROLES.size();
    }

    private Map<String, String> details() {
        return Map.of("game", getServer().getMinecraftVersion(), "joined", String.valueOf(joined.size()),
            "first", String.valueOf(first.size()), "second", String.valueOf(second.size()),
            "chat", String.valueOf(chatted.size()), "quit", String.valueOf(quit.size()),
            "mode", mode, "parked", String.valueOf(parked.size()), "burst", String.valueOf(burst),
            "targetLeft", String.valueOf(quit.contains("Target")));
    }
}
