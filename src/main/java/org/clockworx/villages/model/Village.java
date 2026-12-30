package org.clockworx.villages.model;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Represents a Minecraft village with its associated data.
 * 
 * A village is identified by a unique UUID and contains:
 * - Location of the village bell (the primary POI)
 * - Optional name assigned by players
 * - Calculated boundary information
 * - List of POIs (beds, job sites, etc.) within the village
 * - Entrance points for welcome sign placement
 * - Optional region ID if registered with WorldGuard/RegionGuard
 * - Leadership: mayor and council members
 * - Heroes who have defended the village from raids
 * 
 * This class serves as the primary data model for village persistence
 * and is used by all storage providers (YAML, SQLite, MySQL).
 * 
 * @author Clockworx
 * @since 0.2.0
 */
public class Village {
    
    /** Unique identifier for this village */
    private final UUID id;
    
    /** Name of the world containing this village */
    private final String worldName;
    
    /** Optional player-assigned or generated name for the village */
    private String name;

    /**
     * True when {@link #name} was set with {@code /village name}. Generated
     * fallback names stay non-explicit so WorldGuard can derive a district name.
     */
    private boolean nameExplicit;
    
    /** X coordinate of the village bell */
    private final int bellX;
    
    /** Y coordinate of the village bell */
    private final int bellY;
    
    /** Z coordinate of the village bell */
    private final int bellZ;
    
    /** Calculated boundary of the village */
    private VillageBoundary boundary;
    
    /** List of POIs within this village */
    private final List<VillagePoi> pois;
    
    /** List of entrance points for welcome signs */
    private final List<VillageEntrance> entrances;
    
    /** Region ID if registered with WorldGuard/RegionGuard */
    private String regionId;
    
    /** UUID of the village mayor (player who claimed leadership) */
    private UUID mayorId;
    
    /** List of council member UUIDs (players with elevated permissions) */
    private final List<UUID> councilMembers;
    
    /** List of heroes who have defended the village from raids */
    private final List<VillageHero> heroes;
    
    /** Timestamp when the village was first detected */
    private final Instant createdAt;
    
    /** Timestamp when the village was last updated */
    private Instant updatedAt;

    /**
     * Guards the fields a recheck can write while a command still holds the YAML cache
     * entry on the main thread. List copies and field updates share this lock so a
     * snapshot cannot tear an {@code ArrayList} that is being replaced.
     */
    private final Object stateLock = new Object();
    
    /**
     * Creates a new Village with the specified properties.
     * 
     * @param id Unique identifier for the village
     * @param worldName Name of the world containing the village
     * @param bellX X coordinate of the bell
     * @param bellY Y coordinate of the bell
     * @param bellZ Z coordinate of the bell
     */
    public Village(UUID id, String worldName, int bellX, int bellY, int bellZ) {
        this.id = Objects.requireNonNull(id, "Village ID cannot be null");
        this.worldName = Objects.requireNonNull(worldName, "World name cannot be null");
        this.bellX = bellX;
        this.bellY = bellY;
        this.bellZ = bellZ;
        this.pois = new ArrayList<>();
        this.entrances = new ArrayList<>();
        this.councilMembers = new ArrayList<>();
        this.heroes = new ArrayList<>();
        this.createdAt = Instant.now();
        this.updatedAt = Instant.now();
    }
    
    /**
     * Creates a new Village from a bell location.
     * Convenience constructor that extracts coordinates from a Location.
     * 
     * @param id Unique identifier for the village
     * @param bellLocation Location of the village bell
     */
    public Village(UUID id, Location bellLocation) {
        this(id,
             Objects.requireNonNull(bellLocation.getWorld(),
                 "Bell location has no world (world unloaded?)").getName(),
             bellLocation.getBlockX(),
             bellLocation.getBlockY(),
             bellLocation.getBlockZ());
    }
    
