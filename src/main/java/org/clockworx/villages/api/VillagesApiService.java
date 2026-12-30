package org.clockworx.villages.api;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.bukkit.scheduler.BukkitTask;
import org.clockworx.villages.VillagesPlugin;
import org.clockworx.villages.model.Village;
import org.clockworx.villages.model.VillageBoundary;
import org.clockworx.villages.util.LogCategory;

/**
 * In-memory {@link VillagesAPI} backed by a periodically refreshed village cache.
 *
 * <p>Lookups scan the cache on the calling thread. Storage reads run on the
 * Villages storage executor so HyperConomy's shop-check loop never waits on
 * MySQL, SQLite, or YAML.
 */
public class VillagesApiService implements VillagesAPI {

    /** How often the cache is reloaded from storage, in ticks (30 seconds). */
    private static final long REFRESH_INTERVAL_TICKS = 20L * 30L;

    private final VillagesPlugin plugin;
    private final AtomicReference<List<Village>> cache = new AtomicReference<>(List.of());
    private BukkitTask refreshTask;

    /**
     * Creates a service bound to the running Villages plugin.
     *
     * @param plugin Villages plugin instance
     */
    public VillagesApiService(VillagesPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Loads the cache once and starts the refresh task.
     */
    public void start() {
        refresh();
        refreshTask = plugin.getServer().getScheduler().runTaskTimerAsynchronously(
                plugin, this::refresh, REFRESH_INTERVAL_TICKS, REFRESH_INTERVAL_TICKS);
    }

    /**
     * Stops the refresh task and clears the cache.
     */
    public void stop() {
        if (refreshTask != null) {
            refreshTask.cancel();
            refreshTask = null;
        }
        cache.set(List.of());
    }

    /**
     * Reloads every village from storage into the lookup cache.
     */
    public void refresh() {
        if (plugin.getStorageManager() == null || !plugin.getStorageManager().isAvailable()) {
            return;
        }
        plugin.getStorageManager().loadAllVillages().thenAccept(villages -> {
            List<Village> snapshots = new ArrayList<>();
            if (villages != null) {
                for (Village village : villages) {
                    if (village != null) {
                        snapshots.add(village.snapshot());
                    }
                }
            }
            cache.set(List.copyOf(snapshots));
            if (plugin.getPluginLogger() != null) {
                plugin.getPluginLogger().debug(LogCategory.GENERAL,
                        "VillagesAPI cache refreshed with " + snapshots.size() + " villages");
            }
        }).exceptionally(error -> {
            if (plugin.getPluginLogger() != null) {
                plugin.getPluginLogger().warning("Failed to refresh VillagesAPI cache: " + error.getMessage());
            }
            return null;
        });
    }

    @Override
    public String getVillageNameAt(String worldName, int x, int y, int z) {
        return getVillageNameAt(worldName, x, y, z, false);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Named villages always win over unnamed ones when boundaries overlap,
     * so a generated UUID does not hide a player-assigned name.
     */
    @Override
    public String getVillageNameAt(String worldName, int x, int y, int z, boolean includeUnnamed) {
        if (worldName == null || worldName.isBlank()) {
            return null;
        }
        String unnamedMatch = null;
        for (Village village : cache.get()) {
            if (village == null || !worldName.equals(village.getWorldName())) {
                continue;
            }
            VillageBoundary boundary = village.getBoundary();
            if (boundary == null || !boundary.contains(x, y, z)) {
                continue;
            }
            if (village.hasName()) {
                return village.getName();
            }
            if (includeUnnamed && unnamedMatch == null && village.getId() != null) {
                unnamedMatch = village.getId().toString();
            }
        }
        return unnamedMatch;
    }
}
