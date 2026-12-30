package org.clockworx.villages.naming;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Region id rendering and override map.
 */
class RegionDisplayNamesTest {

    @Test
    void titleCaseTurnsUnderscoresIntoWords() {
        assertEquals("Westeros Docks",
                RegionDisplayNames.format("westeros_docks", RegionDisplayNames.Style.TITLE_CASE, Map.of()));
    }

    @Test
    void overrideWinsOverAutomaticRendering() {
        assertEquals("King's Landing",
                RegionDisplayNames.format("kings_landing", RegionDisplayNames.Style.TITLE_CASE,
                        Map.of("kings_landing", "King's Landing")));
    }

    @Test
    void rawAndLowerStyles() {
        assertEquals("westeros_docks",
                RegionDisplayNames.format("westeros_docks", RegionDisplayNames.Style.RAW, Map.of()));
        assertEquals("westeros docks",
                RegionDisplayNames.format("westeros_docks", RegionDisplayNames.Style.LOWER, Map.of()));
    }
}
