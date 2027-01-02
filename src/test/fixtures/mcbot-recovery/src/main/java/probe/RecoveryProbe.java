package probe;

import io.papermc.paper.event.packet.PlayerChunkLoadEvent;
import io.papermc.paper.event.packet.PlayerChunkUnloadEvent;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Cow;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import top.wcpe.mc.testkit.harness.McTestkitEnv;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** 以服务器实际世界、容器、实体和移动结果为准，客户端不能提交判定。 */
public final class RecoveryProbe extends McTestkitHarnessPlugin {
    private static final String CHANNEL = "probe:target";
    private final String mode = System.getenv("RECOVERY_MODE");
    private final String backend = System.getenv(McTestkitEnv.BACKEND_NAME);
    private final boolean staleOnly = Boolean.parseBoolean(System.getenv("RECOVERY_STALE_ONLY"));
    private final boolean proxy = "transfer".equals(mode);
    private final boolean second = "second".equals(backend);
    private UUID identity;
    private Player traveler;
    private Player observer;
    private Cow target;
    private boolean chunkSent;
    private int round, joins, leaves, deaths, checks, observations, hits, arrivals, sent;
    private boolean observerLeft;
    private String stage = "absent";

    @Override protected void onHarnessEnabled() {
        getServer().getMessenger().registerOutgoingPluginChannel(this, CHANNEL);
        getServer().getMessenger().registerIncomingPluginChannel(this, CHANNEL, (channel, player, data) -> {
            if (data.length != 2) {
                fail("测试请求长度错误");
                return;
            }
            String action = switch (data[0]) {
                case 2 -> "gear";
                case 3 -> "window";
                case 4 -> "entity";
                default -> "invalid";
            };
            apply(player, action, Integer.toString(data[1]));
        });
        if (proxy) {
            getServer().getMessenger().registerOutgoingPluginChannel(this, "BungeeCord");
            try {
                Files.createFile(resultFile.toPath().resolveSibling(backend + ".ready"));
            } catch (IOException error) {
                fail("无法登记本轮后端就绪");
                return;
            }
        }
        runLater(3600L, () -> {
            synchronized (this) {
                if (!isFinished()) fail("恢复验收超时", facts());
            }
        });
    }

    private boolean require(boolean valid, String reason) {
        if (!valid && !isFinished()) fail(reason, facts());
        return valid && !isFinished();
    }

    @EventHandler public synchronized void join(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        if (p.getName().equals("Observer")) {
            if (!require(!second && observer == null, "旁观者被重连或切服")) return;
            observer = p;
            p.getScheduler().run(this, task -> sendReady(p), null);
            return;
        }
        if (!require(p.getName().equals("Traveler") && traveler == null && stage.equals("absent")
            && (identity == null || identity.equals(p.getUniqueId())), "玩家身份或入服次数不符")) return;
        traveler = p;
        identity = p.getUniqueId();
        joins++;
        round = proxy ? (second ? 2 : joins * 2 - 1) : joins;
        prepare(p);
    }

    // 只在测试区域已下发后触发方块变化，避免服务端把变化合入区块首包。
    @EventHandler public synchronized void sent(PlayerChunkLoadEvent event) {
        if (event.getPlayer() == traveler && event.getChunk().getX() == 0 && event.getChunk().getZ() == 0) {
            chunkSent = true;
        }
    }

    @EventHandler public synchronized void unloaded(PlayerChunkUnloadEvent event) {
        if (event.getPlayer() == traveler && event.getChunk().getX() == 0 && event.getChunk().getZ() == 0) {
            chunkSent = false;
        }
    }

