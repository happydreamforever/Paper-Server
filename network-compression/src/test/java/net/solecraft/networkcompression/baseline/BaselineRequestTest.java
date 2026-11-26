package net.solecraft.networkcompression.baseline;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class BaselineRequestTest {
    @Test void onlyRegionsNearThePlayerAreGeneratedInTheOrderAsked() {
        long here = BaselineWorld.regionKey(5, -3), beside = BaselineWorld.regionKey(8, -3);
        long far = BaselineWorld.regionKey(500, -3), farOtherWay = BaselineWorld.regionKey(5, 900);
        long extreme = BaselineWorld.regionKey(Integer.MIN_VALUE, Integer.MAX_VALUE);
        // The player stands in chunk 44,-20, inside region 5,-3.
        assertArrayEquals(new long[] {beside, here},
            BaselineWorld.nearby(new long[] {far, beside, extreme, here, farOtherWay}, 44, -20, 5));
    }

    @Test void aLongRequestIsCutShort() {
        long[] many = LongStream.range(0, 64).map(i -> BaselineWorld.regionKey((int) i % 8, (int) i / 8)).toArray();
        assertEquals(24, BaselineWorld.nearby(many, 32, 32, 10).length);
    }
}
