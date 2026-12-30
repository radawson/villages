package org.clockworx.villages.api;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
 *
 * <p>Each refresh is tagged with a generation number. Only the newest completed
 * load may replace the cache, and a stopped service ignores late completions.
 */
public class VillagesApiService implements VillagesAPI {

    /** How often the cache is reloaded from storage, in ticks (30 seconds). */
    private static final long REFRESH_INTERVAL_TICKS = 20L * 30L;

    private final VillagesPlugin plugin;
    private final AtomicReference<List<Village>> cache = new AtomicReference<>(List.of());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cacheReady = new AtomicBoolean(false);
    private final AtomicLong refreshGeneration = new AtomicLong();
    private BukkitTask refreshTask;
    private Runnable firstLoadCallback;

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
     *
     * @param onFirstLoad called on the storage callback thread after the first
     *                    load attempt finishes, successful or not
     */
    public void start(Runnable onFirstLoad) {
        this.firstLoadCallback = onFirstLoad;
        running.set(true);
        cacheReady.set(false);
        refresh();
        refreshTask = plugin.getServer().getScheduler().runTaskTimerAsynchronously(
                plugin, this::refresh, REFRESH_INTERVAL_TICKS, REFRESH_INTERVAL_TICKS);
    }

    /**
     * Stops the refresh task and clears the cache.
     *
     * <p>The generation counter is advanced so an in-flight load cannot restore
     * village data after disable.
     */
    public void stop() {
        running.set(false);
        cacheReady.set(false);
        refreshGeneration.incrementAndGet();
        firstLoadCallback = null;
        if (refreshTask != null) {
            refreshTask.cancel();
            refreshTask = null;
        }
        cache.set(List.of());
    }

    /**
     * @return {@code true} after the first cache load attempt has finished
     */
    public boolean isCacheReady() {
        return cacheReady.get();
    }

    /**
     * Reloads every village from storage into the lookup cache.
     */
    public void refresh() {
        if (!running.get() || plugin.getStorageManager() == null || !plugin.getStorageManager().isAvailable()) {
            if (plugin.getVillageNameResolver() != null) {
                plugin.getVillageNameResolver().markIndexReady();
            }
            notifyFirstLoad();
            return;
        }
        final long generation = refreshGeneration.incrementAndGet();
        final long indexGeneration = plugin.getVillageNameResolver() == null
                ? 0L
                : plugin.getVillageNameResolver().beginIndexLoad();
        final long mutationSeq = plugin.getVillageNameResolver() == null
                ? 0L
                : plugin.getVillageNameResolver().mutationSeq();
        try {
            plugin.getStorageManager().loadAllVillages().thenAccept(villages -> {
                if (!running.get() || generation != refreshGeneration.get()) {
                    return;
                }
                List<Village> snapshots = new ArrayList<>();
                if (villages != null) {
                    for (Village village : villages) {
                        if (village != null) {
                            snapshots.add(village.snapshot());
                        }
                    }
                }
                snapshots.sort(Comparator
                        .comparing((Village village) -> village.getId() == null ? "" : village.getId().toString()));
                cache.set(List.copyOf(snapshots));
                cacheReady.set(true);
                if (plugin.getVillageNameResolver() != null) {
                    plugin.getVillageNameResolver().updateVillageIndex(snapshots, indexGeneration, mutationSeq);
                }
                if (plugin.getPluginLogger() != null) {
                    plugin.getPluginLogger().debug(LogCategory.GENERAL,
                            "VillagesAPI cache refreshed with " + snapshots.size() + " villages");
                }
                notifyFirstLoad();
            }).exceptionally(error -> {
                if (plugin.getPluginLogger() != null) {
                    plugin.getPluginLogger().warning("Failed to refresh VillagesAPI cache: " + error.getMessage());
                }
                if (plugin.getVillageNameResolver() != null) {
                    plugin.getVillageNameResolver().markIndexReady();
                }
                notifyFirstLoad();
                return null;
            });
        } catch (RuntimeException error) {
            if (plugin.getPluginLogger() != null) {
                plugin.getPluginLogger().warning("Failed to start VillagesAPI cache refresh: " + error.getMessage());
            }
            if (plugin.getVillageNameResolver() != null) {
                plugin.getVillageNameResolver().markIndexReady();
            }
            notifyFirstLoad();
        }
    }

    /**
     * Runs the first-load callback once, then clears it.
     */
    private void notifyFirstLoad() {
        Runnable callback = firstLoadCallback;
        if (callback == null) {
            return;
        }
        firstLoadCallback = null;
        try {
            callback.run();
        } catch (RuntimeException error) {
            if (plugin.getPluginLogger() != null) {
                plugin.getPluginLogger().warning("VillagesAPI first-load callback failed: " + error.getMessage());
            }
        }
    }

