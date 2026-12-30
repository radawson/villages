# Changelog

All notable changes to the Villages plugin will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- **VillagesAPI** - Registers `org.clockworx.villages.api.VillagesAPI` with Bukkit's ServicesManager. `getVillageAt(world, x, y, z)` returns the village UUID and name. `getVillageNameAt(world, x, y, z)` returns the name of the named village containing that block, using an in-memory cache refreshed about every 30 seconds. See [docs/API.md](API.md).
- **WorldGuard village names** - When WorldGuard is present, a village with no explicit `/village name` can take a derived name from the smallest nested containing region. A lone village becomes `{Region} Village`. Several villages in the same region get cardinal directions. See [docs/WORLDGUARD_NAMING.md](WORLDGUARD_NAMING.md).

## [0.5.3] - Recheck no longer stalls the server thread

### Fixed
- **Main-thread storage waits** - The hourly recheck called `CompletableFuture.join` from `VillageManager.saveVillage` and `VillageRecheckTask.loadFresh`. On a slow MySQL commit that is a multi-second stall. Storage futures are now continued with callbacks. Bukkit work hops back to Paper's global region scheduler and does not wait on the database.
- **Chunk load spike** - The recheck loaded every saved village and held the columns with plugin tickets, which also made villager AI tick them. Villages whose bell chunk is not already loaded are skipped. Loads that do run are limited by `performance.recheck-chunks-per-tick` (default 8), one village at a time, and the tickets are released when that village's inspection finishes. A POI lookup error still skips the boundary save.
- **Recheck overlap** - A new hour does not start a second recheck while the previous one is still running.
- **Per-chunk log spam** - Chunk-load debug lines moved behind `debug.verbose`. Verbose lines are written to the log file only when debug and verbose are both on. Each recheck logs one summary with duration, bells, villages recalculated, villages skipped, chunks loaded, and database time.
- **Stale recheck saves** - A boundary commit re-reads the current row and writes the new boundary and POIs, leaving a rename or entrance that was saved while the scan waited. Auto-naming writes only when the stored name is still unset. Both writes update the loaded instance under a lock, so YAML keeps that cached object and a command cannot copy its lists mid-update. A failed disk write restores those fields unless a newer edit replaced them. The scan copies the village before it edits POIs, so that restore still has the previous boundary, and a failed YAML file write puts the in-memory document back. The auto-name callback does not write the generated name back onto the cached village. The recheck stays in progress until those writes finish; chunk tickets are still released when inspection finishes.
- **Unloaded bells** - A bell whose chunk is no longer loaded when its lookup finishes is skipped, so the recheck does not reload that column to register it or place signs.

### Changed
- Plugin version is 0.5.3

## [0.5.2] - Paper 26.3

### Fixed
- **Paper 26.3 enable** - Shaded CommandAPI 11.1.0 does not recognize Paper 26.3's version string and aborts with "The CommandAPI doesn't support any version before Paper 1.20.6 build 79". The plugin now shades CommandAPI **12.1.0** (`dev.jorel:commandapi-paper-shade`), the release that adds a 26.3 NMS implementation (`NMS_26_3` / `PaperNMS_26_3`).
- **Failed async boundary scan** - A POI lookup error during the recheck used to be reported as a finished default bell boundary and then saved, replacing the real village. The recheck now leaves the stored boundary unchanged when that calculation does not finish.
- **Out-of-order village saves** - The storage pool has at least two threads, so a full-village write submitted earlier could commit after the recheck's joined boundary save and put the old boundary or name back. Saves, loads, and deletes of the same village id now run in submission order. Shutdown waits for that chain before it stops the storage executor, so the newest snapshot is still submitted and flushed. An interrupt during that wait does not cancel the flush.
- **Hourly watchdog stalls** - `VillageRecheckTask` called `world.getChunkAt` for every saved village bell. That loads the chunk on the main thread, and the boundary and naming passes that follow (`PoiManager.getInRange`, which calls `getOrLoad`, plus `getHighestBlockYAt` and `getBlockAt`) load more. The recheck now loads columns with Paper's `getChunkAtAsync` (at most 32 in flight, 60s timeout) and keeps them resident with a plugin chunk ticket until that village's inspection finishes. Tickets are reference-counted across overlapping villages and are added only while the column is already loaded, because `addPluginChunkTicket` itself calls `getChunkAt` when the ticket is new. The POI flood fill runs only on loaded chunks and queues the next ring when it reaches an unloaded column, so a connected village is not cut off at a fixed rectangle and a partial boundary is never saved. A village that would need more than 2048 chunks is skipped for that hour. Naming loads the bell's 50-block sample square and the boundary perimeter, which is what `TerrainFeatureDetector` reads. Each village is reloaded on the main thread immediately before it is scanned, and the boundary write is finished before naming reloads it, so a save cannot overwrite edits made while chunks were loading. The scan for new bells still uses only chunks the server already has loaded. Player commands still use the synchronous boundary calculation.