    /**
     * Full constructor for loading from storage.
     * 
     * @param id Unique identifier
     * @param worldName World name
     * @param name Village name (may be null)
     * @param bellX Bell X coordinate
     * @param bellY Bell Y coordinate
     * @param bellZ Bell Z coordinate
     * @param boundary Village boundary (may be null)
     * @param regionId Region ID (may be null)
     * @param mayorId Mayor UUID (may be null)
     * @param createdAt Creation timestamp
     * @param updatedAt Last update timestamp
     */
    public Village(UUID id, String worldName, String name, 
                   int bellX, int bellY, int bellZ,
                   VillageBoundary boundary, String regionId,
                   UUID mayorId,
                   Instant createdAt, Instant updatedAt) {
        this.id = Objects.requireNonNull(id, "Village ID cannot be null");
        this.worldName = Objects.requireNonNull(worldName, "World name cannot be null");
        this.name = name;
        this.nameExplicit = false;
        this.bellX = bellX;
        this.bellY = bellY;
        this.bellZ = bellZ;
        this.boundary = boundary;
        this.regionId = regionId;
        this.mayorId = mayorId;
        this.pois = new ArrayList<>();
        this.entrances = new ArrayList<>();
        this.councilMembers = new ArrayList<>();
        this.heroes = new ArrayList<>();
        this.createdAt = createdAt != null ? createdAt : Instant.now();
        this.updatedAt = updatedAt != null ? updatedAt : Instant.now();
    }

    /**
     * Copy constructor producing an independent snapshot. Caller must hold {@code other}'s
     * {@link #stateLock}. The four collections are copied (their elements are immutable
     * value objects). The boundary is replaced wholesale and never mutated in place, so
     * sharing that reference is safe.
     */
    private Village(Village other) {
        this.id = other.id;
        this.worldName = other.worldName;
        this.name = other.name;
        this.nameExplicit = other.nameExplicit;
        this.bellX = other.bellX;
        this.bellY = other.bellY;
        this.bellZ = other.bellZ;
        this.boundary = other.boundary;
        this.regionId = other.regionId;
        this.mayorId = other.mayorId;
        this.pois = new ArrayList<>(other.pois);
        this.entrances = new ArrayList<>(other.entrances);
        this.councilMembers = new ArrayList<>(other.councilMembers);
        this.heroes = new ArrayList<>(other.heroes);
        this.createdAt = other.createdAt;
        this.updatedAt = other.updatedAt;
    }

    /**
     * Returns an independent snapshot safe to read on another thread while this instance
     * continues to be mutated on the main thread (used before async storage writes).
     *
     * @return a copy of this village
     */
    public Village snapshot() {
        synchronized (stateLock) {
            return new Village(this);
        }
    }

    // ==================== Getters ====================
    
    /**
     * Gets the unique identifier for this village.
     * 
     * @return The village UUID
     */
    public UUID getId() {
        return id;
    }
    
    /**
     * Gets the name of the world containing this village.
     * 
     * @return The world name
     */
    public String getWorldName() {
        return worldName;
    }
    
    /**
     * Gets the Bukkit World object for this village.
     * 
     * @return The World, or null if the world is not loaded
     */
    public World getWorld() {
        return Bukkit.getWorld(worldName);
    }
    
    /**
     * Gets the player-assigned name for this village.
     * 
     * @return The village name, or null if not named
     */
    public String getName() {
        synchronized (stateLock) {
            return name;
        }
    }
    
    /**
     * Gets the display name for this village.
     * Returns the name if set, otherwise returns a shortened UUID.
     * 
     * @return A display-friendly name for the village
     */
    public String getDisplayName() {
        synchronized (stateLock) {
            if (name != null && !name.isEmpty()) {
                return name;
            }
        }
        // Return first 8 characters of UUID as fallback
        return id.toString().substring(0, 8);
    }
    
    /**
     * Checks if this village has a player-assigned name.
     * 
     * @return true if the village has a name
     */
    public boolean hasName() {
        synchronized (stateLock) {
            return name != null && !name.isEmpty();
        }
    }

    /**
     * True when a player set this village's name with {@code /village name}.
     * Explicit names win over WorldGuard-derived names and generated names.
     *
     * @return true when the stored name is player-assigned
     */
    public boolean hasExplicitName() {
        synchronized (stateLock) {
            return nameExplicit && name != null && !name.isEmpty() && !id.toString().equals(name);
        }
    }

    /**
     * @return true when the stored name is marked as player-assigned
     */
    public boolean isNameExplicit() {
        synchronized (stateLock) {
            return nameExplicit;
        }
    }

    /**
     * Restores the explicit-name flag from storage. Does not change the name.
     *
     * @param explicit true when the stored name was set by a player
     */
    public void setNameExplicit(boolean explicit) {
        synchronized (stateLock) {
            this.nameExplicit = explicit;
        }
    }

    /**
     * True when auto-naming may replace the stored name.
     * A missing name, or a name that is still the village UUID, has not been chosen by a player.
     *
     * @return true when a generated name is still allowed
     */
    public boolean needsGeneratedName() {
        synchronized (stateLock) {
            return !hasName() || id.toString().equals(name);
        }
    }

