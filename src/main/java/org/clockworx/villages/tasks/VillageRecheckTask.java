package org.clockworx.villages.tasks;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.scheduler.BukkitRunnable;
import org.clockworx.villages.VillagesPlugin;
import org.clockworx.villages.boundary.VillageBoundaryCalculator;
import org.clockworx.villages.boundary.VillageBoundaryCalculator.LoadedBoundaryScan;
import org.clockworx.villages.managers.SignManager;
import org.clockworx.villages.managers.VillageManager;
import org.clockworx.villages.model.Village;
import org.clockworx.villages.model.VillageBoundary;
import org.clockworx.villages.naming.VillageNameGenerator;
import org.clockworx.villages.storage.StorageManager;
import org.clockworx.villages.util.LogCategory;
import org.clockworx.villages.util.PluginLogger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Periodic task that rechecks villages for bell merging and boundary recalculation.
 *
 * <p>The bell scan only reads chunks {@link World#getLoadedChunks()} already returned.
 * Boundary recalculation and naming used to call {@code World.getChunkAt} and then
 * {@code PoiManager.getInRange} / {@code getHighestBlockYAt}, which load chunks on the
 * main thread. This task loads those columns with {@code getChunkAtAsync} through a
 * bounded queue, keeps them loaded with a plugin chunk ticket until the inspection
 * that needs them has finished, and grows the loaded set as the POI flood fill
 * reaches new columns. A village whose connected area exceeds the chunk cap is
 * skipped instead of falling back to a synchronous load, and an incomplete scan
 * is never saved. Each village is reloaded from storage on the main thread
 * immediately before it is scanned. The boundary write is finished before naming
 * reloads the village, so the save is not a snapshot taken before the chunks
 * were loaded and the name pass sees the boundary just written.</p>
 *
 * @author Clockworx
 * @since 0.2.4
 */
public class VillageRecheckTask extends BukkitRunnable {

    /** Outstanding getChunkAtAsync calls across every village in this run. */
    private static final int MAX_IN_FLIGHT = 32;

    /** Stop expanding one village rather than load an unbounded region. */
    private static final int MAX_CHUNKS_PER_VILLAGE = 2048;

    /** Matches {@code TerrainFeatureDetector}'s coastal sample radius. Biome samples are smaller. */
    private static final int NAMING_RADIUS_BLOCKS = 50;

    private static final long LOAD_TIMEOUT_SECONDS = 60;

    private final VillagesPlugin plugin;
    private final VillageManager villageManager;
    private final SignManager signManager;
    private final StorageManager storageManager;
    private final PluginLogger logger;
    private final VillageNameGenerator nameGenerator;

    /** True while a run still has chunk loads or inspections in flight. */
    private volatile boolean recheckRunning;

    private final ArrayDeque<ChunkRequest> loadQueue = new ArrayDeque<>();
    private final Map<String, Map<Long, Integer>> ticketCounts = new HashMap<>();
    private int inFlight;
    private int jobsLeft;
    private Totals totals = new Totals();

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
        totals = new Totals();
        logger.debug(LogCategory.GENERAL, "Starting periodic village recheck");

        List<VillageJob> jobs = new ArrayList<>();
        try {
            for (World world : plugin.getServer().getWorlds()) {
                logger.debug(LogCategory.GENERAL, "Rechecking villages in world: " + world.getName());
                Chunk[] loadedChunks = world.getLoadedChunks();
                logger.debug(LogCategory.GENERAL, "Found " + loadedChunks.length + " loaded chunks in " + world.getName());

                for (Chunk chunk : loadedChunks) {
                    List<Block> bells = villageManager.findBellsInChunk(chunk);
                    totals.bellsFound += bells.size();
                    for (Block bellBlock : bells) {
                        UUID existingUuid = villageManager.getUuidFromPdc(bellBlock);
                        if (existingUuid == null) {
                            Village village = villageManager.getOrCreateVillage(bellBlock);
                            if (village != null) {
                                signManager.placeSignsAroundBell(bellBlock, village.getId(), village.getName());
                                totals.bellsMerged++;
                                logger.debug(LogCategory.GENERAL, "Processed new bell at " + bellBlock.getLocation()
                                    + " for village " + village.getId());
                            }
                        } else {
                            Optional<Village> village = villageManager.getVillage(existingUuid);
                            if (village.isPresent()) {
                                signManager.placeSignsAroundBell(bellBlock, village.get().getId(), village.get().getName());
                            }
                        }
                    }
                }

                for (Village village : storageManager.loadVillagesInWorld(world).join()) {
                    if (village.hasBoundary() && village.getBellLocation() != null && village.getWorld() != null) {
                        jobs.add(new VillageJob(village.getId(), world.getName(), village.getBellX(), village.getBellZ()));
                    }
                }
            }
        } catch (RuntimeException ex) {
            recheckRunning = false;
            throw ex;
        }

        if (jobs.isEmpty()) {
            logSummary();
            recheckRunning = false;
            return;
        }

        jobsLeft = jobs.size();
        for (VillageJob job : jobs) {
            try {
                job.start();
            } catch (RuntimeException ex) {
                logger.warning(LogCategory.GENERAL, "Village recheck failed to start for " + job.id
                    + ": " + ex.getMessage(), ex);
                job.abort();
            }
        }
    }

    private boolean runnable() {
        return plugin.isEnabled() && !isCancelled();
    }

    private void onMain(Runnable action) {
        if (!runnable()) {
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            action.run();
            return;
        }
        try {
            plugin.getServer().getScheduler().runTask(plugin, action);
        } catch (Exception ignored) {
            // Plugin disabled between the check and the schedule.
        }
    }

    private void pump() {
        if (!Bukkit.isPrimaryThread()) {
            onMain(this::pump);
            return;
        }
        while (inFlight < MAX_IN_FLIGHT && !loadQueue.isEmpty()) {
            ChunkRequest req = loadQueue.poll();
            if (req.job.settled || !runnable()) {
                req.job.chunkFinished(false);
                continue;
            }
            World world = Bukkit.getWorld(req.worldName);
            if (world == null) {
                req.job.chunkFinished(false);
                continue;
            }
            if (world.isChunkLoaded(req.x, req.z)) {
                boolean held = false;
                try {
                    held = retain(world, req);
                } catch (RuntimeException ex) {
                    held = false;
                }
                req.job.chunkFinished(held);
                continue;
            }
            inFlight++;
            try {
                world.getChunkAtAsync(req.x, req.z, true)
                    .orTimeout(LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .whenComplete((chunk, error) -> finishAsyncLoad(req, chunk, error));
            } catch (RuntimeException ex) {
                inFlight--;
                req.job.chunkFinished(false);
            }
        }
    }

    private void finishAsyncLoad(ChunkRequest req, Chunk chunk, Throwable error) {
        Runnable work = () -> {
            inFlight = Math.max(0, inFlight - 1);
            try {
                boolean ok = false;
                try {
                    World world = Bukkit.getWorld(req.worldName);
                    boolean loaded = error == null && chunk != null && world != null
                        && world.isChunkLoaded(req.x, req.z);
                    // Ticket only while the column is already resident. addPluginChunkTicket
                    // calls getChunkAt when the ticket is new, which would block if it had unloaded.
                    ok = loaded && runnable() && !req.job.settled && retain(world, req);
                } catch (RuntimeException ex) {
                    ok = false;
                }
                req.job.chunkFinished(ok);
            } finally {
                pump();
            }
        };
        if (Bukkit.isPrimaryThread()) {
            work.run();
            return;
        }
        // Chunk callbacks and orTimeout can complete off the server thread.
        // Job state and tickets are only touched on the main thread.
        try {
            plugin.getServer().getScheduler().runTask(plugin, work);
        } catch (RuntimeException ex) {
            inFlight = Math.max(0, inFlight - 1);
        }
    }

    /**
     * @return false when the column is not loaded, so the caller must not treat it as held
     */
    private boolean retain(World world, ChunkRequest req) {
        if (!world.isChunkLoaded(req.x, req.z)) {
            return false;
        }
        long key = VillageBoundaryCalculator.packChunkKey(req.x, req.z);
        if (!req.job.held.add(key)) {
            return true;
        }
        if (req.job.held.size() > MAX_CHUNKS_PER_VILLAGE) {
            req.job.held.remove(key);
            return false;
        }
        Map<Long, Integer> counts = ticketCounts.computeIfAbsent(req.worldName, ignored -> new HashMap<>());
        int count = counts.getOrDefault(key, 0);
        if (count == 0) {
            try {
                world.addPluginChunkTicket(req.x, req.z, plugin);
            } catch (RuntimeException ex) {
                req.job.held.remove(key);
                return false;
            }
        }
        counts.put(key, count + 1);
        return true;
    }

    private void release(VillageJob job) {
        World world = Bukkit.getWorld(job.worldName);
        Map<Long, Integer> counts = ticketCounts.get(job.worldName);
        for (long key : job.held) {
            if (counts == null) {
                break;
            }
            int count = counts.getOrDefault(key, 0) - 1;
            if (count <= 0) {
                counts.remove(key);
                if (world != null && plugin.isEnabled()) {
                    world.removePluginChunkTicket(
                        VillageBoundaryCalculator.unpackChunkX(key),
                        VillageBoundaryCalculator.unpackChunkZ(key),
                        plugin);
                }
            } else {
                counts.put(key, count);
            }
        }
        job.held.clear();
        if (counts != null && counts.isEmpty()) {
            ticketCounts.remove(job.worldName);
        }
    }

    /**
     * Queues columns this job does not already hold.
     *
     * @return false when the village would exceed {@link #MAX_CHUNKS_PER_VILLAGE}
     */
    private boolean requestChunks(World world, Set<Long> keys, VillageJob job) {
        List<Long> fresh = new ArrayList<>();
        for (long key : keys) {
            if (!job.held.contains(key)) {
                fresh.add(key);
            }
        }
        if (job.held.size() + fresh.size() > MAX_CHUNKS_PER_VILLAGE) {
            return false;
        }
        for (long key : fresh) {
            job.outstanding++;
            loadQueue.add(new ChunkRequest(
                world.getName(),
                VillageBoundaryCalculator.unpackChunkX(key),
                VillageBoundaryCalculator.unpackChunkZ(key),
                job));
        }
        if (!fresh.isEmpty()) {
            pump();
        }
        return true;
    }

    private void jobFinished() {
        jobsLeft--;
        if (jobsLeft <= 0) {
            logSummary();
            recheckRunning = false;
            jobsLeft = 0;
        }
    }

    private void logSummary() {
        logger.info(LogCategory.GENERAL, "Village recheck completed: " + totals.bellsFound + " bells found, " +
            totals.bellsMerged + " processed, " + totals.villagesRecalculated + " boundaries recalculated, " +
            totals.villagesNamed + " villages named");
    }

    private Village loadFresh(UUID id) {
        try {
            return storageManager.loadVillage(id).join().orElse(null);
        } catch (Exception ex) {
            logger.warning(LogCategory.GENERAL, "Could not reload village " + id + " for recheck: " + ex.getMessage(), ex);
            return null;
        }
    }

    private static Set<Long> namingChunks(Village village) {
        Set<Long> keys = new HashSet<>();
        int minX = chunkIndex(village.getBellX(), -NAMING_RADIUS_BLOCKS);
        int maxX = chunkIndex(village.getBellX(), NAMING_RADIUS_BLOCKS);
        int minZ = chunkIndex(village.getBellZ(), -NAMING_RADIUS_BLOCKS);
        int maxZ = chunkIndex(village.getBellZ(), NAMING_RADIUS_BLOCKS);
        for (int cx = minX; cx <= maxX; cx++) {
            for (int cz = minZ; cz <= maxZ; cz++) {
                keys.add(VillageBoundaryCalculator.packChunkKey(cx, cz));
            }
        }
        VillageBoundary boundary = village.getBoundary();
        if (boundary != null) {
            int edgeMinX = chunkIndex(boundary.getMinX(), 0);
            int edgeMaxX = chunkIndex(boundary.getMaxX(), 0);
            int edgeMinZ = chunkIndex(boundary.getMinZ(), 0);
            int edgeMaxZ = chunkIndex(boundary.getMaxZ(), 0);
            for (int cx = edgeMinX; cx <= edgeMaxX; cx++) {
                keys.add(VillageBoundaryCalculator.packChunkKey(cx, edgeMinZ));
                keys.add(VillageBoundaryCalculator.packChunkKey(cx, edgeMaxZ));
            }
            for (int cz = edgeMinZ; cz <= edgeMaxZ; cz++) {
                keys.add(VillageBoundaryCalculator.packChunkKey(edgeMinX, cz));
                keys.add(VillageBoundaryCalculator.packChunkKey(edgeMaxX, cz));
            }
        }
        return keys;
    }

    private static int chunkIndex(int block, int delta) {
        return (int) Math.floorDiv((long) block + delta, 16L);
    }

    private static boolean needsGeneratedName(Village village) {
        if (!village.hasName() || village.getName() == null) {
            return !village.hasName();
        }
        return village.getId().toString().equals(village.getName());
    }

    private enum Phase {
        BELL, SCAN, NAME
    }

    private enum Await {
        /** Every requested column is already ticketed. */
        READY,
        /** Loads were queued; the phase continues when they finish. */
        WAITING,
        /** The village would exceed the per-village chunk cap. */
        TOO_BIG
    }

    private static final class ChunkRequest {
        private final String worldName;
        private final int x;
        private final int z;
        private final VillageJob job;

        private ChunkRequest(String worldName, int x, int z, VillageJob job) {
            this.worldName = worldName;
            this.x = x;
            this.z = z;
            this.job = job;
        }
    }

    private static final class Totals {
        private int bellsFound;
        private int bellsMerged;
        private int villagesRecalculated;
        private int villagesNamed;
    }

    private final class VillageJob {
        private final UUID id;
        private final String worldName;
        private final int bellX;
        private final int bellZ;
        private final Set<Long> held = new HashSet<>();
        private Phase phase = Phase.BELL;
        private int outstanding;
        private boolean failed;
        private boolean settled;

        private VillageJob(UUID id, String worldName, int bellX, int bellZ) {
            this.id = id;
            this.worldName = worldName;
            this.bellX = bellX;
            this.bellZ = bellZ;
        }

        private void start() {
            World world = Bukkit.getWorld(worldName);
            if (world == null) {
                abort();
                return;
            }
            Set<Long> bell = Set.of(VillageBoundaryCalculator.packChunkKey(
                chunkIndex(bellX, 0), chunkIndex(bellZ, 0)));
            if (!requestChunks(world, bell, this)) {
                abort();
            }
        }

        private void chunkFinished(boolean ok) {
            if (!ok) {
                failed = true;
            }
            outstanding--;
            if (outstanding > 0 || settled) {
                return;
            }
            // Always defer, even on the main thread. Continuing the flood fill
            // inline would nest a stage inside the loader and can overflow the stack.
            if (!runnable()) {
                abort();
                return;
            }
            try {
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (settled) {
                        return;
                    }
                    if (failed || !runnable()) {
                        abort();
                    } else {
                        continuePhase();
                    }
                });
            } catch (Exception ex) {
                abort();
            }
        }

        private void continuePhase() {
            if (settled || !runnable()) {
                abort();
                return;
            }
            try {
                if (phase == Phase.BELL) {
                    phase = Phase.SCAN;
                }
                if (phase == Phase.SCAN) {
                    if (!scan()) {
                        return;
                    }
                    phase = Phase.NAME;
                }
                if (phase == Phase.NAME) {
                    if (!name()) {
                        return;
                    }
                    finish();
                }
            } catch (RuntimeException ex) {
                logger.warning(LogCategory.GENERAL, "Village recheck failed for " + id + ": " + ex.getMessage(), ex);
                abort();
            }
        }

        /**
         * @return true when the boundary has been saved and naming can start
         */
        private boolean scan() {
            Village fresh = loadFresh(id);
            World world = fresh != null ? fresh.getWorld() : null;
            if (fresh == null || world == null || !fresh.hasBoundary() || fresh.getBellLocation() == null) {
                abort();
                return false;
            }
            LoadedBoundaryScan scan = villageManager.scanBoundaryWithoutLoading(fresh);
            if (!scan.complete()) {
                if (scan.missingChunks().isEmpty()) {
                    logger.warning(LogCategory.GENERAL, "Skipping boundary recheck for village " + id
                        + "; boundary calculation did not finish, so the saved boundary was left unchanged");
                    abort();
                    return false;
                }
                Await await = awaitChunks(world, scan.missingChunks());
                if (await == Await.WAITING) {
                    return false;
                }
                if (!settled) {
                    logger.warning(LogCategory.GENERAL, "Skipping boundary recheck for village " + id
                        + "; its POI area is not loaded and could not be staged asynchronously");
                    abort();
                }
                return false;
            }
            villageManager.commitRecalculatedBoundary(fresh, scan.boundary());
            totals.villagesRecalculated++;
            return true;
        }

        /**
         * @return true when naming is done
         */
        private boolean name() {
            if (nameGenerator == null) {
                return true;
            }
            Village fresh = loadFresh(id);
            World world = fresh != null ? fresh.getWorld() : null;
            if (fresh == null || world == null) {
                abort();
                return false;
            }
            if (!needsGeneratedName(fresh)) {
                return true;
            }
            Await await = awaitChunks(world, namingChunks(fresh));
            if (await == Await.WAITING) {
                return false;
            }
            if (await == Await.TOO_BIG) {
                logger.warning(LogCategory.GENERAL, "Skipping auto-name for village " + id
                    + "; the naming area is too large to load asynchronously");
                return true;
            }
            String generatedName = nameGenerator.generateName(fresh, true);
            if (generatedName != null) {
                villageManager.setVillageName(fresh, generatedName);
                totals.villagesNamed++;
                logger.debug(LogCategory.GENERAL, "Auto-named village " + id + " to: " + generatedName);
            }
            return true;
        }

        private Await awaitChunks(World world, Set<Long> keys) {
            Set<Long> needed = new HashSet<>(keys);
            needed.removeAll(held);
            if (needed.isEmpty()) {
                return Await.READY;
            }
            if (!requestChunks(world, needed, this)) {
                return Await.TOO_BIG;
            }
            // A fully resident batch finishes inside requestChunks and already
            // scheduled the next phase. Waiting covers both that case and loads
            // that are still in flight.
            return Await.WAITING;
        }

        private void finish() {
            if (settled) {
                return;
            }
            settled = true;
            release(this);
            jobFinished();
        }

        private void abort() {
            if (settled) {
                return;
            }
            settled = true;
            release(this);
            jobFinished();
        }
    }
}