### Changed
- `api-version` is `26.3` in `plugin.yml` and `paper-plugin.yml`
- Paper API and the paperweight dev bundle are `26.3.build.273-stable` (Paper 26.3 build 273)
- Plugin version is 0.5.2

## [Unreleased]

### Added
- **Terrain modifiers expanded** - Added river and beach modifiers alongside coastal naming
- **Blank-name regeneration** - `/village name` with a blank name regenerates the village name
- **BellAttachmentSignPlacementStrategy** - Single sign placement strategy driven by bell attachment (wall, floor, ceiling)

### Changed
- **Modifier application** - Prefix/suffix modifiers wrap the base adjective+noun pair (2% chance to use both)
- **Duplicate word protection** - Avoids repeated prefix/suffix words in generated names
- **Word list expansion** - Biome and modifier lists expanded to 12 entries each
- **Recheck behavior** - UUID-named villages are renamed during periodic recheck
- **Sign placement at bells** - Replaced biome-specific strategies with bell-attachment-based placement: wall bells get signs above/below when the support has solid above/below, or on the support block's facets; ceiling and floor bells get signs on the four horizontal facets of the support block (avoids stacked signs, floating signs, and signs in front of doors)

### Removed
- **Biome-specific sign strategies** - PlainsSignPlacementStrategy, DesertSignPlacementStrategy, SavannaSignPlacementStrategy, TaigaSignPlacementStrategy, SnowyPlainsSignPlacementStrategy (replaced by BellAttachmentSignPlacementStrategy)

---

## [0.2.5] - Automatic Village Naming Engine

### Added

#### Automatic Village Naming
- **Biome-specific naming** - Villages are automatically named using adjective+noun patterns based on their biome type
- **Terrain feature detection** - Coastal villages are detected and can use special naming modifiers
- **Configurable word lists** - All naming words are stored in `names.yml` for easy customization
- **Automatic naming triggers** - Villages are named on creation and during periodic recheck
- **Never overrides player names** - Only unnamed villages receive automatic names

#### New Configuration File
- `names.yml` - Contains word lists for each biome type (Plains, Desert, Savanna, Taiga, Snowy Plains) and terrain features (Coastal)
- Default word lists included for all supported biomes
- Easy to customize for server-specific naming themes

#### New Classes
- `org.clockworx.villages.naming.VillageNameGenerator` - Generates names using configurable word lists
- `org.clockworx.villages.naming.TerrainFeatureDetector` - Detects terrain features (coastal, rivers, beaches)

#### Terrain Feature Detection
- **Coastal detection** - Uses boundary scanning and radius checking to identify villages near water
- **Future support** - Framework in place for mountain and forest detection

### Changed
- `VillageManager` now automatically generates names for new villages if unnamed
- `VillageRecheckTask` now generates names for unnamed villages during periodic recheck
- `VillagesPlugin` initializes naming system on startup
- **Naming pattern** - Coastal modifiers now use prefix/suffix pattern instead of replacing biome words
  - Prefix mode: `[coastal prefix] + [biome adjective] + [biome noun]` (e.g., "Port Pine Rest")
  - Suffix mode: `[biome adjective] + [biome noun] + [coastal suffix]` (e.g., "Pine Rest Harbor")
  - Randomly chooses prefix or suffix mode for coastal villages (50/50 chance)