    /**
     * Stores a generated name only while this village still {@link #needsGeneratedName() needs one}.
     * The check and the write share the state lock, so a player rename cannot land between them.
     *
     * @param generatedName the name computed from the terrain
     * @return true when the name was stored
     */
    public boolean setGeneratedNameIfUnset(String generatedName) {
        synchronized (stateLock) {
            if (generatedName == null || !needsGeneratedName()) {
                return false;
            }
            String trimmed = generatedName.trim();
            if (trimmed.isEmpty()) {
                return false;
            }
            this.name = trimmed;
            this.nameExplicit = false;
            touch();
            return true;
        }
    }

    /**
     * Replaces the boundary and POI list together. Callers that share this instance,
     * including the YAML cache, see both fields change as one update.
     *
     * @param boundary the boundary calculated from loaded chunks
     * @param pois the POIs that produced that boundary
     */
    public void applyRecalculatedBoundary(VillageBoundary boundary, List<VillagePoi> pois) {
        synchronized (stateLock) {
            this.boundary = boundary;
            this.pois.clear();
            if (pois != null) {
                this.pois.addAll(pois);
            }
            touch();
        }
    }

    /**
     * Undoes {@link #applyRecalculatedBoundary} when the disk write failed and nobody has
     * replaced those fields since. A newer boundary or POI list is left alone.
     *
     * @param appliedBoundary the boundary this recheck installed
     * @param appliedPois the POIs this recheck installed
     * @param previousBoundary the boundary to restore
     * @param previousPois the POIs to restore
     */
    public void revertBoundaryIfStill(VillageBoundary appliedBoundary, List<VillagePoi> appliedPois,
                                      VillageBoundary previousBoundary, List<VillagePoi> previousPois) {
        synchronized (stateLock) {
            if (this.boundary != appliedBoundary || !this.pois.equals(appliedPois == null ? List.of() : appliedPois)) {
                return;
            }
            this.boundary = previousBoundary;
            this.pois.clear();
            if (previousPois != null) {
                this.pois.addAll(previousPois);
            }
            touch();
        }
    }

    /**
     * Undoes a generated name when the disk write failed and the name is still the one
     * this recheck stored. A player rename is left alone.
     *
     * @param appliedName the name this recheck stored
     * @param previousName the name to restore, which may be null
     */
    public void revertGeneratedNameIfStill(String appliedName, String previousName) {
        synchronized (stateLock) {
            if (appliedName == null || !appliedName.equals(this.name)) {
                return;
            }
            this.name = previousName;
            this.nameExplicit = false;
            touch();
        }
    }

    /**
     * Stores a generated fallback name without marking it explicit.
     *
     * @param generatedName the name computed from the terrain
     */
    public void setGeneratedName(String generatedName) {
        synchronized (stateLock) {
            this.name = (generatedName != null && !generatedName.trim().isEmpty()) ? generatedName.trim() : null;
            this.nameExplicit = false;
            touch();
        }
    }
    
    /**
     * Gets the X coordinate of the village bell.
     * 
     * @return Bell X coordinate
     */
    public int getBellX() {
        return bellX;
    }
    
    /**
     * Gets the Y coordinate of the village bell.
     * 
     * @return Bell Y coordinate
     */
    public int getBellY() {
        return bellY;
    }
    
    /**
     * Gets the Z coordinate of the village bell.
     * 
     * @return Bell Z coordinate
     */
    public int getBellZ() {
        return bellZ;
    }
    
    /**
     * Gets the bell location as a Bukkit Location.
     * 
     * @return The bell location, or null if the world is not loaded
     */
    public Location getBellLocation() {
        World world = getWorld();
        if (world == null) {
            return null;
        }
        return new Location(world, bellX, bellY, bellZ);
    }
    
    /**
     * Gets the calculated boundary of this village.
     * 
     * @return The village boundary, or null if not calculated
     */
    public VillageBoundary getBoundary() {
        synchronized (stateLock) {
            return boundary;
        }
    }
    
    /**
     * Checks if this village has a calculated boundary.
     * 
     * @return true if boundary has been calculated
     */
    public boolean hasBoundary() {
        synchronized (stateLock) {
            return boundary != null;
        }
    }
    
