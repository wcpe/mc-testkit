package probe;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** 只依据服务端真实观察的聊天、视角、位置和离场事件判定结果。 */
public final class ActionProbe extends McTestkitHarnessPlugin {
    private Player player;
    private Location start;
    private final AtomicBoolean chat = new AtomicBoolean();
    private final AtomicBoolean look = new AtomicBoolean();
    private final AtomicBoolean moved = new AtomicBoolean();

    @Override protected void onHarnessEnabled() {
        runLater(1600L, () -> { if (!isFinished()) fail("动作或离场未完成"); });
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        if (player != null) {
            fail("重复入服");
            return;
        }
        player = event.getPlayer();
        start = player.getLocation().clone();
        // 等待 Paper/Folia 完成登录传送后再发送业务就绪，避免测试桩传送覆盖后续视角动作。
        runLater(5L, () -> {
            sendReady(player);
            player.sendMessage("ACTION_START:" + start.getX() + "," + start.getY() + "," + start.getZ());
        });
    }

    @EventHandler public void onMove(PlayerMoveEvent event) {
        if (event.getPlayer() != player || event.getTo() == null) return;
        if (Math.abs(Math.abs(event.getTo().getYaw()) - 90.0f) < 2.0f &&
            Math.abs(event.getTo().getPitch() + 15.0f) < 2.0f) {
            look.set(true);
        }
        if (event.getTo().distanceSquared(start) > 1.0) moved.set(true);
    }

    @EventHandler public void onChat(AsyncPlayerChatEvent event) {
        if (event.getPlayer() == player && event.getMessage().equals("hello-actions")) {
            chat.set(true);
        }
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) {
        if (event.getPlayer() != player) return;
        if (Math.abs(Math.abs(player.getLocation().getYaw()) - 90.0f) < 2.0f &&
            Math.abs(player.getLocation().getPitch() + 15.0f) < 2.0f) {
            look.set(true);
        }
        Map<String, String> details = Map.of(
            "chat", String.valueOf(chat.get()),
            "look", String.valueOf(look.get()),
            "moved", String.valueOf(moved.get()),
            "yaw", String.valueOf(player.getLocation().getYaw()),
            "pitch", String.valueOf(player.getLocation().getPitch()),
            "joined", "true",
            "quit", "true",
            "game", getServer().getMinecraftVersion()
        );
        if (chat.get() && look.get() && moved.get()) {
            pass("服务端确认聊天、视角和移动", details);
        } else {
            fail("服务端未确认全部动作", details);
        }
    }
}
