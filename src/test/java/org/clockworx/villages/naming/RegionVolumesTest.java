package org.clockworx.villages.naming;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Long volumes for WorldGuard naming boxes that overflow a 32-bit count.
 */
class RegionVolumesTest {

    @Test
    void cuboidLargerThanIntMaxKeepsTrueBlockCount() {
        // 2000 x 384 x 3000 = 2_304_000_000, which does not fit in a signed int.
        long volume = RegionVolumes.cuboidVolume(0, 0, 0, 1999, 383, 2999);
        assertEquals(2_304_000_000L, volume);
    }

    @Test
    void invertedBoxHasZeroVolume() {
        assertEquals(0L, RegionVolumes.cuboidVolume(10, 0, 0, 0, 10, 10));
    }
}
