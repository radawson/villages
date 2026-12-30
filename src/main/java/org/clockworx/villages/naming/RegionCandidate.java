package org.clockworx.villages.naming;

/**
 * Snapshot of one WorldGuard region that contains a village query point.
 *
 * <p>The ranking and direction code uses this record so tests do not need a
 * live WorldGuard install. {@code parentDepth} is the length of the parent
 * chain ({@code getParent()} walked until {@code null}). Horizontal bounds
 * are the region's axis-aligned min/max on X and Z, used to find the region
 * center when two or more villages share the region.
 *
 * @param id region id, never {@code __global__}
 * @param parentDepth number of parents above this region; {@code 0} when it has none
 * @param priority WorldGuard priority; higher numbers win flag queries
 * @param volume block count of the region as a {@code long}; smaller usually means a tighter district
 * @param minX minimum block X of the region
 * @param minZ minimum block Z of the region
 * @param maxX maximum block X of the region
 * @param maxZ maximum block Z of the region
 */
public record RegionCandidate(
        String id,
        int parentDepth,
        int priority,
        long volume,
        int minX,
        int minZ,
        int maxX,
        int maxZ
) {

    /**
     * Horizontal center X of the region, using integer midpoint.
     *
     * @return center block X
     */
    public int centerX() {
        return (minX + maxX) / 2;
    }

    /**
     * Horizontal center Z of the region, using integer midpoint.
     *
     * @return center block Z
     */
    public int centerZ() {
        return (minZ + maxZ) / 2;
    }
}
