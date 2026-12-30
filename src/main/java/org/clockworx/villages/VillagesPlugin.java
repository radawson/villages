package org.clockworx.villages;

import dev.jorel.commandapi.CommandAPI;
import dev.jorel.commandapi.CommandAPIPaperConfig;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.clockworx.villages.api.VillagesAPI;
import org.clockworx.villages.api.VillagesApiService;
import org.clockworx.villages.boundary.VillageBoundaryCalculator;
import org.clockworx.villages.commands.VillageCommands;
import org.clockworx.villages.config.ConfigManager;
import org.clockworx.villages.detection.EntranceDetector;
import org.clockworx.villages.detection.EntranceMarker;
import org.clockworx.villages.listeners.BellHoverListener;
import org.clockworx.villages.listeners.VillageChunkListener;
import org.clockworx.villages.managers.SignManager;
import org.clockworx.villages.managers.VillageManager;
import org.clockworx.villages.integration.BlueMapIntegration;
import org.clockworx.villages.model.Village;
import org.clockworx.villages.naming.TerrainFeatureDetector;
import org.clockworx.villages.naming.VillageNameGenerator;
import org.clockworx.villages.naming.VillageNameResolver;
import org.clockworx.villages.regions.RegionManager;
import org.clockworx.villages.signs.WelcomeSignPlacer;
import org.clockworx.villages.storage.StorageManager;
import org.clockworx.villages.tasks.VillageRecheckTask;
import org.clockworx.villages.util.LogCategory;
import org.clockworx.villages.util.PluginLogger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Main plugin class for the Villages plugin.
 * 
 * This plugin provides comprehensive village management for Minecraft servers:
 * - Automatic village detection using Minecraft's native POI system
 * - Accurate boundary calculation based on beds, bells, and job sites
 * - Multiple storage backends (YAML, SQLite, MySQL)
 * - Region plugin integration (WorldGuard, RegionGuard)
 * - Entrance detection and welcome signs
 * - Village leadership (mayors and councils)
 * - Hero of the Village tracking
 * 
 * @author Clockworx
 * @version {$version}
 */
public class VillagesPlugin extends JavaPlugin {
    
    // Configuration
    private ConfigManager configManager;
    private PluginLogger pluginLogger;
    
    /**
     * Sets the ConfigManager (called by bootstrapper).
     * 
     * @param configManager The ConfigManager instance
     */
    public void setConfigManager(ConfigManager configManager) {
        this.configManager = configManager;
    }
    
    /**
     * Sets the PluginLogger (called by bootstrapper).
     * 
     * @param pluginLogger The PluginLogger instance
     */
    public void setPluginLogger(PluginLogger pluginLogger) {
        this.pluginLogger = pluginLogger;
    }
    
    // Core managers
    private StorageManager storageManager;
    private VillageManager villageManager;
    private SignManager signManager;
    private RegionManager regionManager;
    
    // Detection components
    private VillageBoundaryCalculator boundaryCalculator;
    private EntranceDetector entranceDetector;
    private EntranceMarker entranceMarker;
    private WelcomeSignPlacer welcomeSignPlacer;
    
    // Naming components
    private TerrainFeatureDetector terrainFeatureDetector;
    private VillageNameGenerator nameGenerator;
    private VillageNameResolver villageNameResolver;
    /** Last resolved display name written to signs, welcome signs, and BlueMap. */
    private final Map<UUID, String> publishedVillageNames = new ConcurrentHashMap<>();
    /** Sign placement and similar work waiting for the first village catalog load. */
    private final List<Runnable> villageNameIndexWaiters = new CopyOnWriteArrayList<>();
    
    // Listeners
    private VillageChunkListener chunkListener;
    private BellHoverListener bellHoverListener;
    
    // Tasks
    private VillageRecheckTask recheckTask;
    private int recheckTaskId = -1;
    
    // Integrations
    private BlueMapIntegration blueMapIntegration;

    /** Public lookup API registered with Bukkit's ServicesManager. */
    private VillagesApiService villagesApi;
    
    /**
     * Called when the plugin is loaded (before onEnable).
     * CommandAPI requires initialization in onLoad() before commands can be registered.
     */
    @Override
    public void onLoad() {
        // Initialize CommandAPI with Paper configuration
        // This must be called before registering any commands
        CommandAPI.onLoad(new CommandAPIPaperConfig(this));
    }
    
