package org.clockworx.villages.managers;

import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataHolder;
import org.bukkit.persistence.PersistentDataType;
import org.clockworx.villages.VillagesPlugin;
import org.clockworx.villages.boundary.VillageBoundaryCalculator;
import org.clockworx.villages.model.Village;
import org.clockworx.villages.model.VillageBoundary;
import org.clockworx.villages.naming.VillageNameGenerator;
import org.clockworx.villages.storage.StorageManager;
import org.clockworx.villages.util.LogCategory;
import org.clockworx.villages.util.PluginLogger;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Manages village lifecycle including detection, creation, and persistence.
 * 
 * This manager is the central hub for all village operations:
 * - Detecting and creating villages when bells are found
 * - Calculating village boundaries using Minecraft's POI system
 * - Persisting villages to storage (SQLite, MySQL, or YAML)
 * - Quick lookups using bell PDC (Persistent Data Container)
 * 
 * The manager stores a UUID in each bell's PDC for fast lookups, while the
 * full Village object is stored in the configured storage backend.
 * 
 * @author Clockworx
 * @since 0.2.1
 */
public class VillageManager {
    
    private final VillagesPlugin plugin;
    private final StorageManager storageManager;
    private final VillageBoundaryCalculator boundaryCalculator;
    private final NamespacedKey villageUuidKey;
    private final NamespacedKey villageNameKey;
    private final PluginLogger logger;
    private VillageNameGenerator nameGenerator;
    
    /**
     * Creates a new VillageManager.
     * 
     * @param plugin The plugin instance
     * @param storageManager The storage manager for persisting villages
     * @param boundaryCalculator The calculator for village boundaries
     */
    public VillageManager(VillagesPlugin plugin, StorageManager storageManager, 
                          VillageBoundaryCalculator boundaryCalculator) {
        this.plugin = plugin;
        this.storageManager = storageManager;
        this.boundaryCalculator = boundaryCalculator;
        this.villageUuidKey = new NamespacedKey(plugin, "village_uuid");
        this.villageNameKey = new NamespacedKey(plugin, "village_name");
        this.logger = plugin.getPluginLogger();
    }
    
    /**
     * Sets the village name generator.
     * Called during plugin initialization.
     * 
     * @param nameGenerator The name generator
     */
    public void setNameGenerator(VillageNameGenerator nameGenerator) {
        this.nameGenerator = nameGenerator;
    }

    /**
     * Finds bell blocks in a chunk via the POI index (cheap) rather than scanning every block
     * in the column. Must be called on the main thread.
     *
     * @param chunk the chunk to scan
     * @return bell blocks present in the chunk
     */
    public java.util.List<Block> findBellsInChunk(Chunk chunk) {
        return boundaryCalculator.findBellsInChunk(chunk.getWorld(), chunk.getX(), chunk.getZ());
    }
    
    /**
     * Gets or creates a Village for a bell block.
     * 
     * This method:
     * 1. Checks the bell's PDC for an existing UUID
     * 2. If found, loads the Village from storage
     * 3. If not found, checks storage by bell location
     * 4. If still not found, creates a new Village with calculated boundary
     * 5. Saves the Village to storage and caches UUID in PDC
     * 
     * @param bellBlock The bell block that anchors the village
     * @return The Village associated with this bell
     */
    public Village getOrCreateVillage(Block bellBlock) {
        // Synchronous variant used by command handlers (already on the main thread). It blocks
        // on the storage lookups with join(); the hot chunk-load path should use
        // getOrCreateVillageAsync() instead, which keeps DB round-trips off the main thread.
        logger.debug(LogCategory.GENERAL, "getOrCreateVillage called for bell at " + bellBlock.getLocation());

        UUID existingUuid = getUuidFromPdc(bellBlock);
        String worldName = bellBlock.getWorld().getName();
        int x = bellBlock.getX();
        int y = bellBlock.getY();
        int z = bellBlock.getZ();

        if (existingUuid != null) {
            Optional<Village> existing = storageManager.loadVillage(existingUuid).join();
            if (existing.isPresent()) {
                return existing.get();
            }
        }
        Optional<Village> byBell = storageManager.loadVillageByBell(worldName, x, y, z).join();
        if (byBell.isPresent()) {
            return attachExistingVillage(bellBlock, byBell.get(), false);
        }
        Optional<Village> byBoundary = storageManager.findVillageAt(worldName, x, y, z).join();
        if (byBoundary.isPresent()) {
            return attachExistingVillage(bellBlock, byBoundary.get(), true);
        }
        return createNewVillage(bellBlock, existingUuid);
    }

