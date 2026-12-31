package probe;

import java.util.Map;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.messaging.PluginMessageListener;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** 服务端权威校验插件消息请求、回包和真实离场。 */
public final class PayloadProbe extends McTestkitHarnessPlugin implements PluginMessageListener {
    private static final String CHANNEL = "mc-testkit:payload";
    private static final byte[] REQUEST = {0, 1, 2};
    private static final byte[] RESPONSE = {3, 4, 5};
    private UUID playerId;
    private boolean roundTrip;

    @Override protected void onHarnessEnabled() {
        getServer().getMessenger().registerIncomingPluginChannel(this, CHANNEL, this);
        getServer().getMessenger().registerOutgoingPluginChannel(this, CHANNEL);
        runLater(1800L, () -> { if (!isFinished()) fail("插件消息往返超时"); });
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        if (!event.getPlayer().getName().equals("PayloadBot") || playerId != null) {
            fail("非预期身份或重复登录");
            return;
        }
        playerId = event.getPlayer().getUniqueId();
        sendReady(event.getPlayer());
    }

    @Override public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!CHANNEL.equals(channel) || playerId == null || !player.getUniqueId().equals(playerId)) {
            fail("插件消息来源身份不符");
            return;
        }
        if (!java.util.Arrays.equals(REQUEST, message)) {
            fail("插件消息请求字节不符");
            return;
        }
        runOnMainThread(() -> {
            player.sendPluginMessage(this, CHANNEL, RESPONSE);
            roundTrip = true;
        });
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        if (playerId == null || !event.getPlayer().getUniqueId().equals(playerId)) return;
        Map<String, String> details = Map.of("player", event.getPlayer().getName(), "roundTrip", String.valueOf(roundTrip), "bytes", "3");
        if (roundTrip) pass("服务端确认插件消息原始字节往返", details);
        else fail("玩家离场前未完成插件消息往返", details);
    }
}
