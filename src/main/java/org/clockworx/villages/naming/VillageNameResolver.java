package org.clockworx.villages.naming;

import org.bukkit.Bukkit;
import org.clockworx.villages.VillagesPlugin;
import org.clockworx.villages.config.ConfigManager;
import org.clockworx.villages.model.Village;
import org.clockworx.villages.model.VillageBoundary;
import org.clockworx.villages.util.LogCategory;
import org.clockworx.villages.util.PluginLogger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Resolves the name a village should show to players and to VillagesAPI.
 *
 * <p>Resolution order:
 * <ol>
 *   <li>An explicit name set with {@code /village name} always wins.</li>
 *   <li>Otherwise, if WorldGuard naming is on and a region contains the
 *       village, the derived district name is used. A lone village in
 *       {@code westeros} becomes {@code Westeros Village}. Two villages in
 *       that region become {@code Westeros North Village} and
 *       {@code Westeros South Village}.</li>
 *   <li>Otherwise the stored generated name is used.</li>
 * </ol>
 *
 * <p>The nested-region rule still picks the naming region: highest parent
 * depth, then highest priority, then smallest volume. Derived names are not
 * written to storage, so adding or removing a village in a region re-derives
 * every non-explicit name in that region on the next lookup.
 *
 * <p>Lookups query the bell first and the village center second. Results are
 * cached per village until the TTL expires, the village catalog changes, or
 * config is reloaded. WorldGuard has no stable Bukkit event for
 * {@code /rg redefine}, so the TTL is what picks up runtime region edits.
 */
public final class VillageNameResolver {

    private final VillagesPlugin plugin;
    private final PluginLogger logger;
    private final ConcurrentHashMap<UUID, CacheEntry> cache = new ConcurrentHashMap<>();
    private final AtomicReference<List<Village>> villageIndex = new AtomicReference<>(List.of());
    private final AtomicLong indexGeneration = new AtomicLong();
    private final AtomicLong mutationSeq = new AtomicLong();
    private final Map<UUID, CatalogMutation> overlay = new LinkedHashMap<>();
    private volatile boolean indexReady;

    private volatile ContainingRegionLookup lookup;
    private volatile boolean featureEnabled;
    private volatile boolean bellHoverEnabled;
    private volatile RegionDisplayNames.Style displayStyle;
    private volatile Map<String, String> displayOverrides;
    private volatile long cacheTtlMillis;

    /**
     * Creates a resolver. Call {@link #reload()} after config is available.
     *
     * @param plugin Villages plugin instance
     */
    public VillageNameResolver(VillagesPlugin plugin) {
        this.plugin = plugin;
        this.logger = plugin.getPluginLogger();
        this.displayStyle = RegionDisplayNames.Style.TITLE_CASE;
        this.displayOverrides = Map.of();
        this.cacheTtlMillis = 30_000L;
        this.featureEnabled = true;
        this.bellHoverEnabled = true;
    }

    /**
     * Reloads config, reconnects WorldGuard if needed, and drops cached names.
     */
    public void reload() {
        ConfigManager config = plugin.getConfigManager();
        this.featureEnabled = config == null || config.isWorldGuardNamingEnabled();
        this.bellHoverEnabled = config == null || config.isBellHoverNameEnabled();
        this.displayStyle = config == null
                ? RegionDisplayNames.Style.TITLE_CASE
                : RegionDisplayNames.Style.fromConfig(config.getWorldGuardNameDisplayStyle());
        this.displayOverrides = config == null ? Map.of() : config.getWorldGuardDisplayNames();
        int ttlSeconds = config == null ? 30 : config.getWorldGuardNameCacheTtlSeconds();
        this.cacheTtlMillis = Math.max(1, ttlSeconds) * 1000L;
        this.lookup = createLookup();
        this.cache.clear();
        if (logger != null) {
            boolean worldGuard = lookup != null && lookup.isAvailable();
            logger.info(LogCategory.GENERAL, "Village name resolver: worldguard-naming="
                    + featureEnabled + ", worldguard=" + (worldGuard ? "present" : "absent")
                    + ", cache-ttl=" + ttlSeconds + "s");
        }
    }

