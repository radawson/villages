package org.clockworx.villages.api;

import java.util.UUID;

/**
 * Village identity at a block, returned by {@link VillagesAPI#getVillageAt}.
 *
 * <p>The UUID is always present. The name is {@code null} when the village has
 * not been given a player-assigned or generated name, or when the stored name
 * is still the village UUID.
 */
public final class VillagePresence {

    private final UUID id;
    private final String name;

    /**
     * Creates a presence record.
     *
     * @param id village UUID
     * @param name village name, or {@code null} when unnamed
     */
    public VillagePresence(UUID id, String name) {
        this.id = id;
        this.name = name;
    }

    /**
     * @return village UUID
     */
    public UUID getId() {
        return id;
    }

    /**
     * @return village name, or {@code null} when unnamed
     */
    public String getName() {
        return name;
    }

    /**
     * @return {@code true} when a usable village name is present
     */
    public boolean hasName() {
        return name != null && !name.isBlank();
    }
}
