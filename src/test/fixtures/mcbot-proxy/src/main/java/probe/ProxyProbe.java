package probe;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import top.wcpe.mc.testkit.harness.McTestkitEnv;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** BungeeCord 的标准 Connect 消息通过当前玩家转发，无需下载附加命令模块。 */
public final class ProxyProbe extends McTestkitHarnessPlugin {
    private final String backend = System.getenv(McTestkitEnv.BACKEND_NAME);
    private final String mode = System.getenv("PROBE_ROUTE_MODE");
    private UUID owner;
    private boolean switching;
    private int requests;

    @Override protected void onHarnessEnabled() {
        getServer().getMessenger().registerOutgoingPluginChannel(this, "BungeeCord");
        getServer().getMessenger().registerOutgoingPluginChannel(this, "probe:world");
        getServer().getMessenger().registerIncomingPluginChannel(this, "probe:world", (channel, player, data) -> {
            if (!"second".equals(backend) || !player.getUniqueId().equals(owner) || ++requests != 1 ||
                    !java.util.Arrays.equals(data, new byte[]{1, 0, 2})) {
                fail("跨服频道身份、内容或次数不符");
                return;
            }
            player.sendPluginMessage(this, channel, new byte[]{5, 0, 6});
        });
    }

    @EventHandler public void login(PlayerLoginEvent event) {
        if ("reject".equals(mode) && "second".equals(backend)) {
            event.disallow(PlayerLoginEvent.Result.KICK_OTHER, "probe-rejected");
            fail("目标服拒绝进入", Map.of("reason", "rejected"));
        }
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (owner != null || !player.getName().equals("ProxyProbe")) {
            fail("错误身份或额外入服");
            return;
        }
        owner = player.getUniqueId();
        if ("first".equals(backend)) {
            if ("stale".equals(mode)) sendControlMessage(player, "PROBE_TARGET");
            sendReady(player);
        } else if ("stale".equals(mode)) {
            // 只有旧后端发过目标消息，若控制端误用历史将触发第二服的频道或切槽操作。
            sendControlMessage(player, "UNRELATED");
            runLater(40L, () -> {
                if (!isFinished()) fail("新世界没有目标就绪", Map.of("reason", "stale", "requests", String.valueOf(requests)));
            });
        } else {
            sendControlMessage(player, "PROBE_TARGET");
        }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player) || !player.getUniqueId().equals(owner)) return false;
        if ("probechange".equals(command.getName()) && "first".equals(backend) && !switching) {
            switching = true;
            if ("cancel".equals(mode) || "wrong".equals(mode)) {
                if ("wrong".equals(mode)) {
                    sendControlMessage(player, "PROBE_TARGET");
                    runLater(60L, () -> fail("错误后端不能替代切服", Map.of("reason", "wrong")));
                }
                // 取消用例不切服，保持连接直到控制器的切换预算耗尽。
                return true;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream stream = new DataOutputStream(bytes)) {
                stream.writeUTF("Connect");
                stream.writeUTF("second");
            } catch (IOException e) {
                fail("无法编码切服请求");
                return true;
            }
            player.sendPluginMessage(this, "BungeeCord", bytes.toByteArray());
        } else if ("probecheck".equals(command.getName()) && !switching && player.getInventory().getHeldItemSlot() == 4) {
            if ("second".equals(backend) && requests != 1) fail("没有收到唯一的本轮频道请求");
            else pass("目标服已确认玩家和快捷栏", Map.of("backend", backend, "slot", "4", "requests", String.valueOf(requests)));
        } else fail("后端、命令或槽位不符");
        return true;
    }
}