    /**
     * Instantiates the WorldGuard lookup only when that plugin is loaded, so
     * servers without WorldGuard never load its classes through this resolver.
     *
     * @return lookup, or {@code null} when WorldGuard is absent or naming is off
     */
    private ContainingRegionLookup createLookup() {
        if (!featureEnabled) {
            return null;
        }
        if (Bukkit.getPluginManager().getPlugin("WorldGuard") == null) {
            return null;
        }
        try {
            WorldGuardRegionLookup worldGuardLookup = new WorldGuardRegionLookup(plugin);
            return worldGuardLookup.isAvailable() ? worldGuardLookup : null;
        } catch (Throwable t) {
            if (logger != null) {
                logger.warning(LogCategory.REGION, "WorldGuard naming is unavailable: " + t.getMessage());
            }
            return null;
        }
    }

    /**
     * Starts a catalog load. The returned generation must be passed to
     * {@link #updateVillageIndex(List, long)} so a slower earlier load cannot
     * replace a newer catalog.
     *
     * @return generation token for this load
     */
    public long beginIndexLoad() {
        return indexGeneration.incrementAndGet();
    }

    /**
     * Sequence captured when a catalog load starts. Mutations after this point
     * are reapplied when the load finishes so a create cannot disappear.
     *
     * @return current mutation sequence
     */
    public long mutationSeq() {
        return mutationSeq.get();
    }

    /**
     * Replaces the village catalog used to count siblings in a naming region.
     * Called after the VillagesAPI cache refresh and after village create/delete.
     *
     * @param villages current villages; snapshots are stored as given
     */
    public void updateVillageIndex(List<Village> villages) {
        updateVillageIndex(villages, beginIndexLoad(), 0L);
    }

    /**
     * Replaces the catalog when {@code generation} is still the newest load.
     *
     * @param villages current villages
     * @param generation token from {@link #beginIndexLoad()}
     * @return {@code true} when this load became the catalog
     */
    public synchronized boolean updateVillageIndex(List<Village> villages, long generation) {
        return updateVillageIndex(villages, generation, 0L);
    }

    /**
     * Replaces the catalog when {@code generation} is still the newest load.
     * Overlay mutations newer than {@code startedAtSeq} are applied on top of
     * the storage snapshot.
     *
     * @param villages current villages
     * @param generation token from {@link #beginIndexLoad()}
     * @param startedAtSeq {@link #mutationSeq()} captured when the load started
     * @return {@code true} when this load became the catalog
     */
    public synchronized boolean updateVillageIndex(List<Village> villages, long generation, long startedAtSeq) {
        if (generation != indexGeneration.get()) {
            return false;
        }
        Map<UUID, Village> merged = new LinkedHashMap<>();
        if (villages != null) {
            for (Village village : villages) {
                if (village != null && village.getId() != null) {
                    merged.put(village.getId(), village);
                }
            }
        }
        overlay.entrySet().removeIf(entry -> entry.getValue().seq <= startedAtSeq);
        for (Map.Entry<UUID, CatalogMutation> pending : overlay.entrySet()) {
            if (pending.getValue().village == null) {
                merged.remove(pending.getKey());
            } else {
                merged.put(pending.getKey(), pending.getValue().village);
            }
        }
        villageIndex.set(List.copyOf(merged.values()));
        indexReady = true;
        cache.clear();
        plugin.onVillageNameIndexUpdated();
        return true;
    }

    /**
     * Marks the catalog ready after a failed first load so sign placement is
     * not blocked forever. Pending creates still apply.
     */
    public synchronized void markIndexReady() {
        if (indexReady) {
            return;
        }
        updateVillageIndex(villageIndex.get(), beginIndexLoad());
    }

    /**
     * @return {@code true} after the first catalog load or a failed-load fallback
     */
    public boolean isIndexReady() {
        return indexReady;
    }

    /**
     * Inserts or replaces one village in the catalog immediately.
     *
     * <p>Village create uses this so a second village in the same region is
     * visible before the next VillagesAPI refresh. If the first catalog load
     * has not finished, the village is held and merged when that load lands.
     *
     * @param village live or snapshot village
     */
    public synchronized void upsertVillage(Village village) {
        if (village == null || village.getId() == null) {
            return;
        }
        Village snapshot = village.snapshot();
        overlay.put(snapshot.getId(), new CatalogMutation(snapshot, mutationSeq.incrementAndGet()));
        if (!indexReady) {
            return;
        }
        Map<UUID, Village> merged = indexMap();
        merged.put(snapshot.getId(), snapshot);
        villageIndex.set(List.copyOf(merged.values()));
        cache.clear();
        plugin.onVillageNameIndexUpdated();
    }

