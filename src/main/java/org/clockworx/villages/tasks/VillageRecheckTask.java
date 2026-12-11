package org.clockworx.villages.tasks;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.scheduler.BukkitRunnable;
import org.clockworx.villages.VillagesPlugin;
import org.clockworx.villages.boundary.VillageBoundaryCalculator;
import org.clockworx.villages.managers.SignManager;
import org.clockworx.villages.managers.VillageManager;
import org.clockworx.villages.model.Village;
import org.clockworx.villages.model.VillageBoundary;
import org.clockworx.villages.naming.VillageNameGenerator;
import org.clockworx.villages.storage.StorageManager;
import org.clockworx.villages.util.LogCategory;
import org.clockworx.villages.util.PluginLogger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Periodic task that rechecks villages for bell merging and boundary recalculation.
 *
 * This task runs at the configured interval (default: 72000 ticks = 1 hour) and:
 * 1. Scans chunks the server already has loaded for bells
 * 2. Checks if bells should be merged into existing villages
 * 3. Recalculates boundaries for existing villages to catch POI changes
 *
 * Boundary recalculation used to call {@code World.getChunkAt}, which loads (and
 * generates) the chunk on the main thread before the {@code isLoaded} check can
 * run. Naming then calls {@code getHighestBlockYAt} / {@code getBlockAt} across
 * the boundary, which do the same. Those synchronous loads stalled Paper's
 * watchdog. The recheck now asks Paper to load that chunk set with
 * {@code getChunkAtAsync} and only inspects blocks once the futures complete.
 * The work done after the chunks are in memory is unchanged.
 *
 * @author Clockworx
 * @since 0.2.4
 */
public class VillageRecheckTask extends BukkitRunnable {

    /**
     * Blocks past the saved boundary (and the bell) that a recheck will read.
     * One POI query searches {@code EXPANSION + INITIAL} blocks, and a follow-up
     * hop can start one expansion-range further out. The extra chunk covers
     * {@code PoiManager} querying whole chunks rather than exact block radii.
     * Naming samples (coastal radius 50, biome radius 45) sit inside this margin.
     */
    private static final int INSPECTION_MARGIN_BLOCKS =
        (VillageBoundaryCalculator.EXPANSION_HORIZONTAL_RANGE + VillageBoundaryCalculator.INITIAL_HORIZONTAL_RADIUS)
            + VillageBoundaryCalculator.EXPANSION_HORIZONTAL_RANGE
            + 16;

    /** Refuse to schedule a preload rectangle larger than this on either axis. */
    private static final int MAX_PRELOAD_CHUNKS_PER_AXIS = 128;

    private final VillagesPlugin plugin;
    private final VillageManager villageManager;
    private final SignManager signManager;
    private final StorageManager storageManager;
    private final PluginLogger logger;
    private final VillageNameGenerator nameGenerator;

    /** True while a run still has chunk loads or inspections in flight. */
    private volatile boolean recheckRunning;

    /**
     * Creates a new VillageRecheckTask.
     *
     * @param plugin The plugin instance
     * @param villageManager The village manager
     * @param signManager The sign manager
     * @param storageManager The storage manager
     * @param nameGenerator The village name generator (may be null)
     */
    public VillageRecheckTask(VillagesPlugin plugin, VillageManager villageManager,
                              SignManager signManager, StorageManager storageManager,
                              VillageNameGenerator nameGenerator) {
        this.plugin = plugin;
        this.villageManager = villageManager;
        this.signManager = signManager;
        this.storageManager = storageManager;
        this.logger = plugin.getPluginLogger();
        this.nameGenerator = nameGenerator;
    }

