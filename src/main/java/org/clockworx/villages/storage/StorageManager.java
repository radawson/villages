package org.clockworx.villages.storage;

import org.bukkit.World;
import org.clockworx.villages.VillagesPlugin;
import org.clockworx.villages.model.Village;
import org.clockworx.villages.model.VillageBoundary;
import org.clockworx.villages.model.VillagePoi;
import org.clockworx.villages.util.PluginLogger;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Manages storage provider lifecycle and operations.
 * 
 * The StorageManager is responsible for:
 * - Selecting and initializing the appropriate storage provider based on config
 * - Providing a unified interface for storage operations
 * - Handling provider switching and data migration
 * - Managing async operation scheduling
 * 
 * Usage:
 * <pre>
 * StorageManager storage = new StorageManager(plugin);
 * storage.initialize().join(); // Wait for init
 * 
 * Save a village
 * storage.saveVillage(village);
 * 
 * Load a village
 * Village v = storage.loadVillage(uuid).join().orElse(null);
 * </pre>
 * 
 * @author Clockworx
 * @since 0.2.0
 */
public class StorageManager {
    
    private final VillagesPlugin plugin;
    private PluginLogger logger;
    private StorageProvider activeProvider;
    private StorageType activeType;

    /**
     * Dedicated, bounded executor for all storage I/O. Using a named pool (instead of
     * the shared common ForkJoinPool) lets us cap concurrency to the DB connection pool
     * and, crucially, drain in-flight writes on shutdown so no save is lost.
     */
    private ExecutorService storageExecutor;

    /**
     * Tail of the save/load/delete chain for one village. The storage pool has at least
     * two threads, so two full-village writes submitted independently can commit out of
     * order. Chaining them keeps a later snapshot from being overwritten by an earlier one.
     * Shutdown drains this map before stopping the executor, because a successor is not
     * queued there until the previous operation for that id finishes.
     */
    private final ConcurrentHashMap<UUID, CompletableFuture<Void>> villageWriteOrder = new ConcurrentHashMap<>();
    
    /**
     * Enumeration of available storage types.
     */
    public enum StorageType {
        /** YAML file-based storage */
        YAML("yaml"),
        /** SQLite embedded database */
        SQLITE("sqlite"),
        /** MySQL/MariaDB network database */
        MYSQL("mysql");

        private final String id;

        StorageType(String id) {
            this.id = id;
        }

        public String getId() {
            return id;
        }

        public static StorageType fromId(String id) {
            if (id == null) return MYSQL;
            for (StorageType type : values()) {
                if (type.id.equalsIgnoreCase(id)) {
                    return type;
                }
            }
            return MYSQL;
        }
    }
    
    /**
     * Creates a new StorageManager.
     * 
     * @param plugin The plugin instance
     */
    public StorageManager(VillagesPlugin plugin) {
        this.plugin = plugin;
    }
    
    /**
     * Initializes the storage manager with the configured provider.
     * Reads the storage type from config and initializes the appropriate provider.
     * 
     * @return CompletableFuture that completes when initialization is done
     */
    public CompletableFuture<Void> initialize() {
        // Get logger (may be null during early init)
        this.logger = plugin.getPluginLogger();

        String typeId = plugin.getConfig().getString("storage.type", "mysql");
        this.activeType = StorageType.fromId(typeId);

        logInfo("Initializing storage provider: " + activeType.name());

        // Create the dedicated storage executor before any provider work runs on it.
        int threads = switch (activeType) {
            case YAML, SQLITE -> 2;
            case MYSQL -> Math.max(2, plugin.getConfig().getInt("storage.mysql.pool-size", 8));
        };
        this.storageExecutor = createStorageExecutor(threads);

        // Create the appropriate provider
        this.activeProvider = createProvider(activeType);
        
        // Initialize the provider
        return activeProvider.initialize()
            .thenRun(() -> {
                logInfo("Storage provider initialized: " + activeProvider.getName());
            })
            .exceptionally(ex -> {
                logSevere("Failed to initialize storage provider", ex);
                throw new StorageException("Storage initialization failed", ex);
            });
    }
    
