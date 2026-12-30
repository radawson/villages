package org.clockworx.villages.naming;

/**
 * Block counts for WorldGuard naming regions.
 *
 * <p>WorldGuard's {@code ProtectedRegion.volume()} returns an {@code int}. Cuboids
 * already saturate at {@link Integer#MAX_VALUE} instead of wrapping, but two
 * huge regions would then tie on that sentinel. Computing the axis-aligned
 * volume as a {@code long} keeps the smallest-volume tie-break honest for
 * large districts. Multiplication saturates at {@link Long#MAX_VALUE} so a
 * world-sized box cannot overflow into a negative count.
 */
public final class RegionVolumes {

    private RegionVolumes() {
    }

    /**
     * Inclusive block volume of an axis-aligned box.
     *
     * @param minX minimum block X
     * @param minY minimum block Y
     * @param minZ minimum block Z
     * @param maxX maximum block X
     * @param maxY maximum block Y
     * @param maxZ maximum block Z
     * @return volume in blocks, {@code 0} when any edge is inverted, or
     *         {@link Long#MAX_VALUE} when the product does not fit in a long
     */
    public static long cuboidVolume(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        long dx = (long) maxX - (long) minX + 1L;
        long dy = (long) maxY - (long) minY + 1L;
        long dz = (long) maxZ - (long) minZ + 1L;
        if (dx <= 0L || dy <= 0L || dz <= 0L) {
            return 0L;
        }
        try {
            return Math.multiplyExact(Math.multiplyExact(dx, dy), dz);
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }
}
