# WorldGuard village names

Villages can take their public name from the WorldGuard region that contains them. Generated three-word names stay in storage as the fallback. WorldGuard is a soft dependency: without it, or with `naming.worldguard.enabled: false`, the plugin keeps the existing generated and player-assigned names.

## What name is shown

1. A name set with `/village name <name>` is explicit. It always wins and is stored with `name_explicit`.
2. `/village name` with a blank name clears the explicit flag, writes a new generated name, and lets WorldGuard derive the display name again.
3. If the village has no explicit name and a WorldGuard region contains it, the derived name is used.
4. If no region contains it, the stored generated name is used.

Derived names are not written over the stored generated name. Signs, bell hover text (action bar while looking at the bell), BlueMap labels, welcome signs, region greeting placeholders, and VillagesAPI all read the resolved name. Vanilla bells are not `Nameable`, so hover uses the action bar rather than a tile custom name.

## Which region wins

The village bell is queried first. If the village has a boundary, the boundary center is queried too, and the better of the two winners is kept.

WorldGuard's `ApplicableRegionSet.getRegions()` is an unordered set, so Villages ranks candidates itself:

1. Ignore `__global__`, regions with volume `<= 0`, and ids that start with `village_` (this plugin's own protection cuboids).
2. Prefer the highest parent-chain depth from `ProtectedRegion.getParent()`. A child such as `westeros_docks` nested in `westeros` wins.
3. Then prefer the highest WorldGuard priority.
4. Then prefer the smallest volume.
5. Then prefer the lexicographically smallest region id so ties stay stable.

Parent depth is the explicit nesting WorldGuard admins set with `/rg setparent`. Volume alone would miss that. Priority is WorldGuard's own override. Volume is the geometric "smallest region" tie-break.

## Derived name shape

The winning region id is rendered with `naming.worldguard.display-style` (default `title-case`: `westeros_docks` → `Westeros Docks`). `naming.worldguard.display-names` can override a region id.

- One village in that region: `{Region} Village`, for example `Westeros Village`.
- Two or more villages in that same winning region: add a direction relative to the region's horizontal center.

Minecraft north is `-Z` and east is `+X`. Direction assignment:

1. Label each village with a 4-wind name from the dominant axis: `North`, `South`, `East`, `West`. A village within 8 blocks of the center on both axes is `Central`.
2. If two villages share a 4-wind label, those colliding villages switch to 8-wind labels (`Northeast`, `Northwest`, `Southeast`, `Southwest`).
3. If labels still collide, keep the direction word and add a numeric suffix in UUID order. The lowest UUID keeps the unsuffixed name (`Westeros North Village`); the next is `Westeros North Village 2`, then ` 3`.

Example: two villages, one north and one south of the `westeros` center, become `Westeros North Village` and `Westeros South Village`. The west village can still be renamed to `Westeros Docks` with `/village name`; that explicit name stays even if another village is added or removed.

When a village is added to or removed from a region, every non-explicit name in that region is derived again. Bell signs, welcome signs, and BlueMap labels are rewritten when that derived name changes.

## Caching

Resolved names are cached per village for `naming.worldguard.cache-ttl-seconds` (default 30). The cache key includes the bell and boundary center, so a moved village is resolved again. The village catalog used for direction names is refreshed with the VillagesAPI cache (about every 30 seconds). Creates, deletes, and `/village name` also update that catalog immediately. Catalog loads are generation-checked so a slower earlier load cannot replace a newer list. `/village name` refreshes VillagesAPI only after the rename is saved. WorldGuard has no stable Bukkit event for `/rg redefine`, so the TTL is what picks up runtime region edits. Config reload drops the cache.

Lookups query `RegionManager.getApplicableRegions` rather than WorldGuard's 1–2 second query cache, so a redefine is visible as soon as the Villages TTL expires.

## HyperConomy

HyperConomy's location economy currently prefers shop box, then WorldGuard region, then village, then world. VillagesAPI now returns the resolved village name: explicit name, otherwise derived district name, otherwise generated name.

A later HyperConomy pass can treat that resolved name as the village/district key. Because nested regions already collapse to the smallest containing region, `getVillageNameAt` can supply `Westeros Docks` or `Westeros North Village` without HyperConomy walking WorldGuard itself. Shop boxes should still win over the village name. WorldGuard region economies can stay above village economies when a shop is inside a priced region that is larger than the village.

## Existing data

Flyway migration `V2__Village_Name_Explicit.sql` adds `name_explicit` with the configured table prefix. Existing rows default to false, so generated names on current worlds can pick up derived district names. A village that was named by a player before this change needs `/village name` once to mark the name explicit.