    /**
     * Shuts down the storage manager and active provider.
     * 
     * @return CompletableFuture that completes when shutdown is done
     */
    public CompletableFuture<Void> shutdown() {
        // A chained save is not on the executor until the previous operation for that
        // village finishes. Drain those chains while the executor is still accepting
        // work, then drain the executor, before the provider closes its connection pool.
        boolean interrupted = drainVillageWriteOrder();
        if (storageExecutor != null) {
            storageExecutor.shutdown();
            interrupted |= awaitStorageExecutor();
        }

        CompletableFuture<Void> done;
        if (activeProvider != null) {
            logInfo("Shutting down storage provider: " + activeProvider.getName());
            done = activeProvider.shutdown()
                .thenRun(() -> {
                    logInfo("Storage provider shut down successfully");
                })
                .exceptionally(ex -> {
                    logWarning("Error during storage shutdown: " + ex.getMessage());
                    return null;
                });
        } else {
            done = CompletableFuture.completedFuture(null);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return done;
    }

    /**
     * Waits for tasks already queued on the storage executor. An interrupt does not
     * cancel the wait or call {@link ExecutorService#shutdownNow()}, which would drop
     * those tasks. The interrupt flag is left clear; the caller restores it.
     *
     * @return true if the wait was interrupted
     */
    private boolean awaitStorageExecutor() {
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            try {
                if (storageExecutor.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                    return interrupted;
                }
                break;
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        }
        logWarning("Storage executor did not drain within 30s; forcing shutdown " +
            "(pending writes may be lost)");
        storageExecutor.shutdownNow();
        return interrupted;
    }

    /**
     * Creates the dedicated storage executor: a fixed pool of daemon threads named
     * "Villages-Storage-N". Daemon so an abnormal exit never hangs the JVM; we still
     * {@code awaitTermination} on normal shutdown to flush pending writes.
     */
    private ExecutorService createStorageExecutor(int threads) {
        AtomicInteger counter = new AtomicInteger(1);
        ThreadFactory factory = runnable -> {
            Thread t = new Thread(runnable, "Villages-Storage-" + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        return Executors.newFixedThreadPool(threads, factory);
    }
    
    /**
     * Creates a storage provider of the specified type.
     * 
     * @param type The storage type
     * @return The created provider
     */
    private StorageProvider createProvider(StorageType type) {
        return switch (type) {
            case YAML -> new YamlStorageProvider(plugin, storageExecutor);
            case SQLITE -> new HibernateStorageProvider(plugin, storageExecutor, "sqlite");
            case MYSQL -> new HibernateStorageProvider(plugin, storageExecutor, "mysql");
        };
    }
    
    /**
     * Gets the active storage provider.
     * 
     * @return The active provider
     * @throws IllegalStateException if no provider is initialized
     */
    public StorageProvider getProvider() {
        if (activeProvider == null) {
            throw new IllegalStateException("Storage provider not initialized");
        }
        return activeProvider;
    }
    
    /**
     * Gets the active storage type.
     * 
     * @return The active type
     */
    public StorageType getActiveType() {
        return activeType;
    }
    
    /**
     * Checks if the storage is available and ready.
     * 
     * @return true if ready for operations
     */
    public boolean isAvailable() {
        return activeProvider != null && activeProvider.isAvailable();
    }
    
    // ==================== Delegated Operations ====================
    // These methods delegate to the active provider for convenience
    
    /**
     * Saves a village to storage.
     * 
     * @param village The village to save
     * @return CompletableFuture that completes when saved
     */
    public CompletableFuture<Void> saveVillage(Village village) {
        // Snapshot on the calling (main) thread so the async write reads a stable copy even
        // if the live village is mutated concurrently (prevents CME / torn writes).
        Village copy = village.snapshot();
        return inVillageOrder(copy.getId(), () -> getProvider().saveVillage(copy));
    }

    /**
     * Writes a recalculated boundary and its POIs onto the row that is current when this
     * village's write turn arrives. Name, entrances, and the other fields are re-read then,
     * so a rename or entrance edit saved while the recheck was scanning is kept.
     * The provider is called directly: this method is already inside {@link #inVillageOrder},
     * and a nested call would wait on itself.
     *
     * @param id the village to update
     * @param boundary the boundary calculated from loaded chunks
     * @param pois the POIs that produced that boundary
     * @return the row that was written, or null when the village is already gone
     */
    public CompletableFuture<Village> saveRecalculatedBoundary(UUID id, VillageBoundary boundary, List<VillagePoi> pois) {
        List<VillagePoi> poiCopy = pois == null ? List.of() : List.copyOf(pois);
        return inVillageOrder(id, () -> getProvider().loadVillage(id).thenCompose(opt -> {
            if (opt.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            // YAML load returns the live cache entry. Update that same instance so a
            // command still holding it sees the new boundary, and so a later save of it
            // does not write the old one back. The field update is locked inside Village.
            Village current = opt.get();
            VillageBoundary previousBoundary = current.getBoundary();
            List<VillagePoi> previousPois = current.getPois();
            current.applyRecalculatedBoundary(boundary, poiCopy);
            return getProvider().saveVillage(current).whenComplete((ignored, error) -> {
                if (error != null) {
                    current.revertBoundaryIfStill(boundary, poiCopy, previousBoundary, previousPois);
                }
            }).thenApply(ignored -> current.snapshot());
        }));
    }

    /**
     * Stores a generated name only when the current row still has no player name.
     * A name equal to the village UUID still counts as unset.
     *
     * @param id the village to name
     * @param generatedName the name computed from the terrain
     * @return true when the name was written
     */
    public CompletableFuture<Boolean> saveGeneratedNameIfUnset(UUID id, String generatedName) {
        return inVillageOrder(id, () -> getProvider().loadVillage(id).thenCompose(opt -> {
            if (opt.isEmpty() || generatedName == null) {
                return CompletableFuture.completedFuture(false);
            }
            // Update the cached instance in place. The check and the write share Village's
            // state lock, so a player rename cannot land between them.
            Village current = opt.get();
            String previousName = current.getName();
            if (!current.setGeneratedNameIfUnset(generatedName)) {
                return CompletableFuture.completedFuture(false);
            }
            String appliedName = current.getName();
            return getProvider().saveVillage(current).whenComplete((ignored, error) -> {
                if (error != null) {
                    current.revertGeneratedNameIfStill(appliedName, previousName);
                }
            }).thenApply(ignored -> true);
        }));
    }
    
    /**
     * Loads a village by UUID.
     * 
     * @param id The village UUID
     * @return CompletableFuture with the village if found
     */
    public CompletableFuture<Optional<Village>> loadVillage(UUID id) {
        return inVillageOrder(id, () -> getProvider().loadVillage(id));
    }
    
    /**
     * Loads a village by bell location.
     * 
     * @param worldName World name
     * @param x Bell X coordinate
     * @param y Bell Y coordinate
     * @param z Bell Z coordinate
     * @return CompletableFuture with the village if found
     */
    public CompletableFuture<Optional<Village>> loadVillageByBell(String worldName, int x, int y, int z) {
        return getProvider().loadVillageByBell(worldName, x, y, z);
    }
    
    /**
     * Loads a village by chunk coordinates.
     * 
     * @param worldName World name
     * @param chunkX Chunk X coordinate
     * @param chunkZ Chunk Z coordinate
     * @return CompletableFuture with the village if found
     */
    public CompletableFuture<Optional<Village>> loadVillageByChunk(String worldName, int chunkX, int chunkZ) {
        return getProvider().loadVillageByChunk(worldName, chunkX, chunkZ);
    }
    
    /**
     * Loads all villages in a world.
     * 
     * @param world The world
     * @return CompletableFuture with list of villages
     */
    public CompletableFuture<List<Village>> loadVillagesInWorld(World world) {
        return getProvider().loadVillagesInWorld(world);
    }
    
    /**
     * Loads all villages.
     * 
     * @return CompletableFuture with list of all villages
     */
    public CompletableFuture<List<Village>> loadAllVillages() {
        return getProvider().loadAllVillages();
    }
    
    /**
     * Deletes a village.
     * 
     * @param id The village UUID
     * @return CompletableFuture with true if deleted
     */
    public CompletableFuture<Boolean> deleteVillage(UUID id) {
        return inVillageOrder(id, () -> getProvider().deleteVillage(id));
    }

    /**
     * Waits until every chained save, load, or delete has been submitted and finished.
     * Must run before {@link ExecutorService#shutdown()} so a successor can still queue
     * its write. Gives up after 30 seconds, matching the executor drain. An interrupt
     * does not abandon the drain; the interrupt is reported to the caller instead.
     *
     * @return true if the wait was interrupted
     */
    private boolean drainVillageWriteOrder() {
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            villageWriteOrder.values().removeIf(CompletableFuture::isDone);
            List<CompletableFuture<Void>> pending = List.copyOf(villageWriteOrder.values());
            if (pending.isEmpty()) {
                return interrupted;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            try {
                CompletableFuture.allOf(pending.stream()
                        .map(future -> future.exceptionally(error -> null))
                        .toArray(CompletableFuture[]::new))
                    .get(remaining, TimeUnit.NANOSECONDS);
            } catch (TimeoutException ex) {
                break;
            } catch (InterruptedException ex) {
                interrupted = true;
            } catch (ExecutionException ex) {
                logWarning("Ordered village write failed while draining: " + ex.getMessage());
            }
        }
        if (!villageWriteOrder.isEmpty()) {
            logWarning("Ordered village writes did not drain within 30s; a newer snapshot may be lost");
        }
        return interrupted;
    }

    /**
     * Runs {@code operation} only after every earlier save, load, or delete of {@code id}
     * has finished. A failed earlier operation does not block the rest of the chain.
     * The removal of a finished tail happens after {@code compute} returns so the map is
     * not modified while the chain link is being installed.
     */
    private <T> CompletableFuture<T> inVillageOrder(UUID id, Supplier<CompletableFuture<T>> operation) {
        CompletableFuture<T> result = new CompletableFuture<>();
        CompletableFuture<Void> next = villageWriteOrder.compute(id, (key, previous) -> {
            CompletableFuture<Void> gate = previous == null
                ? CompletableFuture.completedFuture(null)
                : previous.exceptionally(error -> null);
            return gate.thenCompose(ignored -> startInOrder(operation, result));
        });
        next.whenComplete((value, error) -> villageWriteOrder.remove(id, next));
        return result;
    }

    private static <T> CompletableFuture<Void> startInOrder(Supplier<CompletableFuture<T>> operation,
                                                            CompletableFuture<T> result) {
        CompletableFuture<T> operationFuture;
        try {
            operationFuture = operation.get();
        } catch (Throwable thrown) {
            result.completeExceptionally(thrown);
            return CompletableFuture.completedFuture(null);
        }
        if (operationFuture == null) {
            result.completeExceptionally(new IllegalStateException("Storage operation returned no future"));
            return CompletableFuture.completedFuture(null);
        }
        return operationFuture.whenComplete((value, error) -> {
            if (error != null) {
                result.completeExceptionally(error);
            } else {
                result.complete(value);
            }
        }).thenApply(value -> null);
    }
    
    /**
     * Gets the total village count.
     * 
     * @return CompletableFuture with the count
     */
    public CompletableFuture<Integer> getVillageCount() {
        return getProvider().getVillageCount();
    }
    
    /**
     * Finds a village at a location.
     * 
     * @param worldName World name
     * @param x X coordinate
     * @param y Y coordinate
     * @param z Z coordinate
     * @return CompletableFuture with the village if found
     */
    public CompletableFuture<Optional<Village>> findVillageAt(String worldName, int x, int y, int z) {
        return getProvider().findVillageAt(worldName, x, y, z);
    }
    
    // ==================== Migration Operations ====================
    
    /**
     * Migrates data from one storage provider to another.
     * 
     * @param fromType Source storage type
     * @param toType Target storage type
     * @return CompletableFuture with the count of migrated villages
     */
    public CompletableFuture<Integer> migrateData(StorageType fromType, StorageType toType) {
        if (fromType == toType) {
            return CompletableFuture.completedFuture(0);
        }
        
        logInfo("Starting migration from " + fromType + " to " + toType);
        
        StorageProvider source = createProvider(fromType);
        StorageProvider target = createProvider(toType);
        
        return source.initialize()
            .thenCompose(v -> target.initialize())
            .thenCompose(v -> source.exportAll())
            .thenCompose(villages -> {
                logInfo("Exporting " + villages.size() + " villages for migration");
                return target.importAll(villages, true);
            })
            .thenCompose(count -> {
                logInfo("Migration complete: " + count + " villages migrated");
                return source.shutdown()
                    .thenCompose(v -> target.shutdown())
                    .thenApply(v -> count);
            })
            .exceptionally(ex -> {
                logSevere("Migration failed", ex);
                throw new StorageException("Migration failed", ex);
            });
    }
    
    /**
     * Creates a backup of the current storage.
     * 
     * @param backupPath Path for the backup
     * @return CompletableFuture that completes when backup is done
     */
    public CompletableFuture<Void> backup(String backupPath) {
        return getProvider().backup(backupPath);
    }
    
    // ==================== Logging Helpers ====================
    
    private void logInfo(String message) {
        if (logger != null) {
            logger.info(message);
        } else {
            plugin.getLogger().info(message);
        }
    }
    
    private void logWarning(String message) {
        if (logger != null) {
            logger.warning(message);
        } else {
            plugin.getLogger().warning(message);
        }
    }
    
    private void logSevere(String message, Throwable ex) {
        if (logger != null) {
            logger.severe(message, ex);
        } else {
            plugin.getLogger().severe(message + ": " + ex.getMessage());
        }
    }
    
    /**
     * Logs a debug message for storage operations.
     * 
     * @param message The message to log
     */
    public void logDebug(String message) {
        if (logger != null) {
            logger.debugStorage(message);
        }
    }
}