    /**
     * Drops one village from the catalog after a delete so remaining siblings
     * can lose a direction word on the next lookup.
     *
     * @param villageId village UUID
     */
    public synchronized void removeVillage(UUID villageId) {
        if (villageId == null) {
            return;
        }
        overlay.put(villageId, new CatalogMutation(null, mutationSeq.incrementAndGet()));
        if (!indexReady) {
            return;
        }
        Map<UUID, Village> merged = indexMap();
        merged.remove(villageId);
        villageIndex.set(List.copyOf(merged.values()));
        cache.remove(villageId);
        cache.clear();
        plugin.onVillageNameIndexUpdated();
    }

    /**
     * One catalog change that must survive an in-flight storage load.
     *
     * @param village snapshot to keep, or {@code null} when the village was deleted
     * @param seq mutation sequence assigned at upsert/remove time
     */
    private record CatalogMutation(Village village, long seq) {
    }

    /**
     * @return a mutable copy of the current catalog keyed by village id
     */
    private Map<UUID, Village> indexMap() {
        Map<UUID, Village> merged = new LinkedHashMap<>();
        for (Village village : villageIndex.get()) {
            if (village != null && village.getId() != null) {
                merged.put(village.getId(), village);
            }
        }
        return merged;
    }

    /**
     * Villages currently used for sibling direction names.
     *
     * @return catalog snapshot
     */
    public List<Village> indexedVillages() {
        return villageIndex.get();
    }

    /**
     * @return {@code true} when bell hover / custom names should be written
     */
    public boolean isBellHoverEnabled() {
        return bellHoverEnabled;
    }

    /**
     * Resolved name used on signs, BlueMap, greetings, and VillagesAPI.
     *
     * @param village village to name
     * @return resolved name, or {@code null} when the village is unnamed and
     *         no WorldGuard region applies
     */
    public String resolveName(Village village) {
        if (village == null) {
            return null;
        }
        if (village.hasExplicitName()) {
            return village.getName();
        }
        String derived = resolveDerivedName(village);
        if (derived != null && !derived.isBlank()) {
            return derived;
        }
        if (village.needsGeneratedName()) {
            return null;
        }
        return village.getName();
    }

    /**
     * Display name that never returns {@code null}: resolved name, otherwise
     * the stored name, otherwise the shortened UUID.
     *
     * @param village village to name
     * @return display-friendly name
     */
    public String resolveDisplayName(Village village) {
        if (village == null) {
            return "";
        }
        String resolved = resolveName(village);
        if (resolved != null && !resolved.isBlank()) {
            return resolved;
        }
        return village.getDisplayName();
    }

    /**
     * Looks up the derived WorldGuard name for a village, using the cache.
     *
     * @param village village whose bell / center should be queried
     * @return derived name, or {@code null} when no region applies
     */
    public String resolveDerivedName(Village village) {
        if (!featureEnabled || village == null || village.getId() == null) {
            return null;
        }
        ContainingRegionLookup regionLookup = this.lookup;
        if (regionLookup == null || !regionLookup.isAvailable()) {
            return null;
        }
        CacheEntry cached = cache.get(village.getId());
        long now = System.currentTimeMillis();
        if (cached != null && cached.matches(village) && cached.expiresAtMillis > now) {
            return cached.displayName;
        }
        RegionCandidate winner = selectWinner(village, regionLookup);
        String displayName = winner == null ? null : deriveName(village, winner, regionLookup);
        cache.put(village.getId(), CacheEntry.from(village, displayName, now + cacheTtlMillis));
        return displayName;
    }

    /**
     * Drops one village from the cache after a delete or a boundary change.
     *
     * @param villageId village UUID
     */
    public void invalidate(UUID villageId) {
        if (villageId != null) {
            cache.remove(villageId);
        }
    }

    /**
     * Drops every cached resolved name.
     */
    public void invalidateAll() {
        cache.clear();
    }

