package org.clockworx.villages.listeners;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.clockworx.villages.VillagesPlugin;
import org.clockworx.villages.api.VillagesAPI;
import org.clockworx.villages.managers.VillageManager;
import org.clockworx.villages.model.Village;
import org.clockworx.villages.naming.VillageNameResolver;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shows the resolved village name when a player looks at a village bell.
 *
 * <p>Vanilla bells have no hover text. This listener ray-traces a short
 * distance on a slow repeating task and writes the name to the action bar.
 * Lookups use the in-memory village list so the hover path never waits on
 * storage.
 */
public final class BellHoverListener implements Listener {

    /** How far a player can look and still see the bell name, in blocks. */
    private static final int LOOK_RANGE = 6;

    private final VillagesPlugin plugin;
    private final VillageManager villageManager;
    private final Map<UUID, String> lastShown = new ConcurrentHashMap<>();
    private int taskId = -1;

    /**
     * Creates the listener.
     *
     * @param plugin Villages plugin instance
     * @param villageManager village lookup used only to read the bell UUID key
     */
    public BellHoverListener(VillagesPlugin plugin, VillageManager villageManager) {
        this.plugin = plugin;
        this.villageManager = villageManager;
    }

    /**
     * Starts the look-at task. Safe to call once during enable.
     */
    public void start() {
        stop();
        taskId = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 10L, 5L).getTaskId();
    }

    /**
     * Stops the look-at task.
     */
    public void stop() {
        if (taskId != -1) {
            plugin.getServer().getScheduler().cancelTask(taskId);
            taskId = -1;
        }
        lastShown.clear();
    }

    /**
     * Clears remembered hover text when a player leaves.
     *
     * @param event quit event
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        lastShown.remove(event.getPlayer().getUniqueId());
    }

    /**
     * Checks each online player's target block and shows the village name
     * while they look at a bell.
     */
    private void tick() {
        VillageNameResolver resolver = plugin.getVillageNameResolver();
        if (resolver == null || !resolver.isBellHoverEnabled()) {
            return;
        }
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            showIfLookingAtBell(player, resolver);
        }
    }

    /**
     * Sends the resolved village name when {@code player} is looking at a bell.
     *
     * @param player online player
     * @param resolver name resolver
     */
    private void showIfLookingAtBell(Player player, VillageNameResolver resolver) {
        Block target = player.getTargetBlockExact(LOOK_RANGE);
        if (target == null || target.getType() != Material.BELL) {
            lastShown.remove(player.getUniqueId());
            return;
        }
        Village village = findVillageForBell(target);
        if (village == null) {
            lastShown.remove(player.getUniqueId());
            return;
        }
        String name = resolver.resolveDisplayName(village);
        lastShown.put(player.getUniqueId(), name);
        player.sendActionBar(Component.text(name, NamedTextColor.GOLD));
    }

    /**
     * Finds the village for a bell from the API cache, then falls back to the
     * bell PDC UUID if the cache has not loaded yet. The PDC read is local;
     * storage is not queried.
     *
     * @param bellBlock bell the player is looking at
     * @return matching village, or {@code null}
     */
    private Village findVillageForBell(Block bellBlock) {
        VillagesAPI api = plugin.getVillagesAPI();
        if (api instanceof org.clockworx.villages.api.VillagesApiService service) {
            Village cached = service.findVillageByBell(
                    bellBlock.getWorld().getName(),
                    bellBlock.getX(),
                    bellBlock.getY(),
                    bellBlock.getZ());
            if (cached != null) {
                return cached;
            }
        }
        UUID uuid = villageManager.getUuidFromPdc(bellBlock);
        if (uuid == null || !(api instanceof org.clockworx.villages.api.VillagesApiService service)) {
            return null;
        }
        return service.findVillageById(uuid);
    }
}
