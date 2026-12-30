package org.clockworx.villages.tasks;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Periodic task that rechecks villages for bell merging and boundary recalculation.
 *
 * <p>The hourly run used to block the server thread in two ways. {@code CompletableFuture.join}
 * waited on MySQL (a commit on slow storage takes seconds), and {@code getChunkAtAsync} for
 * every saved village pulled tens of thousands of columns in and held them with plugin
 * tickets, so villager AI ticked all of them. This task never joins a storage future.
 * Database work stays on the storage executor; when the result is needed for the Bukkit
 * API it is continued on Paper's global region scheduler, which is the thread that owns
 * this task. Chunk loads are capped per server tick
 * ({@code performance.recheck-chunks-per-tick}) and only villages whose bell chunk is
 * already loaded are inspected. Tickets are dropped as soon as that village's inspection
 * finishes, before the database write returns. A POI lookup that fails does not save a
 * replacement boundary.</p>
 *
 * @author Clockworx
 * @since 0.2.4
 */
public class VillageRecheckTask extends BukkitRunnable {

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

    /** True from the start of a run until its summary is logged. The next hour skips if this is set. */
    private volatile boolean recheckRunning;

    /** Set when the hourly task is cancelled so in-flight callbacks do not start more work. */
    private volatile boolean stopping;

    private final ArrayDeque<ChunkRequest> loadQueue = new ArrayDeque<>();
    private final ArrayDeque<VillageJob> pendingJobs = new ArrayDeque<>();
    private final Map<String, Map<Long, Integer>> ticketCounts = new HashMap<>();
    private final AtomicLong dbNanos = new AtomicLong();

