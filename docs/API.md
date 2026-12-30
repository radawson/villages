# Villages Public API

Other plugins can ask Villages which village contains a block. HyperConomy uses this API to switch a player's economy when they enter a village.

## Service registration

When Villages enables, it registers `org.clockworx.villages.api.VillagesAPI` with Bukkit's `ServicesManager`. Soft-depend on `Villages` and load after it.

```java
RegisteredServiceProvider<VillagesAPI> registration =
        Bukkit.getServicesManager().getRegistration(VillagesAPI.class);
if (registration != null) {
    String village = registration.getProvider()
            .getVillageNameAt(world.getName(), x, y, z);
}
```

## `getVillageAt`

```java
VillagePresence getVillageAt(String worldName, int x, int y, int z);
```

Returns the village UUID and resolved name for the block. `getName()` is `null` when the village has no explicit name, no generated name, and no WorldGuard-derived name. HyperConomy uses the name when present, and the UUID when `economy.location.unnamed-villages` is true.

## `getVillageNameAt`

```java
String getVillageNameAt(String worldName, int x, int y, int z);
```

Returns the resolved village name when the block is inside a named village boundary. The resolved name is an explicit `/village name` value when one is set; otherwise a WorldGuard-derived district name when naming is enabled; otherwise the stored generated name. Returns `null` when:

- the block is outside every village
- the matching village has no name yet
- the world name is missing

```java
String getVillageNameAt(String worldName, int x, int y, int z, boolean includeUnnamed);
```

When `includeUnnamed` is `true`, an unnamed village returns its UUID. A stored name equal to the village UUID is treated as unnamed. Named villages still return their name, and a named village wins if it overlaps an unnamed one. When named boundaries overlap, the smaller village wins. HyperConomy passes `economy.location.unnamed-villages` as this flag.

The service is registered after the first cache load finishes, so callers do not see an empty cache during startup.

Lookups read an in-memory cache that Villages refreshes about every 30 seconds. Callers may invoke this on the server thread.

## Required plugin name

The Bukkit plugin name is `Villages`. Storage may be YAML, SQLite, or MySQL (`villages_` table prefix by default). Consumers should use this API and should not query those tables directly.
