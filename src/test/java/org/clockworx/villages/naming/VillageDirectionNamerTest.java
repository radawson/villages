package org.clockworx.villages.naming;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Derived names for one village and for several villages in one region.
 * Minecraft north is {@code -Z}.
 */
class VillageDirectionNamerTest {

    private static final UUID NORTH_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID SOUTH_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID EAST_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID OTHER_NORTH_ID = UUID.fromString("00000000-0000-0000-0000-000000000004");

    @Test
    void loneVillageGetsRegionVillageSuffix() {
        Map<UUID, String> names = VillageDirectionNamer.assignNames(
                "Westeros",
                List.of(new VillageDirectionNamer.VillagePoint(NORTH_ID, 0, 0)),
                0,
                0);
        assertEquals("Westeros Village", names.get(NORTH_ID));
    }

    @Test
    void northAndSouthVillagesGetCardinalNames() {
        // North is -Z, south is +Z.
        Map<UUID, String> names = VillageDirectionNamer.assignNames(
                "Westeros",
                List.of(
                        new VillageDirectionNamer.VillagePoint(NORTH_ID, 0, -40),
                        new VillageDirectionNamer.VillagePoint(SOUTH_ID, 0, 40)
                ),
                0,
                0);
        assertEquals("Westeros North Village", names.get(NORTH_ID));
        assertEquals("Westeros South Village", names.get(SOUTH_ID));
    }

    @Test
    void collidingFourWindLabelsUpgradeToEightWind() {
        // Both villages are north of center, but one is also east.
        Map<UUID, String> names = VillageDirectionNamer.assignNames(
                "Westeros",
                List.of(
                        new VillageDirectionNamer.VillagePoint(NORTH_ID, 0, -40),
                        new VillageDirectionNamer.VillagePoint(EAST_ID, 40, -40)
                ),
                0,
                0);
        assertEquals("Westeros North Village", names.get(NORTH_ID));
        assertEquals("Westeros Northeast Village", names.get(EAST_ID));
    }

    @Test
    void remainingCollisionsGetNumericSuffixByUuid() {
        Map<UUID, String> names = VillageDirectionNamer.assignNames(
                "Westeros",
                List.of(
                        new VillageDirectionNamer.VillagePoint(NORTH_ID, 0, -40),
                        new VillageDirectionNamer.VillagePoint(OTHER_NORTH_ID, 1, -50)
                ),
                0,
                0);
        assertEquals("Westeros North Village", names.get(NORTH_ID));
        assertEquals("Westeros North Village 2", names.get(OTHER_NORTH_ID));
    }
}
