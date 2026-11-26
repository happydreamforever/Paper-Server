package net.solecraft.networkcompression.baseline;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import org.junit.jupiter.api.Test;

class RandomPrecisionTest {
    /** Whatever this server build does, the flag says so. */
    @Test void theFlagMatchesWhatTheServerComputes() {
        long bits = new XoroshiroRandomSource(42).nextLong() >>> 11;
        boolean official = new XoroshiroRandomSource(42).nextDouble() == bits * 0x1.0p-53;
        assertEquals(!official, (RandomPrecision.flags() & RandomPrecision.SINGLE_XOROSHIRO) != 0);
    }
}
