package org.clockworx.villages.naming;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Nesting, ignore, and tie-break rules for WorldGuard village naming.
 */
class RegionContainmentSelectorTest {

    @Test
    void nestedDistrictBeatsParentKingdom() {
        RegionCandidate westeros = region("westeros", 0, 10, 1_000_000);
        RegionCandidate docks = region("westeros_docks", 1, 0, 20_000);
        RegionCandidate winner = RegionContainmentSelector.select(List.of(westeros, docks));
        assertEquals("westeros_docks", winner.id());
    }

    @Test
    void higherPriorityWinsWhenDepthTies() {
        RegionCandidate low = region("market", 0, 1, 500);
        RegionCandidate high = region("square", 0, 5, 800);
        RegionCandidate winner = RegionContainmentSelector.select(List.of(low, high));
        assertEquals("square", winner.id());
    }

    @Test
    void smallerVolumeWinsWhenDepthAndPriorityTie() {
        RegionCandidate large = region("fields", 0, 0, 9000);
        RegionCandidate small = region("farm", 0, 0, 400);
        RegionCandidate winner = RegionContainmentSelector.select(List.of(large, small));
        assertEquals("farm", winner.id());
    }

    @Test
    void smallerLongVolumeWinsWhenWorldGuardIntWouldSaturate() {
        // Two districts larger than Integer.MAX_VALUE must still compare by true size.
        RegionCandidate huge = region("kingdom", 0, 0, 3_000_000_000L);
        RegionCandidate large = region("province", 0, 0, 2_200_000_000L);
        RegionCandidate winner = RegionContainmentSelector.select(List.of(huge, large));
        assertEquals("province", winner.id());
    }

    @Test
    void ignoresGlobalVillageAndZeroVolumeRegions() {
        assertFalse(RegionContainmentSelector.isNameableRegion("__global__", 0));
        assertFalse(RegionContainmentSelector.isNameableRegion("village_green_meadow", 100));
        assertFalse(RegionContainmentSelector.isNameableRegion("template", 0));
        assertTrue(RegionContainmentSelector.isNameableRegion("westeros", 100));
        RegionCandidate winner = RegionContainmentSelector.select(List.of(
                region("__global__", 0, 0, 0),
                region("village_generated", 0, 10, 50)
        ));
        assertNull(winner);
    }

    private static RegionCandidate region(String id, int depth, int priority, long volume) {
        return new RegionCandidate(id, depth, priority, volume, 0, 0, 10, 10);
    }
}