    @Override
    public void run() {
        if (recheckRunning) {
            logger.debug(LogCategory.GENERAL, "Skipping village recheck; the previous run is still loading chunks");
            return;
        }
        recheckRunning = true;

        logger.debug(LogCategory.GENERAL, "Starting periodic village recheck");

        Totals totals = new Totals();
        List<Village> pending = new ArrayList<>();

        try {
            // Process all loaded worlds
            for (World world : plugin.getServer().getWorlds()) {
                logger.debug(LogCategory.GENERAL, "Rechecking villages in world: " + world.getName());

                // Already-resident chunks only. getLoadedChunks does not load anything,
                // and findBellsInChunk reads the POI index of a chunk the server has loaded.
                Chunk[] loadedChunks = world.getLoadedChunks();
                logger.debug(LogCategory.GENERAL, "Found " + loadedChunks.length + " loaded chunks in " + world.getName());

                for (Chunk chunk : loadedChunks) {
                    List<Block> bells = villageManager.findBellsInChunk(chunk);
                    totals.bellsFound += bells.size();

                    for (Block bellBlock : bells) {
                        java.util.UUID existingUuid = villageManager.getUuidFromPdc(bellBlock);

                        if (existingUuid == null) {
                            Village village = villageManager.getOrCreateVillage(bellBlock);
                            if (village != null) {
                                signManager.placeSignsAroundBell(bellBlock, village.getId(), village.getName());
                                totals.bellsMerged++;
                                logger.debug(LogCategory.GENERAL, "Processed new bell at " + bellBlock.getLocation() +
                                    " for village " + village.getId());
                            }
                        } else {
                            java.util.Optional<Village> village = villageManager.getVillage(existingUuid);
                            if (village.isPresent()) {
                                signManager.placeSignsAroundBell(bellBlock, village.get().getId(), village.get().getName());
                            }
                        }
                    }
                }

                List<Village> villages = storageManager.loadVillagesInWorld(world).join();
                for (Village village : villages) {
                    if (village.hasBoundary() && village.getBellLocation() != null && village.getWorld() != null) {
                        pending.add(village);
                    }
                }
            }
        } catch (RuntimeException ex) {
            recheckRunning = false;
            throw ex;
        }

        if (pending.isEmpty()) {
            logSummary(totals);
            recheckRunning = false;
            return;
        }

        AtomicInteger remaining = new AtomicInteger(pending.size());
        for (Village village : pending) {
            World villageWorld = village.getWorld();
            if (villageWorld == null) {
                complete(village, new IllegalStateException("World unloaded"), totals, remaining);
                continue;
            }
            try {
                loadChunksForInspection(villageWorld, village).whenComplete(
                    (ignored, error) -> complete(village, error, totals, remaining));
            } catch (Throwable error) {
                complete(village, error, totals, remaining);
            }
        }
    }