    /**
     * Asynchronous get-or-create for the chunk-load hot path. The storage lookups run on the
     * storage executor (off the main thread); the boundary calculation (NMS), PDC writes and
     * marker updates hop back onto the main thread via {@link #runOnMain(Supplier)}. The
     * returned future completes on the main thread, so callers may touch the Bukkit API in a
     * {@code thenAccept}. Must be invoked from the main thread (it reads the bell's PDC).
     *
     * @param bellBlock the bell block
     * @return a future completing with the village associated with this bell
     */
    public CompletableFuture<Village> getOrCreateVillageAsync(Block bellBlock) {
        // The chunk can unload while the storage lookup is in flight. Reading the block
        // then would sync-load it, so a bell that is no longer resident is left alone.
        if (!isBellResident(bellBlock)) {
            return CompletableFuture.completedFuture(null);
        }
        UUID existingUuid = getUuidFromPdc(bellBlock);
        String worldName = bellBlock.getWorld().getName();
        int x = bellBlock.getX();
        int y = bellBlock.getY();
        int z = bellBlock.getZ();

        CompletableFuture<Optional<Village>> byUuid = (existingUuid != null)
            ? storageManager.loadVillage(existingUuid)
            : CompletableFuture.completedFuture(Optional.empty());

        return byUuid
            .thenCompose(opt -> opt.isPresent()
                ? CompletableFuture.completedFuture(opt)
                : storageManager.loadVillageByBell(worldName, x, y, z))
            .thenCompose(opt -> {
                if (opt.isPresent()) {
                    Village v = opt.get();
                    return runOnMain(() -> isBellResident(bellBlock)
                        ? attachExistingVillage(bellBlock, v, false)
                        : null);
                }
                return storageManager.findVillageAt(worldName, x, y, z)
                    .thenCompose(merge -> runOnMain(() -> {
                        if (!isBellResident(bellBlock)) {
                            return null;
                        }
                        return merge.isPresent()
                            ? attachExistingVillage(bellBlock, merge.get(), true)
                            : createNewVillage(bellBlock, existingUuid);
                    }));
            });
    }

