package net.solecraft.networkcompression.transport;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;
import org.junit.jupiter.api.Test;

class PartialChunksTest {
    private static final long SECOND = 1_000_000_000L;
    private static final LongPredicate NO = position -> false;

    private static long at(int x, int z) { return ((long) z << 32) | (x & 0xffffffffL); }

    /** Everything asked for in ten checks a second from {@code from} to {@code to} seconds. */
    private static List<Long> run(PartialChunks chunks, double from, double to, int x, LongPredicate known, LongPredicate awaited) {
        List<Long> all = new ArrayList<>();
        for (long tick = Math.round(from * 10); tick < Math.round(to * 10); tick++) {
            for (long position : chunks.due(tick * SECOND / 10, x, 0, known, awaited)) {
                all.add(position);
                chunks.forget(position); // it arrived
            }
        }
        return all;
    }

    @Test void aChunkNextToThePlayerIsAskedForAtOnce() {
        var chunks = new PartialChunks(2);
        chunks.sent(at(6, 0), 0);
        assertEquals(List.of(), chunks.due(1, 0, 0, NO, NO));
        assertEquals(List.of(at(6, 0)), chunks.due(2, 5, 0, NO, NO));
        // Asked once; again only if it never arrives.
        assertEquals(List.of(), chunks.due(3, 5, 0, NO, NO));
        assertEquals(List.of(at(6, 0)), chunks.due(3 + PartialChunks.RETRY_AFTER, 5, 0, NO, NO));
        assertArrayEquals(new long[] {2, 0, 0}, chunks.asked());
    }

    @Test void othersWaitAndThenFollowNearestFirstAtTheSetRate() {
        var chunks = new PartialChunks(2);
        for (int x = 20; x >= 3; x--) chunks.sent(at(x, 0), 0);
        assertEquals(List.of(), run(chunks, 0, 9.9, 0, NO, NO));
        List<Long> first = run(chunks, 10, 13, 0, NO, NO);
        assertTrue(first.size() >= 5 && first.size() <= 8, "two a second, " + first.size());
        assertEquals(List.of(at(3, 0), at(4, 0), at(5, 0)), first.subList(0, 3));
        assertEquals(18 - first.size(), chunks.size());
    }

    @Test void aChunkTwoAwayDoesNotWaitAsLong() {
        var chunks = new PartialChunks(2);
        chunks.sent(at(2, 0), 0);
        chunks.sent(at(9, 0), 0);
        assertEquals(List.of(at(2, 0)), run(chunks, 0, 9, 0, NO, position -> true));
    }

    @Test void predictedChunksFollowAtOnceAndFaster() {
        var chunks = new PartialChunks(2);
        for (int x = 3; x < 43; x++) chunks.sent(at(x, 0), 0);
        List<Long> sent = run(chunks, 2, 4, 0, position -> true, NO);
        assertTrue(sent.size() >= 20, "about thirteen a second, " + sent.size());
        assertEquals(sent.size(), chunks.asked()[1]);
    }

    @Test void completingWaitsWhileChunksStillArriveButNotForLong() {
        var chunks = new PartialChunks(5);
        chunks.sent(at(7, 0), 0);
        List<Long> sent = new ArrayList<>();
        // Another chunk arrives every second.
        for (int second = 1; second <= 15; second++) {
            sent.addAll(run(chunks, second - 1, second, 0, position -> true, NO));
            if (second == 9) assertEquals(List.of(), sent);
            chunks.sent(at(7 + second, 0), second * SECOND);
        }
        assertTrue(sent.contains(at(7, 0)), "asked for after at most ten seconds: " + sent);
        assertFalse(sent.contains(at(21, 0)), "the youngest still waits");
    }

    @Test void anAwaitedPredictionIsWaitedForLonger() {
        var chunks = new PartialChunks(2);
        chunks.sent(at(7, 0), 0);
        assertEquals(List.of(), run(chunks, 0, 29, 0, NO, position -> true));
        assertEquals(List.of(at(7, 0)), run(chunks, 29, 32, 0, NO, position -> true));
    }

    @Test void forgottenChunksAreNeverAskedFor() {
        var chunks = new PartialChunks(5);
        chunks.sent(at(1, 0), 0);
        chunks.sent(at(8, 0), 0);
        chunks.forget(at(1, 0));
        assertFalse(chunks.contains(at(1, 0)));
        chunks.clear();
        assertEquals(List.of(), run(chunks, 0, 40, 0, position -> true, NO));
    }

    @Test void negativeCoordinatesMeasureDistance() {
        assertEquals(1, PartialChunks.distance(at(-4, -7), -5, -6));
        assertEquals(9, PartialChunks.distance(at(-4, 3), 0, -6));
    }
}
