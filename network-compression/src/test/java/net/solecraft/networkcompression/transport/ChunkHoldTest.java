package net.solecraft.networkcompression.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ChunkHoldTest {
    private static final long SECOND = 1_000_000_000L;

    private static long at(int x, int z) { return ((long) z << 32) | (x & 0xffffffffL); }

    private static ChunkHold<String> holding(long now, long... positions) {
        var hold = new ChunkHold<String>();
        hold.center(10, -10);
        for (long position : positions) {
            assertTrue(hold.mayWait(position, now));
            hold.add(position, "chunk " + (int) position, now);
        }
        return hold;
    }

    @Test void onlyTheNearestChunksNeverWait() {
        var hold = new ChunkHold<String>();
        hold.center(10, -10);
        assertFalse(hold.mayWait(at(11, -11), 0));
        assertTrue(hold.mayWait(at(12, -10), 0));
    }

    @Test void aReadyChunkLeavesWithEverythingThatFollowedIt() {
        var hold = holding(0, at(14, -10), at(15, -10));
        hold.append(at(15, -10), "light of 15");
        assertEquals(List.of(), hold.due(SECOND, position -> false));
        assertEquals(List.of("chunk 15", "light of 15"), hold.due(2 * SECOND, position -> position == at(15, -10)));
        assertTrue(hold.holds(at(14, -10)));
        assertFalse(hold.holds(at(15, -10)));
    }

    @Test void chunksLeaveNearestFirstAndWhenThePlayerComesClose() {
        var hold = holding(0, at(16, -10), at(13, -10), at(14, -10));
        hold.center(12, -10);
        assertEquals(List.of("chunk 13"), hold.due(SECOND, position -> false));
        assertEquals(List.of("chunk 14", "chunk 16"), hold.due(SECOND, position -> true));
    }

    @Test void aChunkWaitsOnlySoLong() {
        var hold = holding(0, at(12, -10), at(16, -10), at(17, -10));
        Set<Long> ready = new java.util.HashSet<>();
        assertEquals(List.of("chunk 12"), hold.due(ChunkHold.NEIGHBOUR_NANOS, ready::contains));
        // Something keeps getting ready, so the far chunk gets its full time.
        for (long now = ChunkHold.NEIGHBOUR_NANOS; now < ChunkHold.FAR_NANOS; now += 5 * SECOND) {
            long other = at(40 + (int) (now / SECOND), -10);
            hold.add(other, "other", now);
            ready.add(other);
            assertEquals(List.of("other"), hold.due(now, ready::contains));
        }
        assertEquals(List.of("chunk 16", "chunk 17"), hold.due(ChunkHold.FAR_NANOS, ready::contains));
    }

    @Test void withoutProgressEverythingGoesAndHoldingPauses() {
        var hold = holding(0, at(16, -10), at(17, -10));
        assertEquals(List.of(), hold.due(ChunkHold.FIRST_NANOS - 1, position -> false));
        assertEquals(List.of("chunk 16", "chunk 17"), hold.due(ChunkHold.FIRST_NANOS, position -> false));
        assertFalse(hold.mayWait(at(18, -10), ChunkHold.FIRST_NANOS + SECOND));
        assertTrue(hold.mayWait(at(18, -10), ChunkHold.FIRST_NANOS + ChunkHold.PAUSE_NANOS));
    }

    @Test void afterTheFirstReadyChunkAShorterStallIsEnough() {
        var hold = holding(0, at(16, -10), at(17, -10));
        assertEquals(List.of("chunk 16"), hold.due(SECOND, position -> position == at(16, -10)));
        assertEquals(List.of(), hold.due(ChunkHold.STALL_NANOS, position -> false));
        assertEquals(List.of("chunk 17"), hold.due(SECOND + ChunkHold.STALL_NANOS, position -> false));
    }

    @Test void aForgottenChunkIsDroppedAndAWorldChangeEmptiesTheHold() {
        var hold = holding(0, at(16, -10), at(17, -10), at(18, -10));
        assertEquals(List.of("chunk 17"), hold.take(at(17, -10)));
        assertEquals(List.of(), hold.take(at(17, -10)));
        assertEquals(List.of("chunk 16", "chunk 18"), hold.takeAll());
        assertTrue(hold.isEmpty());
    }
}
