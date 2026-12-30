package org.clockworx.villages.naming;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Builds derived WorldGuard village names, including cardinal directions when
 * several villages share one naming region.
 *
 * <p>Minecraft north is {@code -Z} and east is {@code +X}. Each village is
 * placed relative to the naming region's horizontal center:
 *
 * <ol>
 *   <li>One village in the region: {@code "{Region} Village"}</li>
 *   <li>Two or more: try 4-wind labels {@code North/South/East/West} from the
 *       dominant axis. A village within {@value #CENTER_RADIUS} blocks of the
 *       center on both axes is {@code Central}.</li>
 *   <li>If two villages share a 4-wind label, those colliding villages switch
 *       to 8-wind labels ({@code Northeast}, {@code Northwest}, and so on).</li>
 *   <li>If labels still collide, villages keep the direction word and a
 *       numeric suffix is added in UUID order: the lowest UUID keeps the
 *       unsuffixed name, the next becomes {@code " 2"}, then {@code " 3"}.</li>
 * </ol>
 *
 * <p>The result is deterministic for a given set of village ids and positions.
 */
public final class VillageDirectionNamer {

    /** Villages this close to the region center on both axes are labelled Central. */
    static final int CENTER_RADIUS = 8;

    private static final String[] EIGHT_WINDS = {
            "North", "Northeast", "East", "Southeast",
            "South", "Southwest", "West", "Northwest"
    };

    private VillageDirectionNamer() {
    }

    /**
     * One village that belongs to a naming region.
     *
     * @param id village UUID
     * @param x bell block X
     * @param z bell block Z
     */
    public record VillagePoint(UUID id, int x, int z) {
    }

    /**
     * Assigns a derived name to every village that shares a naming region.
     *
     * @param regionDisplayName formatted region name, for example {@code Westeros}
     * @param villages villages whose winning naming region is this one
     * @param centerX region center X
     * @param centerZ region center Z
     * @return map of village id to derived name
     */
    public static Map<UUID, String> assignNames(
            String regionDisplayName,
            List<VillagePoint> villages,
            int centerX,
            int centerZ
    ) {
        Map<UUID, String> names = new LinkedHashMap<>();
        if (regionDisplayName == null || regionDisplayName.isBlank() || villages == null || villages.isEmpty()) {
            return names;
        }
        List<VillagePoint> points = new ArrayList<>();
        for (VillagePoint point : villages) {
            if (point != null && point.id() != null) {
                points.add(point);
            }
        }
        if (points.isEmpty()) {
            return names;
        }
        if (points.size() == 1) {
            names.put(points.get(0).id(), regionDisplayName + " Village");
            return names;
        }

        Map<UUID, String> labels = new HashMap<>();
        Map<String, List<VillagePoint>> byFourWind = new HashMap<>();
        for (VillagePoint point : points) {
            String four = fourWind(point.x() - centerX, point.z() - centerZ);
            labels.put(point.id(), four);
            byFourWind.computeIfAbsent(four, ignored -> new ArrayList<>()).add(point);
        }

        for (List<VillagePoint> group : byFourWind.values()) {
            if (group.size() < 2) {
                continue;
            }
            for (VillagePoint point : group) {
                labels.put(point.id(), eightWind(point.x() - centerX, point.z() - centerZ));
            }
        }

        Map<String, List<VillagePoint>> byLabel = new HashMap<>();
        for (VillagePoint point : points) {
            byLabel.computeIfAbsent(labels.get(point.id()), ignored -> new ArrayList<>()).add(point);
        }
        Map<UUID, Integer> suffixes = new HashMap<>();
        for (List<VillagePoint> group : byLabel.values()) {
            if (group.size() < 2) {
                continue;
            }
            group.sort(Comparator.comparing(point -> point.id().toString()));
            for (int i = 1; i < group.size(); i++) {
                suffixes.put(group.get(i).id(), i + 1);
            }
        }

        for (VillagePoint point : points) {
            String derived = regionDisplayName + " " + labels.get(point.id()) + " Village";
            Integer suffix = suffixes.get(point.id());
            if (suffix != null) {
                derived = derived + " " + suffix;
            }
            names.put(point.id(), derived);
        }
        return names;
    }

    /**
     * Four-wind label relative to the region center. North is {@code -Z}.
     *
     * @param dx village X minus center X
     * @param dz village Z minus center Z
     * @return {@code North}, {@code South}, {@code East}, {@code West}, or {@code Central}
     */
    static String fourWind(int dx, int dz) {
        if (Math.abs(dx) <= CENTER_RADIUS && Math.abs(dz) <= CENTER_RADIUS) {
            return "Central";
        }
        if (Math.abs(dz) >= Math.abs(dx)) {
            return dz < 0 ? "North" : "South";
        }
        return dx > 0 ? "East" : "West";
    }

    /**
     * Eight-wind label relative to the region center. North is {@code -Z}.
     * Sectors are 45 degrees wide and centered on each compass point.
     *
     * @param dx village X minus center X
     * @param dz village Z minus center Z
     * @return compass label
     */
    static String eightWind(int dx, int dz) {
        if (Math.abs(dx) <= CENTER_RADIUS && Math.abs(dz) <= CENTER_RADIUS) {
            return "Central";
        }
        double angle = Math.toDegrees(Math.atan2(dx, -dz));
        if (angle < 0) {
            angle += 360.0;
        }
        int index = (int) Math.floor((angle + 22.5) / 45.0) % 8;
        return EIGHT_WINDS[index];
    }
}