    @Override
    public String getVillageNameAt(String worldName, int x, int y, int z) {
        return getVillageNameAt(worldName, x, y, z, false);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The returned record always includes the village UUID. The name is
     * omitted when {@link Village#needsGeneratedName()} is true.
     */
    @Override
    public VillagePresence getVillageAt(String worldName, int x, int y, int z) {
        Village village = findVillage(worldName, x, y, z, true);
        if (village == null || village.getId() == null) {
            return null;
        }
        String name = plugin.resolveVillageName(village);
        return new VillagePresence(village.getId(), name);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Named villages always win over unnamed ones when boundaries overlap.
     * Among named matches, the smallest boundary wins so a nested village is
     * preferred over a larger overlapping one. UUID order breaks remaining ties
     * so the same block keeps the same result after a refresh.
     *
     * <p>A stored name equal to the village UUID is treated as unnamed, matching
     * {@link Village#needsGeneratedName()}.
     */
    @Override
    public String getVillageNameAt(String worldName, int x, int y, int z, boolean includeUnnamed) {
        Village village = findVillage(worldName, x, y, z, includeUnnamed);
        if (village == null) {
            return null;
        }
        String resolved = plugin.resolveVillageName(village);
        if (resolved != null && !resolved.isBlank()) {
            return resolved;
        }
        if (includeUnnamed && village.getId() != null) {
            return village.getId().toString();
        }
        return null;
    }

    /**
     * Finds a cached village by bell coordinates. Used by bell hover so the
     * look-at path never waits on storage.
     *
     * @param worldName world name
     * @param x bell X
     * @param y bell Y
     * @param z bell Z
     * @return matching village snapshot, or {@code null}
     */
    public Village findVillageByBell(String worldName, int x, int y, int z) {
        if (worldName == null) {
            return null;
        }
        for (Village village : cache.get()) {
            if (village != null
                    && worldName.equals(village.getWorldName())
                    && village.getBellX() == x
                    && village.getBellY() == y
                    && village.getBellZ() == z) {
                return village;
            }
        }
        return null;
    }

    /**
     * Finds a cached village by UUID.
     *
     * @param id village UUID
     * @return matching village snapshot, or {@code null}
     */
    public Village findVillageById(UUID id) {
        if (id == null) {
            return null;
        }
        for (Village village : cache.get()) {
            if (village != null && id.equals(village.getId())) {
                return village;
            }
        }
        return null;
    }

    /**
     * Finds the village containing a block.
     *
     * <p>Named villages win over unnamed ones. Among matches of the same kind,
     * the smaller boundary wins, then the lower UUID.
     *
     * @param worldName world name
     * @param x block X
     * @param y block Y
     * @param z block Z
     * @param includeUnnamed whether unnamed villages may match
     * @return matching village, or {@code null}
     */
    private Village findVillage(String worldName, int x, int y, int z, boolean includeUnnamed) {
        if (worldName == null || worldName.isBlank()) {
            return null;
        }
        Village bestNamed = null;
        Village bestUnnamed = null;
        for (Village village : cache.get()) {
            if (village == null || !worldName.equals(village.getWorldName())) {
                continue;
            }
            VillageBoundary boundary = village.getBoundary();
            if (boundary == null || !boundary.contains(x, y, z)) {
                continue;
            }
            if (plugin.resolveVillageName(village) != null) {
                if (bestNamed == null || isBetterMatch(village, bestNamed)) {
                    bestNamed = village;
                }
            } else if (includeUnnamed && (bestUnnamed == null || isBetterMatch(village, bestUnnamed))) {
                bestUnnamed = village;
            }
        }
        return bestNamed != null ? bestNamed : bestUnnamed;
    }

    /**
     * Prefers the smaller boundary, then the lower UUID, so overlaps stay stable.
     *
     * @param candidate village under consideration
     * @param current current best match
     * @return {@code true} when {@code candidate} should replace {@code current}
     */
    private static boolean isBetterMatch(Village candidate, Village current) {
        long candidateVolume = candidate.getBoundary() == null ? Long.MAX_VALUE : candidate.getBoundary().getVolume();
        long currentVolume = current.getBoundary() == null ? Long.MAX_VALUE : current.getBoundary().getVolume();
        if (candidateVolume != currentVolume) {
            return candidateVolume < currentVolume;
        }
        String candidateId = candidate.getId() == null ? "" : candidate.getId().toString();
        String currentId = current.getId() == null ? "" : current.getId().toString();
        return candidateId.compareTo(currentId) < 0;
    }
}