### Fixed
- **Sign duplication** - Signs are now properly detected and updated instead of creating duplicates
  - Added radius-based sign detection (3-block radius) to find existing signs
  - Signs are verified by reading their content to match village UUID/name
  - Duplicate signs that don't belong to the current village are automatically removed
  - Prevents signs from appearing above/below existing signs

### Technical Details
- Names are generated using adjective+noun patterns (e.g., "Green Meadow", "Port Pine Rest", "Pine Rest Harbor")
- Biome detection uses existing `VillageBiomeDetector` from sign placement system
- Coastal detection checks both village boundary perimeter and a 50-block radius around the bell
- Word lists are loaded from `names.yml` on plugin startup and can be reloaded
- Sign detection uses content matching to identify village signs before placement
- Duplicate sign removal happens before placing/updating signs at calculated positions

## [0.3.0] - BlueMap Integration

### Added

#### BlueMap Integration
- **Automatic marker creation** - Villages automatically appear on BlueMap web interface
- **POI markers** - Village icons with names at village centers
- **Shape markers** - Optional polygon outlines showing village boundaries
- **Reflection-based API access** - Works with any BlueMap version without compile-time dependency
- **Automatic updates** - Markers update when villages are renamed or boundaries change
- **Graceful degradation** - Plugin works normally if BlueMap is not installed

#### Configuration Options
New `bluemap` section in `config.yml`:
```yaml
bluemap:
  enabled: true
  icon: "assets/village-icon.png"
  show-boundaries: true
  boundary-color: "#FF6B00"
  boundary-opacity: 0.3
  marker-set-label: "Villages"
```

#### New Classes
- `org.clockworx.villages.integration.BlueMapIntegration` - Main integration class
- `org.clockworx.villages.integration.BlueMapMarkerManager` - Marker management
- `org.clockworx.villages.integration.BoundaryToPolygonConverter` - Boundary conversion utility

#### Documentation
- `docs/BLUEMAP.md` - Complete BlueMap integration guide
- Updated architecture documentation with BlueMap integration
- Updated installation guide with BlueMap requirements

### Changed
- `VillageManager` now notifies BlueMap integration when villages are created, updated, or deleted
- `VillagesPlugin` initializes BlueMap integration on startup
- Configuration reload now includes BlueMap integration reload

### Technical Details
- Uses Java reflection to access BlueMap API at runtime
- No compile-time dependency on BlueMap API
- Marker operations performed asynchronously
- Comprehensive logging for debugging integration issues

---

## [0.2.4] - Biome-Aware Sign Placement and Bell Merging

### Added

#### Periodic Village Recheck System
- **Automatic Recheck Task** - Periodically scans loaded chunks for bells and merges them into existing villages
- **Configurable Interval** - Uses `detection.recalculate-interval` config (default: 72000 ticks = 1 hour)
- **Bell Merging During Recheck** - Bells found during recheck are automatically merged if within existing village boundaries
- **Boundary Recalculation** - Existing village boundaries are recalculated during recheck to catch POI changes
- **Performance Optimized** - Only processes loaded chunks to avoid performance issues
- **VillageRecheckTask** - New scheduled task class that handles periodic village maintenance

#### Biome-Aware Sign Placement
- **Biome Detection** - Automatic detection of village biome type (Plains, Desert, Savanna, Taiga, Snowy Plains)
- **Biome-Specific Strategies** - Custom sign placement strategies for each biome type
  - **Plains**: Standard placement (2 blocks away, 1 block down)
  - **Desert**: Adjusted for sandstone structures and wells
  - **Savanna**: Ground-level placement for acacia structures
  - **Taiga**: Standard placement for spruce structures
  - **Snowy Plains**: Snow-aware placement accounting for snow layers
- **Strategy Pattern** - Extensible system for adding new biome-specific behaviors
- **VillageBiomeDetector** - Utility class for detecting village biome types

#### Bell Merging System
- **Automatic Bell Merging** - Bells within the same village polygon are now automatically merged into a single village
- **Boundary-Based Detection** - Checks if a bell is within an existing village's boundary before creating a new village
- **Boundary Recalculation** - Village boundaries are recalculated when bells are merged to ensure accurate coverage
- **PDC Synchronization** - All bells in the same village share the same UUID stored in their Persistent Data Containers

