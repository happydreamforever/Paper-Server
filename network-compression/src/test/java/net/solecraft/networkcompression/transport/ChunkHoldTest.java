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

    @Test void duringTheJoinWaitEveryChunkWaitsForItsTerrainTheNearestToo() {
        var hold = new ChunkHold<String>(false);
        hold.center(10, -10);
        long wait = 60 * SECOND;
        hold.joinWait(0, wait);
        assertTrue(hold.mayWait(at(10, -10), 0), "the player's own chunk waits too");
        hold.add(at(10, -10), "chunk 10", 0);
        assertTrue(hold.mayWait(at(16, -10), 0));
        hold.add(at(16, -10), "chunk 16", 0);
        hold.append(at(16, -10), "light of 16");
        // None of the usual limits: neither the first-progress nor the per-chunk time ends it.
        assertEquals(List.of(), hold.due(ChunkHold.FAR_NANOS + ChunkHold.FIRST_NANOS, position -> false));
        assertEquals(List.of("chunk 10"), hold.due(40 * SECOND, position -> position == at(10, -10)));
        assertEquals(List.of(), hold.due(wait - 1, position -> false));
        assertEquals(-1, hold.joinNanos);
        // At its end whatever still waits goes.
        assertEquals(List.of("chunk 16", "light of 16"), hold.due(wait, position -> false));
        assertEquals(wait, hold.joinNanos);
        assertEquals(1, hold.joinReleased);
        assertEquals(1, hold.joinTimedOut);
        assertTrue(hold.isEmpty());
    }

    @Test void afterTheJoinWaitChunksWaitOnlyWhenThatIsChosen() {
        long wait = 60 * SECOND;
        var only = new ChunkHold<String>(false);
        only.center(10, -10);
        only.joinWait(0, wait);
        assertFalse(only.mayWait(at(16, -10), wait));

        var also = new ChunkHold<String>(true);
        also.center(10, -10);
        also.joinWait(0, wait);
        assertFalse(also.mayWait(at(10, -10), wait), "the nearest chunks are sent at once again");
        assertTrue(also.mayWait(at(16, -10), wait));
        also.add(at(16, -10), "chunk 16", wait);
        // It follows the usual limits, not the end of the join wait.
        assertEquals(List.of(), also.due(wait + SECOND, position -> false));
        assertEquals(wait + SECOND, also.joinNanos, "the join wait is over at the first look after its end");
        assertEquals(List.of("chunk 16"), also.due(wait + ChunkHold.FIRST_NANOS, position -> false));
        assertEquals(0, also.joinTimedOut);
    }

    @Test void withoutAJoinWaitNothingWaitsUnlessChosen() {
        var hold = new ChunkHold<String>(false);
        hold.center(10, -10);
        assertFalse(hold.mayWait(at(16, -10), 0));
        hold.joinWait(0, 0);
        assertFalse(hold.joining(0));
        assertFalse(hold.mayWait(at(16, -10), 0));
    }
}
