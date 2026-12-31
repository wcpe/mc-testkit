package probe;

import java.util.Map;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** 服务端实际传送玩家，位置校正由 mcbot IPC 遥测接收。 */
public final class StateProbe extends McTestkitHarnessPlugin {
    private UUID playerId;
    private boolean teleported;

    @Override protected void onHarnessEnabled() {
        runLater(1800L, () -> { if (!isFinished()) fail("位置校正场景超时"); });
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        if (!event.getPlayer().getName().equals("StateBot") || playerId != null) {
            fail("非预期身份或重复登录");
            return;
        }
        playerId = event.getPlayer().getUniqueId();
        Player player = event.getPlayer();
        sendReady(player);
        runLater(30L, () -> {
            if (!isFinished() && player.isOnline()) {
                Location target = new Location(player.getWorld(), 20.5, 80.0, 20.5, 90.0f, 0.0f);
                player.teleportAsync(target).thenAccept(success -> teleported = success);
            }
        });
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        if (playerId == null || !event.getPlayer().getUniqueId().equals(playerId)) return;
        if (teleported) {
            pass("服务端确认玩家发生位置校正并完成离场", Map.of("player", event.getPlayer().getName(), "teleported", "true"));
        } else {
            fail("服务端未观察到位置校正", Map.of("player", event.getPlayer().getName(), "teleported", "false"));
        }
    }
}
