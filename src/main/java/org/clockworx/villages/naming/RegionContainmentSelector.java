package org.clockworx.villages.naming;

import java.util.Collection;
import java.util.Locale;
import java.util.Objects;

/**
 * Picks the WorldGuard region that should name a village.
 *
 * <p>WorldGuard's {@code ApplicableRegionSet#getRegions()} returns an unordered
 * set. Flag queries use priority, then parent inheritance, but that order is
 * the wrong default for district names: a high-priority kingdom region would
 * hide a nested docks region. This selector therefore ranks candidates as:
 *
 * <ol>
 *   <li>Highest parent-chain depth (most nested child wins)</li>
 *   <li>Highest WorldGuard priority</li>
 *   <li>Smallest volume</li>
 *   <li>Lexicographically smallest region id, so ties stay stable</li>
 * </ol>
 *
 * <p>{@code __global__} and regions with volume {@code <= 0} (WorldGuard global
 * / template regions) are ignored. Regions whose id starts with {@code village_}
 * are also ignored so a protection cuboid created by this plugin cannot rename
 * the village after itself.
 */
public final class RegionContainmentSelector {

    /** WorldGuard's implicit world-wide region id. */
    public static final String GLOBAL_REGION_ID = "__global__";

    /** Prefix used by {@code RegionProvider#generateRegionId(Village)}. */
    public static final String VILLAGE_REGION_PREFIX = "village_";

    private RegionContainmentSelector() {
    }

    /**
     * Returns whether a region id should be considered as a village name source.
     *
     * @param regionId WorldGuard region id
     * @param volume region volume in blocks
     * @return {@code true} when the region may name a village
     */
    public static boolean isNameableRegion(String regionId, long volume) {
        if (regionId == null || regionId.isBlank()) {
            return false;
        }
        if (GLOBAL_REGION_ID.equalsIgnoreCase(regionId)) {
            return false;
        }
        if (volume <= 0) {
            return false;
        }
        return !regionId.toLowerCase(Locale.ROOT).startsWith(VILLAGE_REGION_PREFIX);
    }

    /**
     * Selects the best naming region from candidates that already contain the
     * query point.
     *
     * @param candidates regions containing the bell or village center
     * @return the winning candidate, or {@code null} when none are nameable
     */
    public static RegionCandidate select(Collection<RegionCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        RegionCandidate best = null;
        for (RegionCandidate candidate : candidates) {
            if (candidate == null || !isNameableRegion(candidate.id(), candidate.volume())) {
                continue;
            }
            if (best == null || isBetter(candidate, best)) {
                best = candidate;
            }
        }
        return best;
    }

    /**
     * Compares two nameable candidates with the nesting rule documented on this class.
     *
     * @param candidate region under consideration
     * @param current current best match
     * @return {@code true} when {@code candidate} should replace {@code current}
     */
    static boolean isBetter(RegionCandidate candidate, RegionCandidate current) {
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(current, "current");
        if (candidate.parentDepth() != current.parentDepth()) {
            return candidate.parentDepth() > current.parentDepth();
        }
        if (candidate.priority() != current.priority()) {
            return candidate.priority() > current.priority();
        }
        if (candidate.volume() != current.volume()) {
            return candidate.volume() < current.volume();
        }
        String candidateId = candidate.id() == null ? "" : candidate.id();
        String currentId = current.id() == null ? "" : current.id();
        return candidateId.compareTo(currentId) < 0;
    }
}
