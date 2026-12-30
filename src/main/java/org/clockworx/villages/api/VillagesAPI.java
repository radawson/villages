package org.clockworx.villages.api;

/**
 * Public lookup API for other plugins.
 *
 * <p>HyperConomy and similar plugins use this service to learn which village
 * contains a block. Implementations must be safe to call from the server
 * thread and must not block on storage I/O.
 *
 * <p>The API is registered with Bukkit's {@code ServicesManager} under this
 * interface when the Villages plugin enables.
 */
public interface VillagesAPI {

    /**
     * Returns the player-assigned or generated name of the village that
     * contains the given block, or {@code null} when the block is outside
     * every named village.
     *
     * <p>Unnamed villages are ignored so callers do not treat a UUID fragment
     * as an economy or region id. When village boundaries overlap, the first
     * matching named village in cache order is returned.
     *
     * @param worldName world name
     * @param x block X
     * @param y block Y
     * @param z block Z
     * @return village name, or {@code null} if none
     */
    String getVillageNameAt(String worldName, int x, int y, int z);

    /**
     * Returns the village identifier containing the given block.
     *
     * <p>Named villages return their name. When {@code includeUnnamed} is
     * {@code true}, an unnamed village returns its UUID so callers can still
     * key data off that village. When {@code includeUnnamed} is {@code false},
     * this matches {@link #getVillageNameAt(String, int, int, int)}.
     *
     * @param worldName world name
     * @param x block X
     * @param y block Y
     * @param z block Z
     * @param includeUnnamed whether unnamed villages should be returned
     * @return village name or UUID, or {@code null} if none
     */
    default String getVillageNameAt(String worldName, int x, int y, int z, boolean includeUnnamed) {
        if (!includeUnnamed) {
            return getVillageNameAt(worldName, x, y, z);
        }
        return getVillageNameAt(worldName, x, y, z);
    }
}