    /**
     * True when {@code bellBlock} is still a bell in a chunk that is already loaded.
     * {@code getType} is only called after that check, because it loads the chunk otherwise.
     *
     * @param bellBlock the block captured when the bell was found
     * @return true when it is safe to read or write the block
     */
    public boolean isBellResident(Block bellBlock) {
        if (bellBlock == null) {
            return false;
        }
        World world = bellBlock.getWorld();
        if (world == null) {
            return false;
        }
        int chunkX = Math.floorDiv(bellBlock.getX(), 16);
        int chunkZ = Math.floorDiv(bellBlock.getZ(), 16);
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return false;
        }
        return bellBlock.getType() == Material.BELL;
    }

    /**
     * Main-thread: links an existing village to this bell (updates the bell PDC) and, when the
     * bell falls inside an existing boundary, extends that boundary to include it.
     */
    private Village attachExistingVillage(Block bellBlock, Village village, boolean recalcBoundary) {
        setUuidInPdc(bellBlock, village.getId());
        if (recalcBoundary) {
            logger.info(LogCategory.GENERAL, "Bell at " + bellBlock.getLocation()
                + " merges into existing village " + village.getId() + "; recalculating boundary");
            VillageBoundary newBoundary = boundaryCalculator.calculateAndPopulate(village);
            if (newBoundary != null) {
                village.setBoundary(newBoundary);
                saveVillageAsync(village);
            }
        }
        return village;
    }

    /**
     * Main-thread: creates, persists (async) and auto-names a brand-new village for this bell.
     */
    private Village createNewVillage(Block bellBlock, UUID preferredUuid) {
        UUID newUuid = preferredUuid != null ? preferredUuid : UUID.randomUUID();
        logger.debug(LogCategory.GENERAL, "Creating new village with UUID: " + newUuid);
        Village village = new Village(newUuid, bellBlock.getLocation());

        VillageBoundary boundary = boundaryCalculator.calculateAndPopulate(village);
        village.setBoundary(boundary);
        saveVillageAsync(village);
        setUuidInPdc(bellBlock, newUuid);

        if (nameGenerator != null && !village.hasName()) {
            String generatedName = nameGenerator.generateName(village);
            if (generatedName != null) {
                village.setGeneratedName(generatedName);
                saveVillageAsync(village);
                logger.info(LogCategory.GENERAL, "Auto-named village " + newUuid + " to: " + generatedName);
            }
        }

        if (plugin.getVillageNameResolver() != null) {
            plugin.getVillageNameResolver().upsertVillage(village);
        }

        if (plugin.getBlueMapIntegration() != null && plugin.getBlueMapIntegration().isEnabled()) {
            plugin.getBlueMapIntegration().getMarkerManager().createVillageMarkers(village);
        }

        logger.info(LogCategory.GENERAL, "Created new village " + newUuid + " at " + bellBlock.getLocation());
        return village;
    }

    /**
     * Runs a task on the server main thread and returns a future for its result. Executes
     * inline if already on the main thread (avoids a needless scheduler round-trip and the
     * deadlock that a main-thread join() on a scheduled task would cause).
     */
    private <T> CompletableFuture<T> runOnMain(Supplier<T> task) {
        if (plugin.getServer().isPrimaryThread()) {
            return CompletableFuture.completedFuture(task.get());
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            try {
                future.complete(task.get());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future;
    }
    
    /**
     * Gets a Village by its UUID.
     * 
     * @param id The village UUID
     * @return The Village if found, empty otherwise
     */
    public Optional<Village> getVillage(UUID id) {
        logger.debug(LogCategory.GENERAL, "getVillage called for UUID: " + id);
        Optional<Village> village = storageManager.loadVillage(id).join();
        if (village.isPresent()) {
            logger.debug(LogCategory.GENERAL, "Loaded village " + id + " from storage");
        } else {
            logger.debug(LogCategory.GENERAL, "Village " + id + " not found in storage");
        }
        return village;
    }
    
    /**
     * Gets a Village from a bell block, if it exists.
     * Does not create a new village if one doesn't exist.
     * 
     * @param bellBlock The bell block to check
     * @return The Village if found, empty otherwise
     */
    public Optional<Village> getVillageFromBell(Block bellBlock) {
        logger.debug(LogCategory.GENERAL, "getVillageFromBell called for bell at " + bellBlock.getLocation());
        UUID uuid = getUuidFromPdc(bellBlock);
        if (uuid != null) {
            logger.debug(LogCategory.GENERAL, "Found UUID in PDC: " + uuid);
            return storageManager.loadVillage(uuid).join();
        }
        
        // Check by location
        logger.debug(LogCategory.GENERAL, "No UUID in PDC, checking by location");
        return storageManager.loadVillageByBell(
            bellBlock.getWorld().getName(),
            bellBlock.getX(),
            bellBlock.getY(),
            bellBlock.getZ()
        ).join();
    }
    
    /**
     * Saves a Village to storage.
     * 
     * @param village The village to save
     */
    public void saveVillage(Village village) {
        logger.debug(LogCategory.GENERAL, "saveVillage called for village " + village.getId());
        storageManager.saveVillage(village).join();
        logger.debug(LogCategory.GENERAL, "Village " + village.getId() + " saved to storage");
    }
    
    /**
     * Saves a Village asynchronously.
     * 
     * @param village The village to save
     */
    public void saveVillageAsync(Village village) {
        logger.debug(LogCategory.GENERAL, "saveVillageAsync called for village " + village.getId());
        storageManager.saveVillage(village);
    }
    
    /**
     * Deletes a village from storage and removes associated markers.
     * 
     * @param villageId The UUID of the village to delete
     * @return true if the village was deleted, false if not found
     */
    public boolean deleteVillage(UUID villageId) {
        logger.debug(LogCategory.GENERAL, "deleteVillage called for village " + villageId);
        
        // Notify BlueMap integration before deletion (if enabled)
        if (plugin.getBlueMapIntegration() != null && plugin.getBlueMapIntegration().isEnabled()) {
            plugin.getBlueMapIntegration().getMarkerManager().removeVillageMarkers(villageId);
        }
        
        // Delete from storage
        boolean deleted = storageManager.deleteVillage(villageId).join();
        
        if (deleted) {
            if (plugin.getVillageNameResolver() != null) {
                plugin.getVillageNameResolver().removeVillage(villageId);
            }
            plugin.invalidateVillageName(villageId);
            logger.info(LogCategory.GENERAL, "Deleted village " + villageId);
        } else {
            logger.debug(LogCategory.GENERAL, "Village " + villageId + " not found for deletion");
        }
        
        return deleted;
    }
    
    /**
     * Recalculates the boundary for a village.
     * 
     * @param village The village to recalculate
     * @return The updated village with new boundary
     */
    public Village recalculateBoundary(Village village) {
        logger.debug(LogCategory.GENERAL, "recalculateBoundary called for village " + village.getId());
        VillageBoundary boundary = boundaryCalculator.calculateAndPopulate(village);
        village.setBoundary(boundary);
        if (boundary != null) {
            logger.debug(LogCategory.GENERAL, "Boundary recalculated for village " + village.getId() + 
                " - Size: " + boundary.getWidth() + " x " + boundary.getHeight() + " x " + boundary.getDepth());
        } else {
            logger.warning(LogCategory.GENERAL, "Boundary calculation returned null for village " + village.getId());
        }
        saveVillageAsync(village);
        
        // Notify BlueMap integration (if enabled)
        if (plugin.getBlueMapIntegration() != null && plugin.getBlueMapIntegration().isEnabled()) {
            plugin.getBlueMapIntegration().getMarkerManager().updateVillageMarkers(village);
        }
        
        return village;
    }

    /**
     * Flood-fills POIs using only chunks that are already loaded.
     * An incomplete result has not modified {@code village}.
     *
     * @param village a freshly loaded village
     * @return the scan outcome
     */
    public VillageBoundaryCalculator.LoadedBoundaryScan scanBoundaryWithoutLoading(Village village) {
        return boundaryCalculator.calculateAndPopulateWithoutLoading(village);
    }

    /**
     * Persists a boundary that was already calculated from loaded chunks.
     * Does not query POIs, load chunks, or wait for the database. Only the boundary and
     * POIs are written; the current name and entrances are re-read when the write runs.
     * The returned future completes on the storage executor. Callers that need the Bukkit
     * API afterwards, including BlueMap, must hop back to the global region thread.
     *
     * @param village the freshly loaded village whose POIs were just populated
     * @param boundary the boundary to store
     * @return the row that was written, not yet joined
     */
    public CompletableFuture<Village> commitRecalculatedBoundary(Village village, VillageBoundary boundary) {
        logger.debug(LogCategory.GENERAL, "commitRecalculatedBoundary called for village " + village.getId());
        village.setBoundary(boundary);
        if (boundary != null) {
            logger.debug(LogCategory.GENERAL, "Boundary recalculated for village " + village.getId() +
                " - Size: " + boundary.getWidth() + " x " + boundary.getHeight() + " x " + boundary.getDepth());
        } else {
            logger.warning(LogCategory.GENERAL, "Boundary calculation returned null for village " + village.getId());
        }
        return storageManager.saveRecalculatedBoundary(village.getId(), boundary, village.getPois());
    }
    
    /**
     * Sets the name for a village and writes it without blocking the caller.
     *
     * @param village The village to name
     * @param name The new name
     * @return the storage write, not yet joined
     */
    public CompletableFuture<Void> setVillageName(Village village, String name) {
        logger.debug(LogCategory.GENERAL, "setVillageName called for village " + village.getId() + " with name: " + name);
        village.setName(name);
        CompletableFuture<Void> saved = storageManager.saveVillage(village);

        // Notify BlueMap integration (if enabled)
        if (plugin.getBlueMapIntegration() != null && plugin.getBlueMapIntegration().isEnabled()) {
            plugin.getBlueMapIntegration().getMarkerManager().updateVillageMarkers(village);
        }

        logger.info(LogCategory.GENERAL, "Named village " + village.getId() + " to: " + name);
        return saved;
    }
    
    /**
     * Gets the UUID from a bell block's PDC.
     * 
     * @param bellBlock The bell block
     * @return The UUID if found, null otherwise
     */
    public UUID getUuidFromPdc(Block bellBlock) {
        BlockState blockState = bellBlock.getState();
        if (!(blockState instanceof PersistentDataHolder holder)) {
            return null;
        }
        PersistentDataContainer pdc = holder.getPersistentDataContainer();
        String uuidString = pdc.get(villageUuidKey, PersistentDataType.STRING);
        
        if (uuidString != null && !uuidString.isEmpty()) {
            try {
                return UUID.fromString(uuidString);
            } catch (IllegalArgumentException e) {
                logger.warning(LogCategory.GENERAL, "Invalid UUID in bell PDC: " + uuidString);
            }
        }
        return null;
    }
    
    /**
     * Sets the UUID in a bell block's PDC.
     * 
     * @param bellBlock The bell block
     * @param uuid The UUID to store
     */
    private void setUuidInPdc(Block bellBlock, UUID uuid) {
        BlockState blockState = bellBlock.getState();
        if (!(blockState instanceof PersistentDataHolder holder)) {
            logger.warning(LogCategory.GENERAL, "Bell at " + bellBlock.getLocation() + " does not support PDC");
            return;
        }
        logger.debug(LogCategory.GENERAL, "Setting UUID " + uuid + " in PDC for bell at " + bellBlock.getLocation());
        PersistentDataContainer pdc = holder.getPersistentDataContainer();
        pdc.set(villageUuidKey, PersistentDataType.STRING, uuid.toString());
        blockState.update();
    }
    
    /**
     * Gets the NamespacedKey used for storing village UUIDs.
     * 
     * @return The NamespacedKey
     */
    public NamespacedKey getVillageUuidKey() {
        return villageUuidKey;
    }
    
    /**
     * Gets the NamespacedKey used for storing village names.
     * 
     * @return The NamespacedKey
     */
    public NamespacedKey getVillageNameKey() {
        return villageNameKey;
    }
    
    // ==================== Legacy Compatibility Methods ====================
    // These methods maintain backward compatibility during migration
    
    /**
     * Gets or creates a UUID for a bell block.
     * This is a compatibility wrapper around getOrCreateVillage.
     * 
     * @param bellBlock The bell block
     * @return The village UUID
     * @deprecated Use {@link #getOrCreateVillage(Block)} instead
     */
    @Deprecated
    public UUID getOrCreateVillageUuid(Block bellBlock) {
        return getOrCreateVillage(bellBlock).getId();
    }
    
    /**
     * Gets the UUID for a bell block if it exists.
     * 
     * @param bellBlock The bell block
     * @return The UUID if found, null otherwise
     * @deprecated Use {@link #getVillageFromBell(Block)} instead
     */
    @Deprecated
    public UUID getVillageUuid(Block bellBlock) {
        return getUuidFromPdc(bellBlock);
    }
    
    /**
     * Sets the name for a village by bell block.
     * 
     * @param bellBlock The bell block
     * @param name The name to set
     * @deprecated Use {@link #setVillageName(Village, String)} instead
     */
    @Deprecated
    public void setVillageName(Block bellBlock, String name) {
        Optional<Village> village = getVillageFromBell(bellBlock);
        if (village.isPresent()) {
            setVillageName(village.get(), name);
        } else {
            logger.warning(LogCategory.GENERAL, "Cannot set name: No village found for bell at " + bellBlock.getLocation());
        }
    }
    
    /**
     * Gets the name for a village by bell block.
     * 
     * @param bellBlock The bell block
     * @return The name if found, null otherwise
     * @deprecated Use {@link #getVillageFromBell(Block)} and {@link Village#getName()} instead
     */
    @Deprecated
    public String getVillageName(Block bellBlock) {
        return getVillageFromBell(bellBlock)
            .map(Village::getName)
            .orElse(null);
    }
}