### Changed
- **SignManager** - Refactored to use biome-specific placement strategies instead of fixed algorithm
- **VillageManager.getOrCreateVillage()** - Now checks for existing villages at bell location before creating new ones
- Sign placement now adapts to biome-specific village structures for better aesthetics

### Fixed
- **Overlapping Bells** - Multiple bells in the same village polygon no longer create separate villages
- **Sign Placement** - Signs are now placed appropriately for each biome's village structure (wells, posts, buildings)

### Technical Details

#### New Classes
- `org.clockworx.villages.signs.BiomeSignPlacementStrategy` - Interface for sign placement strategies
- `org.clockworx.villages.signs.VillageBiomeDetector` - Biome detection utility (used by naming)
- `org.clockworx.villages.tasks.VillageRecheckTask` - Periodic village recheck task

*Note: As of a later refactor, sign placement uses a single `BellAttachmentSignPlacementStrategy` driven by bell attachment (wall/floor/ceiling) instead of the biome-specific strategy classes that were added in this release.*

#### Bell Merging Flow
1. When a bell is detected, check if it has an existing UUID in PDC
2. If no UUID, check if bell location is within any existing village's boundary
3. If within boundary, merge bell into existing village (update PDC, recalculate boundary)
4. If not within boundary, create new village as before

#### Periodic Recheck Flow
1. Task runs every `recalculate-interval` ticks (default: 72000 = 1 hour)
2. Scans all loaded chunks in all worlds for bells
3. Processes bells without UUIDs (triggers merging if within existing village boundaries)
4. Updates signs for all bells found
5. Recalculates boundaries for existing villages (only if bell chunk is loaded)
6. Only processes loaded chunks to avoid performance issues

---

## [0.2.3] - File Logging

### Added

#### File-Based Logging
- **File output** - All log messages are now written to log files in addition to console
- **Daily rotation** - Log files are automatically rotated each day (format: `villages-YYYY-MM-DD.log`)
- **Size-based rotation** - Files exceeding the configured size limit are rotated automatically
- **Automatic cleanup** - Old log files are deleted when the maximum file count is exceeded
- **Full timestamp format** - File logs include full date and time: `[YYYY-MM-DD HH:mm:ss]`
- **Stack traces** - Exception stack traces are written to log files for debugging
- **Thread-safe** - File operations use synchronization for safe async logging

#### Configuration Options
New `logging.file` section in `config.yml`:
```yaml
logging:
  file:
    enabled: true           # Enable/disable file logging
    directory: logs         # Log directory under plugins/Villages/
    max-file-size-mb: 10    # Rotate when file exceeds this size
    max-files: 14           # Keep last N log files (0 = unlimited)
    include-debug: true     # Include DEBUG/VERBOSE messages in file
```

#### New PluginLogger Methods
- `shutdown()` - Flushes and closes the log file (called on plugin disable)
- `flush()` - Manually flush pending log data to file
- `isFileLoggingActive()` - Check if file logging is enabled and initialized
- `getCurrentLogFile()` - Get the path to the current log file

### Changed
- `PluginLogger` now writes to both console and file simultaneously
- File log format uses full date-time: `[2026-01-07 14:23:45] [INFO] [Category] Message`
- Console format remains unchanged for readability
- Shutdown sequence now properly closes log files

### Technical Details

#### Log File Format
```
[2026-01-07 14:23:45] [INFO] Villages plugin enabled
[2026-01-07 14:23:45] [DEBUG] [Storage] Loading village cache...
[2026-01-07 14:23:46] [SEVERE] [Region] Error creating region
java.lang.Exception: Stack trace details
    at org.clockworx.villages...
```

#### Rotation Behavior
- **Daily**: New file created at midnight (server time)
- **Size**: Current file renamed with index (`.1.log`, `.2.log`, etc.)
- **Cleanup**: Oldest files deleted when `max-files` limit exceeded

#### File Locations
- Log directory: `plugins/Villages/logs/`
- File naming: `villages-2026-01-07.log`
- Rotated files: `villages-2026-01-07.1.log`

---

## [0.2.2] - Comprehensive Logging Implementation

### Added

#### Comprehensive Logging Coverage
- **Command Logging** - All command handlers now log execution flow, parameters, and results
  - Entry/exit logging for all commands
  - Parameter validation logging
  - Success and failure logging with context
  - Command category logging for all village commands (name, info, border, entrance, region, admin, debug)

