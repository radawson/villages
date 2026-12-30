package org.clockworx.villages.naming;

import java.util.List;

/**
 * Looks up WorldGuard (or another) regions that contain a block.
 *
 * <p>The village name resolver depends on this interface so WorldGuard classes
 * stay behind a soft-dependency boundary. Implementations must be safe to call
 * from the server thread and from VillagesAPI lookup threads.
 */
public interface ContainingRegionLookup {

    /**
     * @return {@code true} when region queries can run
     */
    boolean isAvailable();

    /**
     * Returns every region that contains the given block, excluding regions the
     * implementation already knows are unusable as names.
     *
     * @param worldName Bukkit world name
     * @param x block X
     * @param y block Y
     * @param z block Z
     * @return candidates, possibly empty; never {@code null}
     */
    List<RegionCandidate> findContaining(String worldName, int x, int y, int z);
}