    /**
     * Called when the plugin is enabled.
     * Initializes configuration, managers, listeners, and commands.
     */
    @Override
    public void onEnable() {
        // ===== Phase 1: Configuration =====
        // Save default config.yml if it doesn't exist
        saveDefaultConfig();
        
        // ConfigManager and PluginLogger are already initialized by the bootstrapper
        // If they weren't (e.g., if bootstrapper wasn't used), create them here as fallback
        if (configManager == null) {
            this.configManager = new ConfigManager(this);
        }
        if (pluginLogger == null) {
            this.pluginLogger = new PluginLogger(this, configManager);
            configManager.setLogger(pluginLogger);
        }
        
        pluginLogger.info("Initializing Villages plugin...");
        pluginLogger.debug(LogCategory.GENERAL, "Debug logging enabled: " + configManager.getDebugStatus());
        
        // ===== Phase 2: Storage =====
        // Initialize storage manager (SQLite, MySQL, or YAML based on config)
        this.storageManager = new StorageManager(this);
        try {
            storageManager.initialize().join();
            pluginLogger.info("Storage initialized: " + storageManager.getActiveType().name());
        } catch (Exception e) {
            pluginLogger.severe("Failed to initialize storage manager", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        
        // ===== Phase 3: Detection Components =====
        // Initialize boundary calculator (required by VillageManager)
        this.boundaryCalculator = new VillageBoundaryCalculator(this);
        pluginLogger.debug(LogCategory.BOUNDARY, "Boundary calculator ready");
        
        // Initialize entrance detection
        this.entranceDetector = new EntranceDetector(this);
        this.entranceMarker = new EntranceMarker(this);
        pluginLogger.debug(LogCategory.ENTRANCE, "Entrance detection ready");
        
        // Initialize welcome sign placer
        this.welcomeSignPlacer = new WelcomeSignPlacer(this);
        pluginLogger.debug(LogCategory.GENERAL, "Welcome sign placer ready");
        
        // Initialize terrain feature detector and name generator
        this.terrainFeatureDetector = new TerrainFeatureDetector(pluginLogger);
        this.nameGenerator = new VillageNameGenerator(this, terrainFeatureDetector);
        pluginLogger.debug(LogCategory.GENERAL, "Village name generator ready");
        this.villageNameResolver = new VillageNameResolver(this);
        this.villageNameResolver.reload();
        
        // ===== Phase 4: Core Managers =====
        // Initialize VillageManager with storage and boundary calculator
        this.villageManager = new VillageManager(this, storageManager, boundaryCalculator);
        // Set name generator in village manager
        villageManager.setNameGenerator(nameGenerator);
        this.signManager = new SignManager(this);

        // Publish a thread-safe location API for plugins such as HyperConomy.
        // Register only after the first cache load so early lookups do not see
        // an empty village list and report every block as outside every village.
        this.villagesApi = new VillagesApiService(this);
        this.villagesApi.start(() -> getServer().getScheduler().runTask(this, () -> {
            if (villagesApi == null || !isEnabled()) {
                return;
            }
            getServer().getServicesManager().register(VillagesAPI.class, villagesApi, this, ServicePriority.Normal);
            pluginLogger.info("VillagesAPI registered for location lookups");
        }));
        
        // Initialize region manager
        this.regionManager = new RegionManager(this);
        try {
            regionManager.initialize().join();
            pluginLogger.info("Region manager initialized: " + regionManager.getProviderName());
        } catch (Exception e) {
            pluginLogger.warning("Failed to initialize region manager: " + e.getMessage());
        }
        
        // Initialize BlueMap integration (soft dependency)
        // Note: BlueMap may load after Villages, so we use delayed initialization
        this.blueMapIntegration = new BlueMapIntegration(this);
        initializeBlueMapIntegration();
        
        // ===== Phase 5: Event Listeners =====
        this.chunkListener = new VillageChunkListener(villageManager, signManager, this);
        getServer().getPluginManager().registerEvents(chunkListener, this);
        this.bellHoverListener = new BellHoverListener(this, villageManager);
        getServer().getPluginManager().registerEvents(bellHoverListener, this);
        bellHoverListener.start();
        
        // Register plugin enable listener for BlueMap (in case it loads after us)
        VillagesPlugin pluginInstance = this;
        getServer().getPluginManager().registerEvents(new org.bukkit.event.Listener() {
            @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.MONITOR)
            public void onPluginEnable(org.bukkit.event.server.PluginEnableEvent event) {
                if (event.getPlugin().getName().equals("BlueMap") && blueMapIntegration != null && !blueMapIntegration.isEnabled()) {
                    pluginLogger.debug(LogCategory.GENERAL, "BlueMap plugin enabled, attempting to initialize integration");
                    getServer().getScheduler().runTaskLater(pluginInstance, () -> {
                        if (blueMapIntegration.initialize()) {
                            pluginLogger.info(LogCategory.GENERAL, "BlueMap integration enabled (delayed initialization)");
                        }
                    }, 20L); // Wait 1 second for BlueMap to fully initialize
                }
            }
        }, this);
        
        pluginLogger.debug(LogCategory.GENERAL, "Event listeners registered");
        
        // ===== Phase 5.5: Scheduled Tasks =====
        // Start periodic village recheck task if interval is configured
        int recheckInterval = configManager.getRecalculateInterval();
        if (recheckInterval > 0) {
            this.recheckTask = new VillageRecheckTask(this, villageManager, signManager, storageManager, nameGenerator);
            this.recheckTaskId = recheckTask.runTaskTimer(this, recheckInterval, recheckInterval).getTaskId();
            pluginLogger.info("Periodic village recheck enabled (interval: " + recheckInterval + " ticks = " + 
                (recheckInterval / 20) + " seconds)");
        } else {
            pluginLogger.debug(LogCategory.GENERAL, "Periodic village recheck disabled (interval: 0)");
        }
        
        // ===== Phase 6: Commands =====
        CommandAPI.onEnable();
        
        // Register the VillageCommands
        VillageCommands commands = new VillageCommands(
            this,
            storageManager,
            regionManager,
            boundaryCalculator,
            entranceDetector,
            entranceMarker,
            welcomeSignPlacer,
            signManager
        );
        commands.register();
        pluginLogger.debug(LogCategory.COMMAND, "Commands registered");
        
        // ===== Startup Complete =====
        pluginLogger.info("Villages plugin v" + getPluginMeta().getVersion() + " enabled successfully!");
        pluginLogger.info("Storage: " + storageManager.getActiveType().name() + 
                         " | Regions: " + regionManager.getProviderName());
        
        if (configManager.isDebugEnabled()) {
            pluginLogger.info("Debug mode is ENABLED - " + configManager.getDebugStatus());
        }
    }
    
    /**
     * Called when the plugin is disabled.
     * Performs cleanup and saves data.
     */
    @Override
    public void onDisable() {
        if (pluginLogger != null) {
            pluginLogger.info("Disabling Villages plugin...");
        }
        
        if (bellHoverListener != null) {
            bellHoverListener.stop();
            bellHoverListener = null;
        }

        if (villagesApi != null) {
            getServer().getServicesManager().unregister(VillagesAPI.class, villagesApi);
            villagesApi.stop();
            villagesApi = null;
        }
        villageNameIndexWaiters.clear();
        publishedVillageNames.clear();

        // Shutdown storage manager
        if (storageManager != null) {
            try {
                storageManager.shutdown().join();
                if (pluginLogger != null) {
                    pluginLogger.info("Storage manager shut down successfully");
                }
            } catch (Exception e) {
                if (pluginLogger != null) {
                    pluginLogger.severe("Error shutting down storage manager", e);
                }
            }
        }
        
        // Shutdown region manager
        if (regionManager != null) {
            try {
                regionManager.shutdown().join();
                if (pluginLogger != null) {
                    pluginLogger.debug(LogCategory.REGION, "Region manager shut down");
                }
            } catch (Exception e) {
                if (pluginLogger != null) {
                    pluginLogger.warning("Error shutting down region manager: " + e.getMessage());
                }
            }
        }
        
        // Cancel scheduled tasks
        if (recheckTaskId != -1) {
            getServer().getScheduler().cancelTask(recheckTaskId);
            recheckTaskId = -1;
            if (pluginLogger != null) {
                pluginLogger.debug(LogCategory.GENERAL, "Village recheck task cancelled");
            }
        }
        
        // Shutdown BlueMap integration
        if (blueMapIntegration != null) {
            blueMapIntegration.shutdown();
        }
        
        // Unregister CommandAPI commands
        CommandAPI.onDisable();
        
        if (pluginLogger != null) {
            pluginLogger.info("Villages plugin disabled.");
            // Shutdown file logging - must be last to capture all log messages
            pluginLogger.shutdown();
        }
    }
    
    /**
     * Reloads the plugin configuration.
     * Called by /village reload command.
     */
    public void reloadPluginConfig() {
        reloadConfig();
        configManager.reload();
        
        // Reload component configurations
        if (entranceDetector != null) {
            entranceDetector.reload();
        }
        if (entranceMarker != null) {
            entranceMarker.reload();
        }
        if (welcomeSignPlacer != null) {
            welcomeSignPlacer.reload();
        }
        if (nameGenerator != null) {
            nameGenerator.reload();
        }
        if (villageNameResolver != null) {
            villageNameResolver.reload();
        }
        if (blueMapIntegration != null) {
            blueMapIntegration.reload();
        }
        
        if (pluginLogger != null) {
            pluginLogger.info("Configuration reloaded");
        }
    }
    
    // ==================== Getters ====================
    
    /**
     * Gets the ConfigManager instance.
     * 
     * @return The ConfigManager
     */
    public ConfigManager getConfigManager() {
        return configManager;
    }
    
    /**
     * Gets the PluginLogger instance.
     * 
     * @return The PluginLogger
     */
    public PluginLogger getPluginLogger() {
        return pluginLogger;
    }
    
    /**
     * Gets the VillageManager instance.
     * 
     * @return The VillageManager
     */
    public VillageManager getVillageManager() {
        return villageManager;
    }

    /**
     * Gets the public location API, or {@code null} before enable completes.
     *
     * @return the Villages API service
     */
    public VillagesAPI getVillagesAPI() {
        return villagesApi;
    }

    /**
     * Gets the VillageNameGenerator instance.
     *
     * @return The VillageNameGenerator
     */
    public VillageNameGenerator getNameGenerator() {
        return nameGenerator;
    }

    /**
     * Gets the resolver that overlays WorldGuard district names on generated names.
     *
     * @return the village name resolver, or {@code null} before enable
     */
    public VillageNameResolver getVillageNameResolver() {
        return villageNameResolver;
    }

    /**
     * Resolved name for signs, API, and hover text. Explicit player names win.
     *
     * @param village village to name
     * @return resolved name, or {@code null} when unnamed
     */
    public String resolveVillageName(Village village) {
        if (villageNameResolver == null) {
            return village == null || village.needsGeneratedName() ? null : village.getName();
        }
        return villageNameResolver.resolveName(village);
    }

    /**
     * Display name that falls back to the shortened UUID.
     *
     * @param village village to name
     * @return display-friendly name
     */
    public String resolveVillageDisplayName(Village village) {
        if (villageNameResolver == null) {
            return village == null ? "" : village.getDisplayName();
        }
        return villageNameResolver.resolveDisplayName(village);
    }

    /**
     * Drops a cached derived name after a rename, delete, or boundary change.
     *
     * @param villageId village UUID
     */
    public void invalidateVillageName(java.util.UUID villageId) {
        if (villageNameResolver != null) {
            villageNameResolver.invalidate(villageId);
        }
        if (villagesApi != null) {
            villagesApi.refresh();
        }
    }

    /**
     * Runs {@code action} once the sibling catalog used for direction names is
     * ready. Chunk-load sign placement uses this so the first write already
     * sees every village in the region.
     *
     * @param action work that reads resolved village names
     */
    public void whenVillageNameIndexReady(Runnable action) {
        if (action == null) {
            return;
        }
        if (villageNameResolver != null && villageNameResolver.isIndexReady()) {
            action.run();
            return;
        }
        synchronized (villageNameIndexWaiters) {
            if (villageNameResolver != null && villageNameResolver.isIndexReady()) {
                action.run();
                return;
            }
            villageNameIndexWaiters.add(action);
        }
    }

    /**
     * Called after the naming catalog changes. Rewrites stored displays whose
     * derived names changed, and releases waiters from the first load.
     */
    public void onVillageNameIndexUpdated() {
        Runnable work = () -> {
            flushVillageNameIndexWaiters();
            refreshChangedVillageNameDisplays();
        };
        if (getServer().isPrimaryThread()) {
            work.run();
        } else {
            getServer().getScheduler().runTask(this, work);
        }
    }

    /**
     * Runs queued catalog waiters on the main thread.
     */
    private void flushVillageNameIndexWaiters() {
        List<Runnable> waiters;
        synchronized (villageNameIndexWaiters) {
            if (villageNameIndexWaiters.isEmpty()) {
                return;
            }
            waiters = new ArrayList<>(villageNameIndexWaiters);
            villageNameIndexWaiters.clear();
        }
        for (Runnable waiter : waiters) {
            try {
                waiter.run();
            } catch (RuntimeException error) {
                if (pluginLogger != null) {
                    pluginLogger.warning(LogCategory.GENERAL,
                            "Village name catalog waiter failed: " + error.getMessage());
                }
            }
        }
    }

    /**
     * Updates bell signs, welcome signs, and BlueMap labels when a derived
     * name changes because a village was added, removed, or renamed.
     */
    private void refreshChangedVillageNameDisplays() {
        if (villageNameResolver == null) {
            return;
        }
        for (Village village : villageNameResolver.indexedVillages()) {
            if (village == null || village.getId() == null) {
                continue;
            }
            String displayName = resolveVillageDisplayName(village);
            String previous = publishedVillageNames.put(village.getId(), displayName);
            if (displayName.equals(previous)) {
                continue;
            }
            refreshVillageNameDisplays(village, displayName);
        }
        publishedVillageNames.keySet().removeIf(id -> villageNameResolver.indexedVillages().stream()
                .noneMatch(village -> village != null && id.equals(village.getId())));
    }

    /**
     * Writes one village's current display name onto loaded signs and markers.
     *
     * @param village village whose public name changed
     * @param displayName resolved name to show
     */
    public void refreshVillageNameDisplays(Village village, String displayName) {
        if (village == null) {
            return;
        }
        if (welcomeSignPlacer != null) {
            welcomeSignPlacer.updateSignsAtEntrances(village);
        }
        if (signManager != null && villageManager != null && village.getWorld() != null) {
            org.bukkit.Location bellLoc = village.getBellLocation();
            if (bellLoc != null && bellLoc.getWorld() != null
                    && villageManager.isBellResident(bellLoc.getBlock())) {
                signManager.placeSignsAroundBell(bellLoc.getBlock(), village.getId(), displayName);
            }
        }
        if (blueMapIntegration != null && blueMapIntegration.isEnabled()) {
            blueMapIntegration.getMarkerManager().updateVillageMarkers(village);
        }
    }
    
    /**
     * Gets the SignManager instance.
     * 
     * @return The SignManager
     */
    public SignManager getSignManager() {
        return signManager;
    }
    
    /**
     * Gets the StorageManager instance.
     * 
     * @return The StorageManager
     */
    public StorageManager getStorageManager() {
        return storageManager;
    }
    
    /**
     * Gets the RegionManager instance.
     * 
     * @return The RegionManager
     */
    public RegionManager getRegionManager() {
        return regionManager;
    }
    
    /**
     * Gets the VillageBoundaryCalculator instance.
     * 
     * @return The VillageBoundaryCalculator
     */
    public VillageBoundaryCalculator getBoundaryCalculator() {
        return boundaryCalculator;
    }
    
    /**
     * Gets the EntranceDetector instance.
     * 
     * @return The EntranceDetector
     */
    public EntranceDetector getEntranceDetector() {
        return entranceDetector;
    }
    
    /**
     * Gets the EntranceMarker instance.
     * 
     * @return The EntranceMarker
     */
    public EntranceMarker getEntranceMarker() {
        return entranceMarker;
    }
    
    /**
     * Gets the WelcomeSignPlacer instance.
     * 
     * @return The WelcomeSignPlacer
     */
    public WelcomeSignPlacer getWelcomeSignPlacer() {
        return welcomeSignPlacer;
    }
    
    /**
     * Gets the BlueMapIntegration instance.
     * 
     * @return The BlueMapIntegration, or null if not initialized
     */
    public BlueMapIntegration getBlueMapIntegration() {
        return blueMapIntegration;
    }
    
    /**
     * Initializes BlueMap integration with delayed retry if BlueMap isn't loaded yet.
     * This handles the case where BlueMap loads after Villages.
     */
    private void initializeBlueMapIntegration() {
        // Try immediate initialization
        if (blueMapIntegration.initialize()) {
            pluginLogger.info(LogCategory.GENERAL, "BlueMap integration enabled");
            return;
        }
        
        // If BlueMap isn't available yet, try again after a delay
        // This handles the case where BlueMap loads after Villages
        getServer().getScheduler().runTaskLater(this, () -> {
            if (!blueMapIntegration.isEnabled()) {
                pluginLogger.debug(LogCategory.GENERAL, "Retrying BlueMap integration initialization (delayed)");
                if (blueMapIntegration.initialize()) {
                    pluginLogger.info(LogCategory.GENERAL, "BlueMap integration enabled (delayed initialization)");
                } else {
                    pluginLogger.debug(LogCategory.GENERAL, "BlueMap integration not available (plugin not installed or disabled)");
                }
            }
        }, 40L); // Wait 2 seconds for BlueMap to load
    }
}
