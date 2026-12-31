package probe;

import java.util.Map;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** 两个运行时共用同一判据。聊天回执只用来避免异步聊天事件与退出竞态。 */
public final class ExampleBotProbe extends McTestkitHarnessPlugin {
    private Player player;
    private boolean ready;
    private boolean matched;
    private int chats;

    @Override protected void onHarnessEnabled() {
        runLater(1200L, () -> {
            if (!isFinished()) fail("未在时限内完成示例");
        });
    }

    @EventHandler public synchronized void join(PlayerJoinEvent event) {
        if (player != null || !"ExampleBot".equals(event.getPlayer().getName()) || !"example-bot".equals(scenarioId)) {
            fail("重复登录、身份或场景不符");
            return;
        }
        player = event.getPlayer();
        if ("missing-ready".equals(System.getenv("EXAMPLE_MODE"))) {
            player.sendMessage("E2E_READY:example-bot-other");
        } else {
            ready = true;
            sendReady(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public synchronized void chat(AsyncPlayerChatEvent event) {
        if (event.getPlayer() != player || isFinished()) return;
        chats++;
        matched = ready && "mc-testkit example bot says hello".equals(event.getMessage());
        player.sendMessage("EXAMPLE_CHAT_RECEIVED");
    }

    @EventHandler public synchronized void quit(PlayerQuitEvent event) {
        if (event.getPlayer() != player || isFinished()) return;
        Map<String, String> details = Map.of(
            "game", getServer().getMinecraftVersion(), "scenario", scenarioId, "player", player.getName(),
            "ready", String.valueOf(ready), "chats", String.valueOf(chats),
            "matched", String.valueOf(matched), "quit", "true"
        );
        if (matched && chats == 1) {
            pass("已确认本轮示例玩家的聊天和离场", details);
        } else {
            fail("本轮未观察到就绪后的唯一正确聊天", details);
        }
    }
}