    /**
     * Gets the list of POIs within this village.
     * 
     * @return Unmodifiable list of POIs
     */
    public List<VillagePoi> getPois() {
        synchronized (stateLock) {
            return List.copyOf(pois);
        }
    }
    
    /**
     * Gets the list of entrance points for this village.
     * 
     * @return Unmodifiable list of entrances
     */
    public List<VillageEntrance> getEntrances() {
        synchronized (stateLock) {
            return List.copyOf(entrances);
        }
    }
    
    /**
     * Gets the region ID if registered with WorldGuard/RegionGuard.
     * 
     * @return The region ID, or null if not registered
     */
    public String getRegionId() {
        synchronized (stateLock) {
            return regionId;
        }
    }
    
    /**
     * Checks if this village has a registered region.
     * 
     * @return true if a region is registered
     */
    public boolean hasRegion() {
        synchronized (stateLock) {
            return regionId != null && !regionId.isEmpty();
        }
    }
    
    /**
     * Gets the UUID of the village mayor.
     * 
     * @return The mayor's UUID, or null if no mayor is set
     */
    public UUID getMayorId() {
        synchronized (stateLock) {
            return mayorId;
        }
    }
    
    /**
     * Checks if this village has a mayor.
     * 
     * @return true if a mayor is set
     */
    public boolean hasMayor() {
        synchronized (stateLock) {
            return mayorId != null;
        }
    }
    
    /**
     * Gets the list of council member UUIDs.
     * 
     * @return Unmodifiable list of council member UUIDs
     */
    public List<UUID> getCouncilMembers() {
        synchronized (stateLock) {
            return List.copyOf(councilMembers);
        }
    }
    
    /**
     * Gets the list of heroes who have defended this village.
     * 
     * @return Unmodifiable list of heroes
     */
    public List<VillageHero> getHeroes() {
        synchronized (stateLock) {
            return List.copyOf(heroes);
        }
    }
    
    /**
     * Gets the timestamp when this village was first detected.
     * 
     * @return Creation timestamp
     */
    public Instant getCreatedAt() {
        return createdAt;
    }
    
    /**
     * Gets the timestamp when this village was last updated.
     * 
     * @return Last update timestamp
     */
    public Instant getUpdatedAt() {
        synchronized (stateLock) {
            return updatedAt;
        }
    }
    
    // ==================== Setters ====================
    
    /**
     * Sets the player-assigned name for this village.
     * 
     * @param name The name to set, or null to clear
     */
    public void setName(String name) {
        synchronized (stateLock) {
            this.name = (name != null && !name.trim().isEmpty()) ? name.trim() : null;
            this.nameExplicit = this.name != null;
            touch();
        }
    }
    
    /**
     * Sets the calculated boundary for this village.
     * 
     * @param boundary The boundary to set
     */
    public void setBoundary(VillageBoundary boundary) {
        synchronized (stateLock) {
            this.boundary = boundary;
            touch();
        }
    }
    
    /**
     * Sets the region ID for this village.
     * 
     * @param regionId The region ID to set, or null to clear
     */
    public void setRegionId(String regionId) {
        synchronized (stateLock) {
            this.regionId = regionId;
            touch();
        }
    }
    
    /**
     * Sets the mayor for this village.
     * 
     * @param mayorId The mayor's UUID, or null to clear
     */
    public void setMayorId(UUID mayorId) {
        synchronized (stateLock) {
            this.mayorId = mayorId;
            touch();
        }
    }
    
    // ==================== Council Management ====================
    
    /**
     * Adds a player to the village council.
     * 
     * @param playerId The player's UUID
     * @return true if added, false if already a council member
     */
    public boolean addCouncilMember(UUID playerId) {
        synchronized (stateLock) {
            if (playerId != null && !councilMembers.contains(playerId)) {
                councilMembers.add(playerId);
                touch();
                return true;
            }
            return false;
        }
    }
    
    /**
     * Removes a player from the village council.
     * 
     * @param playerId The player's UUID
     * @return true if removed, false if not a council member
     */
    public boolean removeCouncilMember(UUID playerId) {
        synchronized (stateLock) {
            boolean removed = councilMembers.remove(playerId);
            if (removed) {
                touch();
            }
            return removed;
        }
    }
    
    /**
     * Checks if a player is a council member.
     * 
     * @param playerId The player's UUID
     * @return true if the player is a council member
     */
    public boolean isCouncilMember(UUID playerId) {
        synchronized (stateLock) {
            return playerId != null && councilMembers.contains(playerId);
        }
    }
    