- **Manager Logging** - Detailed logging throughout all manager classes
  - **VillageManager**: Village creation, loading, saving, boundary recalculation, naming operations
  - **SignManager**: Sign placement, updates, and state management
  - All operations include debug-level flow tracking and info-level success messages

- **Storage Provider Logging** - Complete CRUD operation logging
  - **YamlStorageProvider**: File operations, serialization, cache management, backup operations
  - **SQLiteStorageProvider**: Database operations, transactions, migrations, connection management
  - **MySQLStorageProvider**: Connection pool operations, queries, migrations, backup operations
  - All storage operations include debug logging for entry/exit, parameters, and results

- **Region Provider Logging** - Region operation tracking
  - **WorldGuardProvider**: Region creation, updates, deletion, flag operations
  - **RegionGuardProvider**: Reflection-based operations, command execution, region management
  - Debug logging for all region plugin interactions

- **Detection Component Logging** - Enhanced logging for detection algorithms
  - **VillageBoundaryCalculator**: POI collection, boundary calculation steps, bounding box computation
  - **EntranceDetector**: Edge scanning, path detection, entrance merging
  - **EntranceMarker**: Manual entrance marking, validation, facing calculation
  - **WelcomeSignPlacer**: Sign placement operations, location finding, text setting

- **Event Listener Logging** - Chunk event processing
  - **VillageChunkListener**: Chunk load events, bell detection, village processing
  - Bell count tracking and village discovery logging

- **Configuration Logging** - Config reload and validation
  - **ConfigManager**: Configuration reload operations, invalid value warnings
  - Debug logging for config changes

#### Logging System Enhancements
- Added `warning(LogCategory, String, Throwable)` method to PluginLogger for exception logging
- All components now consistently use PluginLogger instead of direct `plugin.getLogger()` calls
- Exception logging with full stack traces for error diagnosis
- Verbose logging support for detailed algorithm step tracking

### Changed
- Replaced all direct `plugin.getLogger()` calls with `PluginLogger` throughout the codebase
- Standardized logging patterns across all components
- Enhanced error messages with context (village IDs, locations, operation types)
- Improved log message clarity with operation-specific details

### Technical Details

#### Components Updated
- `VillageCommands` - All command handlers
- `VillageManager` - All village lifecycle operations
- `SignManager` - Sign placement and updates
- `VillageChunkListener` - Chunk event processing
- `YamlStorageProvider` - File-based storage operations
- `SQLiteStorageProvider` - SQLite database operations
- `MySQLStorageProvider` - MySQL database operations
- `WorldGuardProvider` - WorldGuard integration
- `RegionGuardProvider` - RegionGuard integration
- `ConfigManager` - Configuration management
- `VillageBoundaryCalculator` - Boundary calculation algorithms
- `EntranceDetector` - Entrance detection algorithms
- `EntranceMarker` - Manual entrance marking
- `WelcomeSignPlacer` - Sign placement operations

#### Log Levels Used
- **DEBUG**: Method entry/exit, parameter values, intermediate steps (only when debug enabled)
- **INFO**: Successful operations, important state changes, operation completion
- **WARNING**: Validation failures, missing data, non-fatal errors, fallback operations
- **SEVERE**: Fatal errors, exceptions, critical system failures

#### Log Categories
- **COMMAND**: All command execution and validation
- **STORAGE**: All storage provider operations (YAML, SQLite, MySQL)
- **REGION**: All region plugin operations (WorldGuard, RegionGuard)
- **BOUNDARY**: Boundary calculation and POI collection
- **ENTRANCE**: Entrance detection and marking operations
- **GENERAL**: General plugin operations, configuration, sign placement

---

## [0.2.1] - Logging and Configuration System

### Added

#### Configuration Management
- **ConfigManager** - Typed access to all configuration values with caching
- Automatic `config.yml` creation on first startup via `saveDefaultConfig()`
- Runtime configuration reload via `/village reload`
- All configuration sections now have typed getter methods