    private ScheduledTask tickTask;
    private VillageJob activeJob;
    private int inFlight;
    private int chunksPerTick = 8;
    private int budgetTick = -1;
    private int loadsStartedThisTick;
    private long runStartedNanos;
    private boolean runClosed;
    private boolean inspectionDone;
    private int runGeneration;
    /** Boundary and name writes still in flight. The overlap guard stays up until this is zero. */
    private final AtomicInteger pendingWrites = new AtomicInteger();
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
            logger.info(LogCategory.GENERAL, "Skipping village recheck; the previous run is still in progress");
            return;
        }
        recheckRunning = true;
        stopping = false;
        runClosed = false;
        inspectionDone = false;
        runGeneration++;
        pendingWrites.set(0);
        totals = new Totals();
        dbNanos.set(0);
        runStartedNanos = System.nanoTime();
        chunksPerTick = plugin.getConfigManager().getRecheckChunksPerTick();
        loadQueue.clear();
        pendingJobs.clear();
        activeJob = null;
        inFlight = 0;
        startTicker();

        // Snapshot the bells that are already in memory. This does not touch storage
        // and does not load chunks. New bells are resolved afterwards, off the server thread.
        List<BellWork> bells = new ArrayList<>();
        List<World> worlds = new ArrayList<>(plugin.getServer().getWorlds());
        for (World world : worlds) {
            Chunk[] loadedChunks = world.getLoadedChunks();
            logger.debug(LogCategory.GENERAL, "Rechecking " + loadedChunks.length
                + " already-loaded chunks in " + world.getName());
            for (Chunk chunk : loadedChunks) {
                List<Block> found = villageManager.findBellsInChunk(chunk);
                totals.bellsFound += found.size();
                for (Block bell : found) {
                    bells.add(new BellWork(bell, villageManager.getUuidFromPdc(bell)));
                }
            }
        }
        processBells(bells, 0, () -> loadSavedVillages(worlds));
    }

    @Override
    public synchronized void cancel() throws IllegalStateException {
        stopping = true;
        finishRun();
        super.cancel();
    }

    /**
     * Resolves one bell at a time. Each lookup returns on the storage executor;
     * signs are placed back on the global region thread. The main thread is not
     * held across the database round-trip.
     */
    private void processBells(List<BellWork> bells, int index, Runnable then) {
        if (stopping || !runnable()) {
            finishRun();
            return;
        }
        if (index >= bells.size()) {
            then.run();
            return;
        }
        BellWork bell = bells.get(index);
        Runnable next = () -> processBells(bells, index + 1, then);
        // The bell was snapshotted at the start of the run. If its chunk unloaded during
        // an earlier lookup, skip it instead of reading the block and loading the chunk back.
        if (!villageManager.isBellResident(bell.block)) {
            later(next);
            return;
        }
        if (bell.existingUuid == null) {
            trackDb(villageManager.getOrCreateVillageAsync(bell.block)).whenComplete((village, error) -> onGlobal(() -> {
                try {
                    if (error != null) {
                        logger.warning(LogCategory.GENERAL, "Recheck could not register bell at "
                            + bell.where + ": " + error.getMessage(), error);
                    } else if (village != null && villageManager.isBellResident(bell.block)) {
                        plugin.whenVillageNameIndexReady(() -> {
                            if (villageManager.isBellResident(bell.block)) {
                                String displayName = plugin.resolveVillageName(village);
                                signManager.placeSignsAroundBell(bell.block, village.getId(), displayName);
                            }
                        });
                        totals.bellsMerged++;
                    }
                } catch (RuntimeException ex) {
                    logger.warning(LogCategory.GENERAL, "Recheck failed while registering a bell: "
                        + ex.getMessage(), ex);
                }
                later(next);
            }));
            return;
        }
        trackDb(storageManager.loadVillage(bell.existingUuid)).whenComplete((opt, error) -> onGlobal(() -> {
            try {
                if (error != null) {
                    logger.warning(LogCategory.GENERAL, "Recheck could not load bell village "
                        + bell.existingUuid + ": " + error.getMessage(), error);
                } else if (opt != null && opt.isPresent() && villageManager.isBellResident(bell.block)) {
                    Village village = opt.get();
                    plugin.whenVillageNameIndexReady(() -> {
                        if (villageManager.isBellResident(bell.block)) {
                            String displayName = plugin.resolveVillageName(village);
                            signManager.placeSignsAroundBell(bell.block, village.getId(), displayName);
                        }
                    });
                }
            } catch (RuntimeException ex) {
                logger.warning(LogCategory.GENERAL, "Recheck failed while loading a bell village: "
                    + ex.getMessage(), ex);
            }
            later(next);
        }));
    }

    /** Next server tick, so a chain of already-complete futures cannot nest on this thread. */
    private void later(Runnable action) {
        if (!runnable()) {
            finishRun();
            return;
        }
        try {
            plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> {
                if (runnable()) {
                    action.run();
                } else {
                    finishRun();
                }
            });
        } catch (RuntimeException ex) {
            finishRun();
        }
    }

    /**
     * Loads each world's village list without blocking. Villages whose bell chunk is
     * not currently loaded are counted and skipped: forcing those columns in is what
     * loaded tens of thousands of chunks on an empty server.
     */
    private void loadSavedVillages(List<World> worlds) {
        if (stopping || !runnable()) {
            finishRun();
            return;
        }
        if (worlds.isEmpty()) {
            beginJobs();
            return;
        }
        List<CompletableFuture<List<Village>>> loads = new ArrayList<>();
        for (World world : worlds) {
            loads.add(trackDb(storageManager.loadVillagesInWorld(world)));
        }
        CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new)).whenComplete((ignored, error) -> onGlobal(() -> {
            if (stopping || !runnable()) {
                finishRun();
                return;
            }
            try {
                if (error != null) {
                    logger.warning(LogCategory.GENERAL, "Recheck could not list villages: " + error.getMessage(), error);
                }
                for (CompletableFuture<List<Village>> load : loads) {
                    if (!load.isDone() || load.isCompletedExceptionally() || load.isCancelled()) {
                        continue;
                    }
                    for (Village village : load.getNow(List.of())) {
                        considerVillage(village);
                    }
                }
                beginJobs();
            } catch (RuntimeException ex) {
                logger.warning(LogCategory.GENERAL, "Recheck failed while listing villages: " + ex.getMessage(), ex);
                finishRun();
            }
        }));
    }

    private void considerVillage(Village village) {
        if (!village.hasBoundary()) {
            return;
        }
        World world = Bukkit.getWorld(village.getWorldName());
        int chunkX = chunkIndex(village.getBellX(), 0);
        int chunkZ = chunkIndex(village.getBellZ(), 0);
        if (world == null || !world.isChunkLoaded(chunkX, chunkZ)) {
            totals.skippedUnloaded++;
            logger.verbose(LogCategory.GENERAL, "Skipping village " + village.getId()
                + "; its bell chunk is not loaded");
            return;
        }
        pendingJobs.add(new VillageJob(village.getId(), world.getName(), village.getBellX(), village.getBellZ()));
    }

    private void beginJobs() {
        if (stopping || !runnable()) {
            finishRun();
            return;
        }
        startNextJob();
    }

    private void startNextJob() {
        while (!stopping && runnable()) {
            VillageJob job = pendingJobs.poll();
            if (job == null) {
                inspectionDone = true;
                maybeFinishAfterWrites();
                return;
            }
            activeJob = job;
            try {
                job.start();
            } catch (RuntimeException ex) {
                logger.warning(LogCategory.GENERAL, "Village recheck failed to start for " + job.id
                    + ": " + ex.getMessage(), ex);
                job.settle();
            }
            if (!job.settled) {
                return;
            }
        }
        finishRun();
    }

    private void startTicker() {
        if (tickTask != null) {
            return;
        }
        // One server tick between budgets. Paper runs this on the global region thread,
        // the same thread the hourly task uses, so chunk tickets are taken and released there.
        tickTask = plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
            if (!recheckRunning || stopping) {
                return;
            }
            pump();
        }, 1L, 1L);
    }

    private void stopTicker() {
        if (tickTask != null) {
            tickTask.cancel();
            tickTask = null;
        }
    }

    private boolean runnable() {
        return plugin.isEnabled() && !isCancelled() && !stopping;
    }

    /**
     * Continues on the global region thread. Inline when already there, so a callback
     * that Paper delivered on that thread does not wait an extra tick. Never blocks.
     */
    private void onGlobal(Runnable action) {
        if (!runnable()) {
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            action.run();
            return;
        }
        try {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                if (runnable()) {
                    action.run();
                }
            });
        } catch (RuntimeException ex) {
            // Plugin disabled between the check and the schedule.
        }
    }

    /**
     * Records how long a storage future took. The addition runs when the future
     * completes, on the storage executor, and does not hop to the server thread.
     */
    private <T> CompletableFuture<T> trackDb(CompletableFuture<T> future) {
        long started = System.nanoTime();
        return future.whenComplete((value, error) -> dbNanos.addAndGet(System.nanoTime() - started));
    }

    /**
     * Counts a boundary or name write toward this run. Chunk tickets are released by the
     * job that submitted it; the overlap guard stays set until the write finishes so the
     * next hour cannot start while that commit is still in flight, and its time stays in
     * this run's summary.
     */
    private void trackWrite(CompletableFuture<?> future) {
        int generation = runGeneration;
        pendingWrites.incrementAndGet();
        future.whenComplete((value, error) -> {
            if (generation != runGeneration) {
                return;
            }
            if (pendingWrites.decrementAndGet() == 0) {
                onGlobal(this::maybeFinishAfterWrites);
            }
        });
    }

    /** Logs the summary once inspection is done and every submitted write has settled. */
    private void maybeFinishAfterWrites() {
        if (runClosed || !inspectionDone || pendingWrites.get() > 0) {
            return;
        }
        finishRun();
    }

    /**
     * @return how many chunk starts are left in the current server tick
     */
    private int budgetRemaining() {
        int tick = plugin.getServer().getCurrentTick();
        if (budgetTick != tick) {
            budgetTick = tick;
            loadsStartedThisTick = 0;
        }
        return chunksPerTick - loadsStartedThisTick;
    }

    private void pump() {
        if (!Bukkit.isPrimaryThread()) {
            onGlobal(this::pump);
            return;
        }
        while (budgetRemaining() > 0 && inFlight < chunksPerTick && !loadQueue.isEmpty()) {
            ChunkRequest req = loadQueue.poll();
            loadsStartedThisTick++;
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
            totals.chunksLoaded++;
            logger.verbose(LogCategory.GENERAL, "Recheck loading chunk " + req.x + ", " + req.z
                + " in " + req.worldName);
            try {
                world.getChunkAtAsync(req.x, req.z, true)
                    .orTimeout(LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .whenComplete((chunk, error) -> finishAsyncLoad(req, chunk, error));
            } catch (RuntimeException ex) {
                inFlight--;
                totals.chunksLoaded--;
                req.job.chunkFinished(false);
            }
        }
    }

    private void finishAsyncLoad(ChunkRequest req, Chunk chunk, Throwable error) {
        Runnable work = () -> {
            inFlight = Math.max(0, inFlight - 1);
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
            // The next budget is the following server tick. Pumping here would start
            // another full batch in the same tick the previous batch completed.
        };
        if (Bukkit.isPrimaryThread()) {
            // Retain inside Paper's load callback, before it drops its own ticket.
            work.run();
            return;
        }
        try {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, work);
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
     * Drops tickets the next phase does not need so villager AI does not keep ticking
     * the whole POI neighborhood while a name is generated or a commit is in flight.
     */
    private void releaseExcept(VillageJob job, Set<Long> keep) {
        Set<Long> retained = new HashSet<>(job.held);
        retained.retainAll(keep);
        Set<Long> drop = new HashSet<>(job.held);
        drop.removeAll(keep);
        job.held.clear();
        job.held.addAll(drop);
        release(job);
        job.held.addAll(retained);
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

    private void finishRun() {
        if (runClosed) {
            return;
        }
        runClosed = true;
        stopTicker();
        if (activeJob != null && !activeJob.settled) {
            activeJob.settle();
        }
        activeJob = null;
        loadQueue.clear();
        pendingJobs.clear();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - runStartedNanos);
        long dbMs = TimeUnit.NANOSECONDS.toMillis(dbNanos.get());
        logger.info(LogCategory.GENERAL, "Village recheck finished in " + elapsedMs + " ms (db " + dbMs
            + " ms): " + totals.bellsFound + " bells, " + totals.bellsMerged + " merged, "
            + totals.villagesRecalculated + " boundaries recalculated, " + totals.villagesNamed
            + " named, " + totals.skippedUnloaded + " skipped (bell chunk not loaded), "
            + totals.chunksLoaded + " chunks loaded");
        recheckRunning = false;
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
        return village.needsGeneratedName();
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

    private static final class BellWork {
        private final Block block;
        private final UUID existingUuid;

        /** Coordinates captured while the chunk was loaded, so a log line does not reload it. */
        private final String where;

        private BellWork(Block block, UUID existingUuid) {
            this.block = block;
            this.existingUuid = existingUuid;
            this.where = block.getWorld().getName() + " "
                + block.getX() + ", " + block.getY() + ", " + block.getZ();
        }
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
        private int skippedUnloaded;
        private int chunksLoaded;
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
            if (world == null || !world.isChunkLoaded(chunkIndex(bellX, 0), chunkIndex(bellZ, 0))) {
                totals.skippedUnloaded++;
                settle();
                return;
            }
            Set<Long> bell = Set.of(VillageBoundaryCalculator.packChunkKey(
                chunkIndex(bellX, 0), chunkIndex(bellZ, 0)));
            if (!requestChunks(world, bell, this)) {
                settle();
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
            // Always the next tick. Continuing the flood fill inline would nest a stage
            // inside the loader and can overflow the stack.
            if (!runnable()) {
                done();
                return;
            }
            try {
                plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> {
                    if (settled || runClosed) {
                        return;
                    }
                    if (failed || !runnable()) {
                        done();
                    } else {
                        continuePhase();
                    }
                });
            } catch (RuntimeException ex) {
                done();
            }
        }

        private void continuePhase() {
            if (settled || !runnable()) {
                done();
                return;
            }
            try {
                if (phase == Phase.BELL) {
                    phase = Phase.SCAN;
                }
                if (phase == Phase.SCAN) {
                    beginScan();
                    return;
                }
                if (phase == Phase.NAME) {
                    beginName();
                }
            } catch (RuntimeException ex) {
                logger.warning(LogCategory.GENERAL, "Village recheck failed for " + id + ": " + ex.getMessage(), ex);
                done();
            }
        }

        /**
         * Reloads the village, then flood-fills only chunks that are already ticketed.
         * The reload future is not joined. A failed POI lookup skips the save.
         */
        private void beginScan() {
            trackDb(storageManager.loadVillage(id)).whenComplete((opt, error) -> onGlobal(() -> {
                if (settled || runClosed) {
                    return;
                }
                try {
                    if (error != null || opt == null || opt.isEmpty()) {
                        if (error != null) {
                            logger.warning(LogCategory.GENERAL, "Could not reload village " + id
                                + " for recheck: " + error.getMessage(), error);
                        }
                        done();
                        return;
                    }
                    // Copy first. YAML load returns the cached instance, and the scan writes
                    // POIs onto it. The save records the previous boundary from a later load,
                    // which has to still be the unmodified cache entry.
                    Village fresh = opt.get().snapshot();
                    World world = fresh.getWorld();
                    if (world == null || !fresh.hasBoundary() || fresh.getBellLocation() == null) {
                        done();
                        return;
                    }
                    LoadedBoundaryScan scan = villageManager.scanBoundaryWithoutLoading(fresh);
                    if (!scan.complete()) {
                        if (scan.missingChunks().isEmpty()) {
                            logger.warning(LogCategory.GENERAL, "Skipping boundary recheck for village " + id
                                + "; boundary calculation did not finish, so the saved boundary was left unchanged");
                            done();
                            return;
                        }
                        Await await = awaitChunks(world, scan.missingChunks());
                        if (await == Await.WAITING) {
                            return;
                        }
                        if (!settled) {
                            logger.warning(LogCategory.GENERAL, "Skipping boundary recheck for village " + id
                                + "; its POI area is not loaded and could not be staged asynchronously");
                            done();
                        }
                        return;
                    }
                    // Submit the write and keep going. Waiting here used to pin the server
                    // thread for the whole MySQL commit, and the chunk tickets stayed held.
                trackWrite(trackDb(villageManager.commitRecalculatedBoundary(fresh, scan.boundary()))
                    .whenComplete((saved, saveError) -> {
                        if (saveError != null) {
                            logger.warning(LogCategory.GENERAL, "Could not save boundary for village " + id
                                + ": " + saveError.getMessage(), saveError);
                            return;
                        }
                        if (saved == null) {
                            return;
                        }
                        // Markers use the row that was written, which still has a rename that
                        // landed while the scan was waiting. This hop does not delay the summary.
                        onGlobal(() -> {
                            if (plugin.getBlueMapIntegration() != null
                                && plugin.getBlueMapIntegration().isEnabled()) {
                                plugin.getBlueMapIntegration().getMarkerManager().updateVillageMarkers(saved);
                            }
                        });
                    }));
                    totals.villagesRecalculated++;
                    releaseExcept(this, namingChunks(fresh));
                    phase = Phase.NAME;
                    continueName(fresh);
                } catch (RuntimeException ex) {
                    logger.warning(LogCategory.GENERAL, "Village recheck failed for " + id + ": " + ex.getMessage(), ex);
                    done();
                }
            }));
        }

        /**
         * Names from a village object loaded after any chunk wait, so a rename made
         * while columns were loading is not overwritten.
         */
        private void beginName() {
            if (nameGenerator == null) {
                done();
                return;
            }
            trackDb(storageManager.loadVillage(id)).whenComplete((opt, error) -> onGlobal(() -> {
                if (settled || runClosed) {
                    return;
                }
                try {
                    if (error != null || opt == null || opt.isEmpty()) {
                        done();
                        return;
                    }
                    continueName(opt.get());
                } catch (RuntimeException ex) {
                    logger.warning(LogCategory.GENERAL, "Village recheck failed for " + id + ": " + ex.getMessage(), ex);
                    done();
                }
            }));
        }

        private void continueName(Village fresh) {
            if (settled || runClosed) {
                return;
            }
            if (nameGenerator == null || !needsGeneratedName(fresh)) {
                done();
                return;
            }
            World world = fresh.getWorld();
            if (world == null) {
                done();
                return;
            }
            Await await = awaitChunks(world, namingChunks(fresh));
            if (await == Await.WAITING) {
                return;
            }
            if (await == Await.TOO_BIG) {
                logger.warning(LogCategory.GENERAL, "Skipping auto-name for village " + id
                    + "; the naming area is too large to load asynchronously");
                done();
                return;
            }
            String generatedName = nameGenerator.generateName(fresh, true);
            if (generatedName != null) {
                // The save re-reads the row and writes only when the name is still unset.
                // Counting the write keeps the summary from running before that commit returns.
                CompletableFuture<Void> accounted = new CompletableFuture<>();
                trackWrite(accounted);
                trackDb(storageManager.saveGeneratedNameIfUnset(id, generatedName)).whenComplete((wrote, error) -> {
                    Runnable tally = () -> {
                        try {
                            if (error != null) {
                                logger.warning(LogCategory.GENERAL, "Could not save name for village " + id
                                    + ": " + error.getMessage(), error);
                            } else if (Boolean.TRUE.equals(wrote)) {
                                // Markers use a copy. setName on fresh would write the generated
                                // name back onto YAML's cache entry if a player renamed it
                                // while this callback was waiting.
                                Village markers = fresh.snapshot();
                                if (markers.needsGeneratedName()) {
                                    markers.setGeneratedName(generatedName);
                                }
                                if (plugin.getBlueMapIntegration() != null
                                    && plugin.getBlueMapIntegration().isEnabled()) {
                                    plugin.getBlueMapIntegration().getMarkerManager().updateVillageMarkers(markers);
                                }
                                totals.villagesNamed++;
                                logger.debug(LogCategory.GENERAL, "Auto-named village " + id + " to: " + generatedName);
                            }
                        } finally {
                            accounted.complete(null);
                        }
                    };
                    if (Bukkit.isPrimaryThread()) {
                        tally.run();
                        return;
                    }
                    try {
                        plugin.getServer().getGlobalRegionScheduler().execute(plugin, tally);
                    } catch (RuntimeException ex) {
                        accounted.complete(null);
                    }
                });
            }
            done();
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
            return Await.WAITING;
        }

        /** Releases tickets and moves on. Safe to call more than once. */
        private boolean settle() {
            if (settled) {
                return false;
            }
            settled = true;
            release(this);
            if (activeJob == this) {
                activeJob = null;
            }
            return true;
        }

        private void done() {
            if (settle() && !runClosed) {
                startNextJob();
            }
        }
    }
}