    /**
     * Clears all council members.
     */
    public void clearCouncil() {
        synchronized (stateLock) {
            if (!councilMembers.isEmpty()) {
                councilMembers.clear();
                touch();
            }
        }
    }
    
    /**
     * Sets all council members, replacing existing ones.
     * 
     * @param members The council member UUIDs
     */
    public void setCouncilMembers(List<UUID> members) {
        synchronized (stateLock) {
            councilMembers.clear();
            if (members != null) {
                councilMembers.addAll(members);
            }
            touch();
        }
    }
    
    /**
     * Checks if a player has leadership status (mayor or council).
     * 
     * @param playerId The player's UUID
     * @return true if the player is mayor or council member
     */
    public boolean isLeader(UUID playerId) {
        synchronized (stateLock) {
            if (playerId == null) {
                return false;
            }
            return playerId.equals(mayorId) || councilMembers.contains(playerId);
        }
    }
    
    // ==================== Hero Management ====================
    
    /**
     * Adds or updates a hero record for a player.
     * If the player is already a hero, increments their defense count.
     * 
     * @param playerId The player's UUID
     * @param raidLevel The raid level defended (1-5)
     */
    public void recordHeroDefense(UUID playerId, int raidLevel) {
        if (playerId == null) {
            return;
        }
        synchronized (stateLock) {
            for (int i = 0; i < heroes.size(); i++) {
                VillageHero existing = heroes.get(i);
                if (existing.playerId().equals(playerId)) {
                    heroes.set(i, existing.withAdditionalDefense(raidLevel));
                    touch();
                    return;
                }
            }
            heroes.add(VillageHero.firstDefense(playerId, raidLevel));
            touch();
        }
    }
    
    /**
     * Adds a hero record directly (used when loading from storage).
     * 
     * @param hero The hero record to add
     */
    public void addHero(VillageHero hero) {
        synchronized (stateLock) {
            if (hero != null && !heroes.contains(hero)) {
                heroes.add(hero);
                touch();
            }
        }
    }
    
    /**
     * Removes a hero record.
     * 
     * @param playerId The player's UUID
     * @return true if the hero was removed
     */
    public boolean removeHero(UUID playerId) {
        synchronized (stateLock) {
            boolean removed = heroes.removeIf(h -> h.playerId().equals(playerId));
            if (removed) {
                touch();
            }
            return removed;
        }
    }
    
    /**
     * Gets a hero record by player UUID.
     * 
     * @param playerId The player's UUID
     * @return The hero record, or null if not found
     */
    public VillageHero getHero(UUID playerId) {
        synchronized (stateLock) {
            return heroes.stream()
                .filter(h -> h.playerId().equals(playerId))
                .findFirst()
                .orElse(null);
        }
    }
    
    /**
     * Checks if a player is a hero of this village.
     * 
     * @param playerId The player's UUID
     * @return true if the player has defended this village
     */
    public boolean isHero(UUID playerId) {
        synchronized (stateLock) {
            return playerId != null && heroes.stream().anyMatch(h -> h.playerId().equals(playerId));
        }
    }
    
    /**
     * Clears all hero records.
     */
    public void clearHeroes() {
        synchronized (stateLock) {
            if (!heroes.isEmpty()) {
                heroes.clear();
                touch();
            }
        }
    }
    
    /**
     * Sets all heroes, replacing existing ones.
     * 
     * @param newHeroes The hero records
     */
    public void setHeroes(List<VillageHero> newHeroes) {
        synchronized (stateLock) {
            heroes.clear();
            if (newHeroes != null) {
                heroes.addAll(newHeroes);
            }
            touch();
        }
    }
    
    /**
     * Gets the top heroes sorted by defense count.
     * 
     * @param limit Maximum number of heroes to return
     * @return List of heroes sorted by defense count (descending)
     */
    public List<VillageHero> getTopHeroes(int limit) {
        synchronized (stateLock) {
            return heroes.stream()
                .sorted((a, b) -> Integer.compare(b.defenseCount(), a.defenseCount()))
                .limit(limit)
                .toList();
        }
    }
    
    // ==================== POI Management ====================
    
    /**
     * Adds a POI to this village.
     * 
     * @param poi The POI to add
     */
    public void addPoi(VillagePoi poi) {
        synchronized (stateLock) {
            if (poi != null && !pois.contains(poi)) {
                pois.add(poi);
                touch();
            }
        }
    }
    