#### Logging System
- **PluginLogger** - Custom logger with timestamps and category tags
- **LogCategory** enum - Categories: GENERAL, STORAGE, REGION, BOUNDARY, ENTRANCE, COMMAND
- Per-category debug filtering via config
- Log format: `[DEBUG] [HH:mm:ss] [Category] Message`
- Thread-safe logging operations

#### Debug Commands
- `/village debug` - Show current debug status
- `/village debug on` - Enable debug logging
- `/village debug off` - Disable debug logging
- `/village debug storage` - Toggle storage operation logging
- `/village debug regions` - Toggle region operation logging
- `/village debug boundaries` - Toggle boundary calculation logging
- `/village debug entrances` - Toggle entrance detection logging

### Changed
- All components now use `PluginLogger` instead of direct `plugin.getLogger()`
- Debug settings consolidated under `debug:` section in config.yml
- Removed duplicate `debug: false` from config.yml root level
- `VillagesPlugin.onEnable()` now properly initializes all managers in correct order
- Storage and region managers now use PluginLogger for debug output
- Config reload now properly refreshes all component configurations

### Fixed
- `config.yml` not being created on first startup
- Debug flag not being respected by logging calls
- Configuration not being passed to component managers

### Technical Details

#### New Classes
- `org.clockworx.villages.config.ConfigManager` - Configuration management
- `org.clockworx.villages.util.PluginLogger` - Enhanced logging
- `org.clockworx.villages.util.LogCategory` - Log category enumeration

#### Debug Configuration Structure
```yaml
debug:
  enabled: false        # Master switch
  verbose: false        # Extra detailed logging
  log-storage: false    # Storage operations
  log-regions: false    # Region operations
  log-boundaries: false # Boundary calculations
  log-entrances: false  # Entrance detection
```

---

## [0.2.0] - Major Architecture Update

### Added

#### Storage System
- **StorageProvider interface** - Abstraction layer for multiple storage backends
- **SQLiteStorageProvider** - Embedded database storage (recommended default)
- **MySQLStorageProvider** - Network database for multi-server deployments
- **YamlStorageProvider** - Refactored file-based storage
- **StorageManager** - Manages provider lifecycle and data migration
- Storage configuration in `config.yml` for backend selection and connection settings
- `/village migrate <from> <to>` command for data migration between backends
- `/village backup` command for creating storage backups

#### Village Boundary System
- **VillageBoundaryCalculator** - NMS-based POI scanning for accurate boundaries
- Implements Minecraft's village expansion rules (32H/52V)
- Calculates bounding box from connected POIs (beds, bells, job sites)
- `/village border show [duration]` - Visualize village boundary with particles
- `/village border recalculate` - Force boundary recalculation

#### Data Models
- **Village** - Comprehensive village data model with UUID, name, boundary, POIs, entrances
- **VillageBoundary** - Axis-aligned bounding box with center calculation
- **VillagePoi** - Point of Interest representation
- **VillageEntrance** - Entry point with facing direction and auto-detection flag

#### Region Integration
- **RegionProvider interface** - Abstraction for region plugins
- **WorldGuardProvider** - Full WorldGuard API integration
- **RegionGuardProvider** - Alternative lightweight provider
- **RegionManager** - Detects available plugins and routes operations
- `/village region create` - Create protected region matching village boundary
- `/village region delete` - Remove village region
- `/village region flags [flag] [value]` - View/set region flags
- Default flag configuration in `config.yml`

#### Entrance Detection
- **EntranceDetector** - Automatic road entrance detection at village boundaries
- Scans for path blocks (DIRT_PATH, COBBLESTONE, etc.)
- Configurable path materials and minimum path width
- **EntranceMarker** - Manual entrance marking via commands
- `/village entrance add` - Mark current location as entrance
- `/village entrance remove` - Remove nearest entrance
- `/village entrance list` - List all entrances
- `/village entrance detect` - Run automatic detection

#### Welcome Signs
- **WelcomeSignPlacer** - Places welcome signs at village entrances
- Configurable sign text with `%village_name%` placeholder
- Non-destructive placement (only replaces air/vegetation)
- Auto-placement when entrances are detected or marked

#### Commands
- Extended `/village` command with subcommand structure
- `/village reload` - Reload configuration
- New permissions for all features

