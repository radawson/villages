package org.clockworx.villages.naming;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.ApplicableRegionSet;
import com.sk89q.worldguard.protection.managers.RegionManager;
import com.sk89q.worldguard.protection.regions.ProtectedPolygonalRegion;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.sk89q.worldguard.protection.regions.RegionContainer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.clockworx.villages.VillagesPlugin;
import org.clockworx.villages.util.LogCategory;
import org.clockworx.villages.util.PluginLogger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * WorldGuard implementation of {@link ContainingRegionLookup}.
 *
 * <p>This class imports WorldGuard types, so it must only be loaded after the
 * WorldGuard plugin is present. Queries go through {@code RegionManager}
 * rather than the 1–2 second query cache so a rename or redefine is visible
 * as soon as Villages' own name cache expires.
 *
 * <p>Parent depth walks {@link ProtectedRegion#getParent()} with a cycle guard.
 * WorldGuard already rejects circular parents, but a defensive walk keeps a
 * corrupt region file from hanging a lookup.
 */
public final class WorldGuardRegionLookup implements ContainingRegionLookup {

    /** Maximum parent links followed when measuring nesting depth. */
    private static final int MAX_PARENT_DEPTH = 32;

    private final PluginLogger logger;
    private final boolean available;

    /**
     * Creates a lookup bound to the running plugin.
     *
     * @param plugin Villages plugin instance
     */
    public WorldGuardRegionLookup(VillagesPlugin plugin) {
        this.logger = plugin.getPluginLogger();
        this.available = checkAvailability();
    }

    @Override
    public boolean isAvailable() {
        return available;
    }

    /**
     * Confirms WorldGuard is loaded and its API classes can be resolved.
     *
     * @return {@code true} when queries can run
     */
    private boolean checkAvailability() {
        try {
            if (Bukkit.getPluginManager().getPlugin("WorldGuard") == null) {
                return false;
            }
            Class.forName("com.sk89q.worldguard.WorldGuard");
            return true;
        } catch (ClassNotFoundException | RuntimeException e) {
            return false;
        }
    }

    @Override
    public List<RegionCandidate> findContaining(String worldName, int x, int y, int z) {
        if (!available || worldName == null || worldName.isBlank()) {
            return List.of();
        }
        try {
            World world = Bukkit.getWorld(worldName);
            if (world == null) {
                return List.of();
            }
            RegionContainer container = WorldGuard.getInstance().getPlatform().getRegionContainer();
            RegionManager regions = container.get(BukkitAdapter.adapt(world));
            if (regions == null) {
                return List.of();
            }
            ApplicableRegionSet set = regions.getApplicableRegions(BlockVector3.at(x, y, z));
            if (set == null || set.isVirtual()) {
                return List.of();
            }
            List<RegionCandidate> candidates = new ArrayList<>();
            for (ProtectedRegion region : set) {
                if (region == null) {
                    continue;
                }
                var min = region.getMinimumPoint();
                var max = region.getMaximumPoint();
                long volume = namingVolume(region, min.x(), min.y(), min.z(), max.x(), max.y(), max.z());
                if (!RegionContainmentSelector.isNameableRegion(region.getId(), volume)) {
                    continue;
                }
                candidates.add(new RegionCandidate(
                        region.getId(),
                        parentDepth(region),
                        region.getPriority(),
                        volume,
                        min.x(),
                        min.z(),
                        max.x(),
                        max.z()));
            }
            return candidates;
        } catch (RuntimeException e) {
            if (logger != null) {
                logger.debug(LogCategory.REGION, "WorldGuard name lookup failed at "
                        + worldName + " " + x + "," + y + "," + z + ": " + e.getMessage());
            }
            return List.of();
        }
    }

    /**
     * Volume used for the smallest-region tie-break.
     *
     * <p>Cuboid {@code volume()} saturates at {@link Integer#MAX_VALUE}. Polygons
     * report {@code 0}. Both cases fall back to the axis-aligned box as a
     * {@code long} so large districts stay comparable and polygonal districts
     * are not dropped as empty templates.
     *
     * @param region WorldGuard region
     * @return naming volume in blocks
     */
    static long namingVolume(ProtectedRegion region, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        int reported = region.volume();
        if (reported > 0 && reported < Integer.MAX_VALUE && !(region instanceof ProtectedPolygonalRegion)) {
            return reported;
        }
        return RegionVolumes.cuboidVolume(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Counts parents above {@code region}. {@code __global__} is not treated as
     * a parent even if a region file points at it.
     *
     * @param region WorldGuard region
     * @return nesting depth, {@code 0} when the region has no parent
     */
    static int parentDepth(ProtectedRegion region) {
        int depth = 0;
        Set<String> seen = new HashSet<>();
        ProtectedRegion current = region;
        while (current != null && depth < MAX_PARENT_DEPTH) {
            String id = current.getId();
            if (id != null && !seen.add(id.toLowerCase())) {
                break;
            }
            ProtectedRegion parent = current.getParent();
            if (parent == null) {
                break;
            }
            if (RegionContainmentSelector.GLOBAL_REGION_ID.equalsIgnoreCase(parent.getId())) {
                break;
            }
            depth++;
            current = parent;
        }
        return depth;
    }
}