    /**
     * Loads every chunk the boundary recalculation and naming pass will read.
     * {@code gen} is true so a missing chunk is created off the main thread, matching
     * what {@code World.getChunkAt} and {@code getHighestBlockYAt} used to do.
     * The load runs off the server thread. Paper completes the future on the main
     * thread once the chunk is in memory, which is when inspection is safe.
     */
    private CompletableFuture<Void> loadChunksForInspection(World world, Village village) {
        VillageBoundary boundary = village.getBoundary();
        int minBlockX = village.getBellX();
        int maxBlockX = minBlockX;
        int minBlockZ = village.getBellZ();
        int maxBlockZ = minBlockZ;
        if (boundary != null) {
            minBlockX = Math.min(minBlockX, boundary.getMinX());
            maxBlockX = Math.max(maxBlockX, boundary.getMaxX());
            minBlockZ = Math.min(minBlockZ, boundary.getMinZ());
            maxBlockZ = Math.max(maxBlockZ, boundary.getMaxZ());
        }

        int minChunkX = chunkCoord(minBlockX, -INSPECTION_MARGIN_BLOCKS);
        int maxChunkX = chunkCoord(maxBlockX, INSPECTION_MARGIN_BLOCKS);
        int minChunkZ = chunkCoord(minBlockZ, -INSPECTION_MARGIN_BLOCKS);
        int maxChunkZ = chunkCoord(maxBlockZ, INSPECTION_MARGIN_BLOCKS);

        long width = (long) maxChunkX - minChunkX + 1;
        long height = (long) maxChunkZ - minChunkZ + 1;
        if (width > MAX_PRELOAD_CHUNKS_PER_AXIS || height > MAX_PRELOAD_CHUNKS_PER_AXIS) {
            logger.warning(LogCategory.GENERAL, "Village " + village.getId()
                + " boundary covers " + width + "x" + height
                + " chunks; preloading the bell neighborhood only");
            int bellChunkX = chunkCoord(village.getBellX(), 0);
            int bellChunkZ = chunkCoord(village.getBellZ(), 0);
            int chunkMargin = (INSPECTION_MARGIN_BLOCKS >> 4) + 1;
            minChunkX = bellChunkX - chunkMargin;
            maxChunkX = bellChunkX + chunkMargin;
            minChunkZ = bellChunkZ - chunkMargin;
            maxChunkZ = bellChunkZ + chunkMargin;
        }

        List<CompletableFuture<?>> loads = new ArrayList<>();
        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                loads.add(world.getChunkAtAsync(cx, cz, true));
            }
        }
        logger.debug(LogCategory.GENERAL, "Loading " + loads.size()
            + " chunks asynchronously for village " + village.getId());
        return CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new));
    }

    /**
     * Runs the same boundary recalculation and auto-naming the synchronous recheck ran,
     * on the main thread, after the chunk futures have completed.
     */
    private void complete(Village village, Throwable error, Totals totals, AtomicInteger remaining) {
        Runnable work = () -> {
            try {
                if (!plugin.isEnabled() || isCancelled()) {
                    return;
                }
                if (error != null) {
                    logger.warning(LogCategory.GENERAL,
                        "Skipping boundary recheck for village " + village.getId()
                            + "; chunk load failed: " + error.getMessage(),
                        error);
                    return;
                }
                inspectVillage(village, totals);
            } catch (Exception ex) {
                logger.warning(LogCategory.GENERAL,
                    "Boundary recheck failed for village " + village.getId() + ": " + ex.getMessage(),
                    ex);
            } finally {
                if (remaining.decrementAndGet() == 0) {
                    if (plugin.isEnabled() && !isCancelled()) {
                        logSummary(totals);
                    }
                    recheckRunning = false;
                }
            }
        };

        if (!plugin.isEnabled() || isCancelled()) {
            if (remaining.decrementAndGet() == 0) {
                recheckRunning = false;
            }
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            work.run();
            return;
        }
        try {
            plugin.getServer().getScheduler().runTask(plugin, work);
        } catch (Exception ex) {
            if (remaining.decrementAndGet() == 0) {
                recheckRunning = false;
            }
        }
    }

    private void inspectVillage(Village village, Totals totals) {
        World villageWorld = village.getWorld();
        if (villageWorld == null || village.getBellLocation() == null) {
            return;
        }

        int bellChunkX = chunkCoord(village.getBellX(), 0);
        int bellChunkZ = chunkCoord(village.getBellZ(), 0);
        // The async load completed on a chunk that can be unloaded again before this
        // tick if the callback was delayed. Never fall back to getChunkAt.
        if (!villageWorld.isChunkLoaded(bellChunkX, bellChunkZ)) {
            logger.debug(LogCategory.GENERAL, "Bell chunk unloaded before recheck for village " + village.getId());
            return;
        }

        logger.debug(LogCategory.GENERAL, "Recalculating boundary for village " + village.getId());
        villageManager.recalculateBoundary(village);
        totals.villagesRecalculated++;

        boolean needsGeneratedName = !village.hasName();
        if (village.hasName() && village.getName() != null) {
            needsGeneratedName = village.getId().toString().equals(village.getName());
        }

        if (nameGenerator != null && needsGeneratedName) {
            String generatedName = nameGenerator.generateName(village, true);
            if (generatedName != null) {
                villageManager.setVillageName(village, generatedName);
                totals.villagesNamed++;
                logger.debug(LogCategory.GENERAL, "Auto-named village " + village.getId() + " to: " + generatedName);
            }
        }
    }

    private void logSummary(Totals totals) {
        logger.info(LogCategory.GENERAL, "Village recheck completed: " + totals.bellsFound + " bells found, " +
            totals.bellsMerged + " processed, " + totals.villagesRecalculated + " boundaries recalculated, " +
            totals.villagesNamed + " villages named");
    }

    /** Floor-divide a block coordinate plus a delta into a chunk coordinate. */
    private static int chunkCoord(int block, int delta) {
        return (int) Math.floorDiv((long) block + delta, 16L);
    }

    private static final class Totals {
        private int bellsFound;
        private int bellsMerged;
        private int villagesRecalculated;
        private int villagesNamed;
    }
}