    /**
     * Removes a POI from this village.
     * 
     * @param poi The POI to remove
     * @return true if the POI was removed
     */
    public boolean removePoi(VillagePoi poi) {
        synchronized (stateLock) {
            boolean removed = pois.remove(poi);
            if (removed) {
                touch();
            }
            return removed;
        }
    }
    
    /**
     * Clears all POIs from this village.
     */
    public void clearPois() {
        synchronized (stateLock) {
            if (!pois.isEmpty()) {
                pois.clear();
                touch();
            }
        }
    }
    
    /**
     * Sets all POIs for this village, replacing existing ones.
     * 
     * @param newPois The POIs to set
     */
    public void setPois(List<VillagePoi> newPois) {
        synchronized (stateLock) {
            pois.clear();
            if (newPois != null) {
                pois.addAll(newPois);
            }
            touch();
        }
    }
    
    // ==================== Entrance Management ====================
    
    /**
     * Adds an entrance to this village.
     * 
     * @param entrance The entrance to add
     */
    public void addEntrance(VillageEntrance entrance) {
        synchronized (stateLock) {
            if (entrance != null && !entrances.contains(entrance)) {
                entrances.add(entrance);
                touch();
            }
        }
    }
    
    /**
     * Removes an entrance from this village.
     * 
     * @param entrance The entrance to remove
     * @return true if the entrance was removed
     */
    public boolean removeEntrance(VillageEntrance entrance) {
        synchronized (stateLock) {
            boolean removed = entrances.remove(entrance);
            if (removed) {
                touch();
            }
            return removed;
        }
    }
    
    /**
     * Clears all entrances from this village.
     */
    public void clearEntrances() {
        synchronized (stateLock) {
            if (!entrances.isEmpty()) {
                entrances.clear();
                touch();
            }
        }
    }
    
    /**
     * Sets all entrances for this village, replacing existing ones.
     * 
     * @param newEntrances The entrances to set
     */
    public void setEntrances(List<VillageEntrance> newEntrances) {
        synchronized (stateLock) {
            entrances.clear();
            if (newEntrances != null) {
                entrances.addAll(newEntrances);
            }
            touch();
        }
    }
    
    /**
     * Gets only the auto-detected entrances.
     * 
     * @return List of auto-detected entrances
     */
    public List<VillageEntrance> getAutoDetectedEntrances() {
        synchronized (stateLock) {
            return entrances.stream()
                .filter(VillageEntrance::isAutoDetected)
                .toList();
        }
    }
    
    /**
     * Gets only the manually marked entrances.
     * 
     * @return List of manually marked entrances
     */
    public List<VillageEntrance> getManualEntrances() {
        synchronized (stateLock) {
            return entrances.stream()
                .filter(e -> !e.isAutoDetected())
                .toList();
        }
    }
    
    // ==================== Utility Methods ====================
    
    /**
     * Updates the updatedAt timestamp to the current time.
     */
    public void touch() {
        synchronized (stateLock) {
            this.updatedAt = Instant.now();
        }
    }
    
    /**
     * Sets the updatedAt timestamp to a specific time.
     * Used when loading from storage.
     * 
     * @param timestamp The timestamp to set
     */
    public void setUpdatedAt(Instant timestamp) {
        synchronized (stateLock) {
            this.updatedAt = timestamp != null ? timestamp : Instant.now();
        }
    }
    
    /**
     * Gets the chunk X coordinate containing the bell.
     * 
     * @return Chunk X coordinate
     */
    public int getChunkX() {
        return bellX >> 4;
    }
    
    /**
     * Gets the chunk Z coordinate containing the bell.
     * 
     * @return Chunk Z coordinate
     */
    public int getChunkZ() {
        return bellZ >> 4;
    }
    
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Village village = (Village) o;
        return id.equals(village.id);
    }
    
    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
    
    @Override
    public String toString() {
        synchronized (stateLock) {
            return "Village{" +
                    "id=" + id +
                    ", worldName='" + worldName + '\'' +
                    ", name='" + name + '\'' +
                    ", bell=(" + bellX + ", " + bellY + ", " + bellZ + ")" +
                    ", hasBoundary=" + (boundary != null) +
                    ", pois=" + pois.size() +
                    ", entrances=" + entrances.size() +
                    ", regionId='" + regionId + '\'' +
                    ", mayorId=" + mayorId +
                    ", council=" + councilMembers.size() +
                    ", heroes=" + heroes.size() +
                    '}';
        }
    }
}