#### Documentation
- `docs/ARCHITECTURE.md` - System architecture overview
- `docs/REGIONS.md` - Region integration guide
- `docs/INSTALLATION.md` - Installation and configuration guide
- Updated `docs/CHANGELOG.md` with this version

### Changed
- Complete storage system rewrite from chunk-based to village-centric model
- Storage now persists full village data (boundary, POIs, entrances, region ID)
- Configuration file expanded with new sections for storage, regions, entrances, signs
- Build system updated with new dependencies (SQLite, HikariCP, WorldGuard/WorldEdit)

### Technical Details

#### NMS Access
- Uses paperweight-userdev for mapped NMS access
- Accesses PoiManager for native POI data
- Compatible with Paper's mojang-mapped environment

#### Dependencies Added
- `org.xerial:sqlite-jdbc:3.45.1.0` - SQLite driver
- `com.zaxxer:HikariCP:5.1.0` - Connection pooling for MySQL
- `com.sk89q.worldguard:worldguard-bukkit:7.0.9` - Region integration (compileOnly)
- `com.sk89q.worldedit:worldedit-bukkit:7.3.0` - WorldGuard dependency (compileOnly)

#### Database Schema
- `villages` table with boundary, region, and timestamp columns
- `village_pois` table for POI storage
- `village_entrances` table for entrance points
- Indexed for efficient queries

## [0.1.3]

### Added
- Village naming feature via `/village name <name>` command
- CommandAPI integration for command handling
- Persistent Data Container (PDC) storage for village names
- File-based UUID persistence system (`villages.yml`) for maintaining UUIDs across bell removal
- Sign display now shows village names instead of UUIDs when a name is set
- Permission system: `villages.name` (default: OP only)
- Proximity-based village detection: command finds nearest bell in player's chunk
- `/village info` command to display plugin version, village count, and storage information
- Documentation: `docs/fongi.md` - Command system guide for adding new commands
- Documentation: `docs/changelog.md` - This file

### Changed
- SignManager now accepts optional village name parameter
- Signs display "Village: [name]" when named, or "Village UUID: [uuid]" when unnamed
- VillageChunkListener now retrieves and passes village names when placing signs
- Sign placement distance increased from 1 block to 2 blocks away from bell to prevent blocking access
- Sign replacement logic: existing signs are now updated instead of being replaced when renaming villages
- UUID storage: Added file-based persistence alongside PDC to maintain UUIDs when bells are removed
- VillageManager now checks file storage when PDC doesn't contain a UUID, restoring UUIDs to new bells in the same chunk

### Technical Details

#### Command Implementation
- Uses CommandAPI (by Skepter) version 11.1.0
- Command structure: `/village name <name>`
- Requires permission: `villages.name` (default: OP)
- Detection method: Finds nearest bell block in player's current chunk

#### Data Storage
- Village names stored in PDC using NamespacedKey: `villages:village_name`
- Names persist across server restarts
- Names are stored alongside existing UUID data

#### Sign Display Logic
- If village has a name: Displays "Village: [name]" (name split across lines if needed)
- If village has no name: Displays "Village UUID: [uuid]" (UUID split across lines)
- Signs are updated automatically when a name is set
- Signs are placed 2 blocks away from the bell horizontally to prevent blocking access
- Existing signs at target locations are updated rather than replaced

#### File-based UUID Storage
- New `VillageStorage` class manages persistent UUID storage
- Storage file: `plugins/Villages/villages.yml`
- Format: `world_name -> chunkX_chunkZ -> uuid`
- UUIDs are stored by chunk coordinates, allowing UUID persistence when bells are removed
- When a new bell is placed in a chunk with an existing UUID, the UUID is restored to the bell's PDC
- Dual storage system: PDC (on bell) + File storage (by chunk) ensures maximum persistence

## [0.1.0] - Initial Release

### Added
- Automatic village detection when chunks load
- Unique UUID assignment to each village bell
- Persistent Data Container (PDC) storage for UUIDs
- Visual identification: Signs placed around bells displaying UUIDs
- Zero configuration required

### Technical Details
- Detects village bells (`Material.BELL`) when chunks load
- Stores UUIDs in PDC using NamespacedKey: `villages:village_uuid`
- Places signs on all four cardinal directions around each bell
- Signs display UUID split across multiple lines for readability
