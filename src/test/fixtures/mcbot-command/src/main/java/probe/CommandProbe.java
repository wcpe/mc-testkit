package probe;

import java.util.Map;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.GameRule;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** 仅以服务端命令事件和真实离场判定 console 通道成功。 */
public final class CommandProbe extends McTestkitHarnessPlugin {
    private UUID playerId;

    @Override protected void onHarnessEnabled() {
        runLater(1800L, () -> { if (!isFinished()) fail("console 命令场景超时"); });
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        if (!event.getPlayer().getName().equals("CommandBot") || playerId != null) {
            fail("非预期身份或重复登录");
            return;
        }
        if (!Boolean.TRUE.equals(event.getPlayer().getWorld().getGameRuleValue(GameRule.DO_DAYLIGHT_CYCLE))) {
            fail("世界规则初始值不符");
            return;
        }
        playerId = event.getPlayer().getUniqueId();
        sendReady(event.getPlayer());
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        if (playerId == null || !event.getPlayer().getUniqueId().equals(playerId)) return;
        boolean commandSeen = Boolean.FALSE.equals(event.getPlayer().getWorld().getGameRuleValue(GameRule.DO_DAYLIGHT_CYCLE));
        if (commandSeen) {
            pass("服务端确认 console 命令实际改变世界状态", Map.of("player", event.getPlayer().getName(), "stateChanged", "true"));
        } else {
            fail("未观察到 console 命令造成的世界状态变化", Map.of("player", event.getPlayer().getName(), "stateChanged", "false"));
        }
    }
}