    private void prepare(Player p) {
        stage = "preparing";
        int expected = round;
        p.getScheduler().runDelayed(this, task -> {
            Location destination = new Location(p.getWorld(), 7.5, 160, 7.5);
            p.teleportAsync(destination).thenAccept(ok -> p.getScheduler().run(this, setup -> {
                synchronized (this) {
                    if (!require(ok && traveler == p && round == expected && stage.equals("preparing"), "定位失败")) return;
                    for (int x = 6; x <= 10; x++) {
                        for (int z = 6; z <= 10; z++) p.getWorld().getBlockAt(x, 159, z).setType(Material.STONE, false);
                    }
                    p.getWorld().getBlockAt(9, 160, 7).setType(Material.AIR, false);
                    p.getInventory().clear();
                    p.setFallDistance(0);
                    if (mode.equals("respawn")) p.setBedSpawnLocation(destination, true);
                    p.teleportAsync(destination).thenAccept(done -> p.getScheduler().runAtFixedRate(this, ready -> {
                        synchronized (this) {
                            if (!require(done && p == traveler && round == expected, "轮次意外变化")) {
                                ready.cancel();
                                return;
                            }
                            if (!chunkSent) return;
                            ready.cancel();
                            stage = "gear";
                            if (round == 1 || mode.equals("reconnect")) sendReady(p);
                            else sendControlMessage(p, "NEW:" + round);
                        }
                    }, null, 5L, 2L));
                }
            }, null));
        }, null, 5L);
    }

