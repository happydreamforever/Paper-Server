package net.solecraft.networkcompression.baseline;

import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;

/**
 * How this server computes random decimal numbers. A server compiled from decompiled game code that lost a
 * cast rounds {@code nextDouble} to a float, so its terrain differs from the official game's in a few blocks
 * of many chunks. A client is told, and computes its own terrain the same way. Found by asking, so a
 * corrected server needs no change here.
 */
public final class RandomPrecision {
    /** Bit set when that generator's {@code nextDouble} is computed in single precision. */
    public static final int SINGLE_XOROSHIRO = 1, SINGLE_LEGACY = 2;
    private static final long SEED = 8675309L;
    private static final int SAMPLES = 32;
    private static final int DETECTED = detect();

    private RandomPrecision() {}

    public static int flags() { return DETECTED; }

    private static int detect() {
        int flags = 0;
        var modern = new XoroshiroRandomSource(SEED);
        var modernBits = new XoroshiroRandomSource(SEED);
        var legacy = new LegacyRandomSource(SEED);
        var legacyBits = new LegacyRandomSource(SEED);
        for (int i = 0; i < SAMPLES; i++) {
            long bits = modernBits.nextLong() >>> 11;
            double value = modern.nextDouble();
            if (value == (double) ((float) bits * 1.110223E-16F) && value != bits * 0x1.0p-53) flags |= SINGLE_XOROSHIRO;
            long old = ((long) legacyBits.next(26) << 27) + legacyBits.next(27);
            value = legacy.nextDouble();
            if (value == (double) ((float) old * 1.110223E-16F) && value != old * 0x1.0p-53) flags |= SINGLE_LEGACY;
        }
        return flags;
    }
}
