package probe;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import top.wcpe.mc.testkit.harness.McTestkitHarnessPlugin;

/** 每一步先观察上一步的服务端状态，再由玩家所属区域执行下一次变更。 */
public final class InventoryProbe extends McTestkitHarnessPlugin {
    private final Map<String, Integer> amounts = Map.of("BagOne", 7, "BagTwo", 11);
    private final Map<String, UUID> owners = new HashMap<>();
    private final Map<UUID, Integer> progress = new HashMap<>();
    private final String[] operations = {"give", "move", "cursor", "remove", "done"};

    @Override protected void onHarnessEnabled() {
        runLater(2400L, () -> { if (!isFinished()) fail("未观察到两名玩家的背包与离场"); });
    }

    @EventHandler public synchronized void join(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (!amounts.containsKey(player.getName()) || owners.putIfAbsent(player.getName(), player.getUniqueId()) != null) {
            fail("背包验证身份不符");
            return;
        }
        progress.put(player.getUniqueId(), 0);
        player.getInventory().clear();
        player.setItemOnCursor(null);
        player.updateInventory();
        sendReady(player);
    }

    private int amount(ItemStack item) {
        if (item == null || item.getType().isAir()) return 0;
        return item.getType() == Material.DIAMOND ? item.getAmount() : -1;
    }

    @Override public synchronized boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player player) || !cmd.getName().equals("kitbag") || isFinished()) return false;
        UUID id = player.getUniqueId();
        int step = progress.getOrDefault(id, -1);
        if (!id.equals(owners.get(player.getName())) || step < 0 || step >= operations.length ||
                args.length != 1 || !operations[step].equals(args[0])) {
            fail("收到过期的玩家身份或操作");
            return true;
        }
        var inv = player.getInventory();
        int n = amounts.get(player.getName());
        int first = step == 1 ? n : step == 2 || step == 3 ? n - 2 : 0;
        if (amount(inv.getItem(0)) != first || amount(inv.getItem(1)) != (step == 2 ? 2 : 0) ||
                amount(player.getItemOnCursor()) != (step == 3 ? 2 : 0) || step > 0 && inv.getHeldItemSlot() != 3) {
            fail("服务端背包状态不符", Map.of("step", operations[step]));
            return true;
        }
        progress.put(id, step + 1);
        switch (step) {
            case 0 -> {
                inv.setHeldItemSlot(3);
                inv.setItem(0, new ItemStack(Material.DIAMOND, n));
            }
            case 1 -> {
                inv.setItem(0, new ItemStack(Material.DIAMOND, n - 2));
                inv.setItem(1, new ItemStack(Material.DIAMOND, 2));
            }
            case 2 -> {
                inv.clear(1);
                player.setItemOnCursor(new ItemStack(Material.DIAMOND, 2));
                player.updateInventory();
            }
            case 3 -> {
                inv.clear(0);
                player.setItemOnCursor(null);
                player.updateInventory();
            }
            case 4 -> sendControlMessage(player, "INVENTORY_VERIFIED");
        }
        return true;
    }

    @EventHandler public synchronized void quit(PlayerQuitEvent event) {
        if (isFinished()) return;
        Integer step = progress.remove(event.getPlayer().getUniqueId());
        if (step == null || step != operations.length) fail("背包验证未完成时离场");
        else if (owners.size() == 2 && progress.isEmpty()) {
            pass("两名玩家的物品移动、光标及清空均已核验", Map.of("players", "2", "amounts", "7,11", "selected", "3", "cursor", "0,2,0"));
        }
    }
}