    /**
     * Builds {@code Region Village} or {@code Region Direction Village} from
     * every indexed village that shares {@code winner}'s region id.
     *
     * @param village village being named
     * @param winner naming region for {@code village}
     * @param regionLookup WorldGuard lookup used to classify siblings
     * @return derived name
     */
    private String deriveName(Village village, RegionCandidate winner, ContainingRegionLookup regionLookup) {
        String regionDisplay = RegionDisplayNames.format(winner.id(), displayStyle, displayOverrides);
        if (regionDisplay == null || regionDisplay.isBlank()) {
            return null;
        }
        List<VillageDirectionNamer.VillagePoint> siblings = new ArrayList<>();
        boolean includedSelf = false;
        for (Village other : villageIndex.get()) {
            if (other == null || other.getId() == null) {
                continue;
            }
            if (!village.getWorldName().equals(other.getWorldName())) {
                continue;
            }
            RegionCandidate otherWinner = selectWinner(other, regionLookup);
            if (otherWinner == null || !winner.id().equals(otherWinner.id())) {
                continue;
            }
            siblings.add(new VillageDirectionNamer.VillagePoint(other.getId(), other.getBellX(), other.getBellZ()));
            if (other.getId().equals(village.getId())) {
                includedSelf = true;
            }
        }
        if (!includedSelf) {
            siblings.add(new VillageDirectionNamer.VillagePoint(village.getId(), village.getBellX(), village.getBellZ()));
        }
        Map<UUID, String> names = VillageDirectionNamer.assignNames(
                regionDisplay, siblings, winner.centerX(), winner.centerZ());
        String derived = names.get(village.getId());
        if (derived != null) {
            return derived;
        }
        return regionDisplay + " Village";
    }

    /**
     * Queries the bell and, when a boundary exists, the village center, then
     * keeps the better winning region.
     *
     * @param village village to query
     * @param regionLookup WorldGuard lookup
     * @return winning region, or {@code null}
     */
    private RegionCandidate selectWinner(Village village, ContainingRegionLookup regionLookup) {
        RegionCandidate bellWinner = RegionContainmentSelector.select(
                regionLookup.findContaining(
                        village.getWorldName(),
                        village.getBellX(),
                        village.getBellY(),
                        village.getBellZ()));
        VillageBoundary boundary = village.getBoundary();
        if (boundary == null) {
            return bellWinner;
        }
        int centerX = boundary.getCenterX();
        int centerY = boundary.getCenterY();
        int centerZ = boundary.getCenterZ();
        if (centerX == village.getBellX() && centerY == village.getBellY() && centerZ == village.getBellZ()) {
            return bellWinner;
        }
        RegionCandidate centerWinner = RegionContainmentSelector.select(
                regionLookup.findContaining(village.getWorldName(), centerX, centerY, centerZ));
        if (bellWinner == null) {
            return centerWinner;
        }
        if (centerWinner == null) {
            return bellWinner;
        }
        return RegionContainmentSelector.isBetter(centerWinner, bellWinner) ? centerWinner : bellWinner;
    }

    /**
     * Cached resolution for one village. Coordinates are stored so a moved
     * boundary or a snapshot with a different center cannot reuse a stale name.
     */
    private static final class CacheEntry {
        private final String worldName;
        private final int bellX;
        private final int bellY;
        private final int bellZ;
        private final int centerX;
        private final int centerY;
        private final int centerZ;
        private final String displayName;
        private final long expiresAtMillis;

        private CacheEntry(String worldName, int bellX, int bellY, int bellZ,
                           int centerX, int centerY, int centerZ,
                           String displayName, long expiresAtMillis) {
            this.worldName = worldName;
            this.bellX = bellX;
            this.bellY = bellY;
            this.bellZ = bellZ;
            this.centerX = centerX;
            this.centerY = centerY;
            this.centerZ = centerZ;
            this.displayName = displayName;
            this.expiresAtMillis = expiresAtMillis;
        }

        private static CacheEntry from(Village village, String displayName, long expiresAtMillis) {
            VillageBoundary boundary = village.getBoundary();
            int centerX = boundary == null ? village.getBellX() : boundary.getCenterX();
            int centerY = boundary == null ? village.getBellY() : boundary.getCenterY();
            int centerZ = boundary == null ? village.getBellZ() : boundary.getCenterZ();
            return new CacheEntry(
                    village.getWorldName(),
                    village.getBellX(),
                    village.getBellY(),
                    village.getBellZ(),
                    centerX,
                    centerY,
                    centerZ,
                    displayName,
                    expiresAtMillis);
        }

        private boolean matches(Village village) {
            if (village == null || worldName == null || !worldName.equals(village.getWorldName())) {
                return false;
            }
            if (bellX != village.getBellX() || bellY != village.getBellY() || bellZ != village.getBellZ()) {
                return false;
            }
            VillageBoundary boundary = village.getBoundary();
            int currentCenterX = boundary == null ? village.getBellX() : boundary.getCenterX();
            int currentCenterY = boundary == null ? village.getBellY() : boundary.getCenterY();
            int currentCenterZ = boundary == null ? village.getBellZ() : boundary.getCenterZ();
            return centerX == currentCenterX && centerY == currentCenterY && centerZ == currentCenterZ;
        }
    }
}