    @Override public synchronized boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p) || args.length != 2 || isFinished()) return false;
        if (p == observer) {
            if (require(args[0].equals("observer") && args[1].equals(String.valueOf(observations + 1))
                && p.getInventory().getHeldItemSlot() == 6, "旁观者顺序或槽位错误")) {
                sendControlMessage(p, "OBS:" + ++observations);
            }
            return true;
        }
        return apply(p, args[0], args[1]);
    }

    private synchronized boolean apply(Player p, String action, String number) {
        if (!require(p == traveler && number.equals(String.valueOf(round)) && action.equals(stage)
            && p.getInventory().getHeldItemSlot() == 2, "过期角色、步骤、槽位或轮次")) return true;
        switch (stage) {
            case "gear" -> {
                stage = "window";
                p.getInventory().setItem(0, new ItemStack(Material.DIAMOND, round));
                p.updateInventory();
            }
            case "window" -> {
                if (!require(gear(p), "背包尚未恢复")) return true;
                Inventory window = Bukkit.createInventory(null, 9);
                window.setItem(0, new ItemStack(Material.EMERALD, round + 10));
                p.openInventory(window);
                stage = "entity";
            }
            case "entity" -> {
                ItemStack slot = p.getOpenInventory().getTopInventory().getItem(0);
                if (!require(slot != null && slot.getType() == Material.EMERALD && slot.getAmount() == round + 10
                    && p.getListeningPluginChannels().contains(CHANNEL), "容器或频道状态失效")) return true;
                p.closeInventory();
                target = p.getWorld().spawn(new Location(p.getWorld(), 7.5, 160, 9.5), Cow.class, cow -> {
                    cow.setAI(false);
                    cow.setSilent(true);
                });
                stage = "publishing";
                int current = round;
                p.getScheduler().runDelayed(this, task -> publishTarget(p, current), null, 7L);
            }
            case "block" -> {
                if (!require(target == null && hits == checks + 1, "没有本轮实体交互")) return true;
                stage = "moving";
                p.getWorld().getBlockAt(9, 160, 7).setType(Material.STONE, false);
            }
            case "verify" -> {
                if (!require(gear(p) && p.getLocation().getX() >= 8.0
                    && p.getWorld().getBlockAt(9, 160, 7).getType() == Material.STONE, "服务端状态不符")) return true;
                checks++;
                stage = round == 3 || mode.equals("reconnect") ? "leave" : proxy ? "transfer" : "die";
                sendControlMessage(p, "VERIFIED:" + round);
                // 旧轮次提前发送下一世界的同文就绪，不能据此提前执行。
                if (round < 3) sendControlMessage(p, "NEW:" + (round + 1));
            }
            case "die" -> {
                stage = "dying";
                p.setHealth(0);
            }
            case "transfer" -> {
                stage = "leave";
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(bytes)) {
                    out.writeUTF("Connect");
                    out.writeUTF(second ? "first" : "second");
                } catch (IOException invalid) {
                    fail("无法编码切服请求", facts());
                    return true;
                }
                p.sendPluginMessage(this, "BungeeCord", bytes.toByteArray());
            }
            default -> fail("重复动作", facts());
        }
        return true;
    }

    private boolean gear(Player p) {
        ItemStack stack = p.getInventory().getItem(0);
        return stack != null && stack.getType() == Material.DIAMOND && stack.getAmount() == round;
    }

    private synchronized void publishTarget(Player p, int expected) {
        if (!require(p == traveler && round == expected && stage.equals("publishing") && target.isValid(), "目标不属于本轮")) return;
        int id = target.getEntityId();
        // 同一编号先送过期回执。若旧消息触发交互，服务端会在开放本轮目标之前拒绝操作。
        sendTarget(p, expected - 1, id);
        if (staleOnly && expected == 2) {
            // 只发过期的同编号目标。若客户端误接受，交互监听会先判定失败，绝不能得到 stale-only 标记。
            p.getScheduler().runDelayed(this, task -> {
                synchronized (this) {
                    if (!isFinished() && stage.equals("publishing") && p == traveler && target.isValid() && hits == checks) {
                        stage = "stale-only";
                        fail("本轮未下发有效目标", facts());
                    }
                }
            }, null, 40L);
            return;
        }
        p.getScheduler().runDelayed(this, task -> {
            synchronized (this) {
                if (!require(p == traveler && round == expected && stage.equals("publishing")
                    && target != null && target.isValid() && target.getEntityId() == id, "实体已失效")) return;
                stage = "touch";
                sendTarget(p, expected, id);
            }
        }, null, 5L);
    }

    private void sendTarget(Player p, int epoch, int id) {
        p.sendPluginMessage(this, CHANNEL, ByteBuffer.allocate(6).put((byte) 1).put((byte) epoch).putInt(id).array());
        sent++;
    }

    @EventHandler public synchronized void touch(PlayerInteractEntityEvent event) {
        if (event.getPlayer() != traveler) return;
        event.setCancelled(true);
        if (!require(stage.equals("touch") && event.getRightClicked() == target && target.isValid(), "旧实体或重复交互")) return;
        target.remove();
        target = null;
        hits++;
        stage = "block";
        sendControlMessage(traveler, "TOUCHED:" + round);
    }

    @EventHandler public synchronized void move(PlayerMoveEvent event) {
        if (event.getPlayer() != traveler || !stage.equals("moving") || event.getTo().getX() < 8.0) return;
        stage = "verify";
        arrivals++;
        sendControlMessage(traveler, "ARRIVED:" + round);
    }

    @EventHandler public synchronized void dead(PlayerDeathEvent event) {
        if (event.getEntity() != traveler || !require(stage.equals("dying"), "意外死亡")) return;
        deaths++;
        stage = "dead";
        Player p = traveler;
        int prior = round;
        p.getScheduler().runDelayed(this, task -> {
            if (isFinished() || !p.isOnline()) return;
            sendControlMessage(p, "DIED:" + prior);
            // 区域服的重生流程不保证触发相同的 Bukkit 回调。必须观察到原玩家重新存活。
            p.getScheduler().runAtFixedRate(this, check -> {
                synchronized (this) {
                    if (isFinished() || !p.isOnline() || traveler != p || prior != round || !stage.equals("dead")) {
                        check.cancel();
                        return;
                    }
                    if (!p.isDead() && p.getHealth() > 0) {
                        check.cancel();
                        round++;
                        prepare(p);
                    }
                }
            }, null, 2L, 2L);
        }, null, 4L);
    }

    @EventHandler public synchronized void quit(PlayerQuitEvent event) {
        if (isFinished()) return;
        if (event.getPlayer() == observer) {
            if (!require(observations == 3 && !observerLeft, "旁观者提前离场")) return;
            observerLeft = true;
        } else {
            if (!require(event.getPlayer() == traveler && stage.equals("leave"), "步骤未完成就离场")) return;
            traveler = null;
            chunkSent = false;
            stage = "absent";
            leaves++;
        }
        int required = proxy ? (second ? 1 : 2) : 3;
        int connections = mode.equals("respawn") ? 1 : required;
        if (checks == required && leaves == connections && (second || observerLeft)) {
            if (require(joins == connections && deaths == (mode.equals("respawn") ? 2 : 0)
                && hits == checks && arrivals == checks && sent == checks * 2, "次数或恢复状态不符")) {
                pass("按轮核验玩家、物品、容器、目标实体、方块和移动", facts());
            }
        }
    }

    private Map<String, String> facts() {
        return Map.of("stage", stage, "joins", "" + joins, "leaves", "" + leaves, "deaths", "" + deaths,
            "checks", "" + checks, "hits", "" + hits, "arrivals", "" + arrivals, "sent", "" + sent, "observer", "" + observations);
    }
}
