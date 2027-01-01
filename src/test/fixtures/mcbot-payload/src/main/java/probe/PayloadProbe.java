package probe;

import java.util.Map;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.event.player.PlayerUnregisterChannelEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.messaging.PluginMessageListener;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** 服务端权威校验插件消息请求、回包和真实离场。 */
public final class PayloadProbe extends McTestkitHarnessPlugin implements PluginMessageListener {
    private static final String CHANNEL = "mc-testkit:payload";
    private static final byte[][] REQUESTS = {{0, 1, 2}, {5, 0, -1}};
    private static final byte[][] RESPONSES = {{3, 4, 5}, {-128, 0, 7}};
    private UUID playerId;
    private int rounds;
    private boolean registered;
    private boolean unregistered;

    @EventHandler public void register(PlayerRegisterChannelEvent event) {
        if (CHANNEL.equals(event.getChannel()) && event.getPlayer().getUniqueId().equals(playerId)) registered = true;
    }

    @EventHandler public void unregister(PlayerUnregisterChannelEvent event) {
        if (CHANNEL.equals(event.getChannel()) && event.getPlayer().getUniqueId().equals(playerId)) {
            unregistered = true;
            sendControlMessage(event.getPlayer(), "PAYLOAD_UNREGISTERED");
        }
    }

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
        if (!registered || unregistered || rounds >= REQUESTS.length || !java.util.Arrays.equals(REQUESTS[rounds], message)) {
            fail("插件消息请求字节不符");
            return;
        }
        player.sendPluginMessage(this, CHANNEL, RESPONSES[rounds++]);
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        if (playerId == null || !event.getPlayer().getUniqueId().equals(playerId)) return;
        Map<String, String> details = Map.of("rounds", String.valueOf(rounds), "registered", String.valueOf(registered),
            "unregistered", String.valueOf(unregistered));
        if (registered && unregistered && rounds == 2) pass("两轮请求与频道注销均已确认", details);
        else fail("离场前未完成两轮请求或注销", details);
    }
}
