# Villages Public API

Other plugins can ask Villages which named village contains a block. HyperConomy uses this API to switch a player's economy when they enter a village.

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

## `getVillageNameAt`

```java
String getVillageNameAt(String worldName, int x, int y, int z);
```

Returns the village name when the block is inside a named village boundary. Returns `null` when:

- the block is outside every village
- the matching village has no name yet
- the world name is missing

Lookups read an in-memory cache that Villages refreshes about every 30 seconds. Callers may invoke this on the server thread.

## Required plugin name

The Bukkit plugin name is `Villages`. Storage may be YAML, SQLite, or MySQL (`villages_` table prefix by default). Consumers should use this API and should not query those tables directly.
