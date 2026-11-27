package net.solecraft.networkcompression.transport;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongPredicate;

/**
 * The chunks one client holds without their hidden terrain, and when each is to be sent whole. A chunk the
 * player comes next to is completed at once. The others stay out of the way while new chunks are still
 * arriving, for a while. Then one the client can predict by itself, which costs little to complete, follows as
 * soon as that is so; the rest wait a while for that and then follow a few at a time, the nearest first.
 * Event loop only.
 */
final class PartialChunks {
    /** Chunks this close to the player (in either direction) are never left partial. */
    static final int FULL_WITHIN = 1;
    /** Chunks this close are completed soon whether or not they can be predicted. */
    static final int SOON_WITHIN = 2;
    static final long SOON_AFTER = 3_000_000_000L, AFTER = 10_000_000_000L;
    /** How long a chunk waits for a prediction that is on its way. */
    static final long AWAITED_AFTER = 30_000_000_000L;
    /** Chunks count as still arriving for this long after the last one; see {@link #AFTER} for the most it delays. */
    static final long QUIET = 2_000_000_000L;
    /** A chunk asked for that never arrived is asked for again after this long. */
    static final long RETRY_AFTER = 5_000_000_000L;
    /** What completing a predicted chunk costs, next to one sent from scratch. */
    private static final double PREDICTED_COST = 0.15;

    private static final class Waiting {
        final long since;
        long asked;
        boolean wasAsked;
        Waiting(long since) { this.since = since; }
    }

    private final Map<Long, Waiting> waiting = new LinkedHashMap<>();
    /** Chunks per second completed from scratch. */
    private final int rate;
    private double allowance;
    private long last, lastSent;
    private boolean started;
    private long near, predicted, later;

    PartialChunks(int rate) { this.rate = Math.max(1, rate); }

    void sent(long position, long now) {
        waiting.put(position, new Waiting(now));
        lastSent = now;
    }

    /** The client now holds the whole chunk, or none of it. */
    void forget(long position) { waiting.remove(position); }

    void clear() { waiting.clear(); }

    boolean contains(long position) { return waiting.containsKey(position); }

    int size() { return waiting.size(); }

    /** How many chunks were asked for because the player came near, because they were predicted, and after waiting. */
    long[] asked() { return new long[] {near, predicted, later}; }

    /**
     * The chunks to send whole now.
     *
     * @param known   whether the client's prediction of a chunk can be used already
     * @param awaited whether it is on its way
     */
    List<Long> due(long now, int chunkX, int chunkZ, LongPredicate known, LongPredicate awaited) {
        // At most one second's worth is saved up.
        allowance = started ? Math.min(rate, allowance + (now - last) / 1e9 * rate) : 0;
        started = true;
        last = now;
        List<Long> due = new ArrayList<>();
        if (waiting.isEmpty()) return due;
        List<Map.Entry<Long, Waiting>> rest = new ArrayList<>();
        for (Map.Entry<Long, Waiting> entry : waiting.entrySet()) {
            Waiting chunk = entry.getValue();
            if (chunk.wasAsked && now - chunk.asked < RETRY_AFTER) continue;
            if (distance(entry.getKey(), chunkX, chunkZ) <= FULL_WITHIN) {
                due.add(entry.getKey());
                ask(chunk, now);
                near++;
            } else rest.add(entry);
        }
        boolean arriving = now - lastSent < QUIET;
        // Stable, so chunks equally far keep the order they were sent in.
        rest.sort(Comparator.comparingInt(entry -> distance(entry.getKey(), chunkX, chunkZ)));
        for (Map.Entry<Long, Waiting> entry : rest) {
            long position = entry.getKey();
            Waiting chunk = entry.getValue();
            if (arriving && now - chunk.since < AFTER) continue;
            boolean cheap = known.test(position);
            if (!cheap) {
                long wait = distance(position, chunkX, chunkZ) <= SOON_WITHIN ? SOON_AFTER
                    : awaited.test(position) ? AWAITED_AFTER : AFTER;
                if (now - chunk.since < wait) continue;
            }
            double cost = cheap ? PREDICTED_COST : 1;
            if (allowance < cost) continue;
            allowance -= cost;
            due.add(position);
            ask(chunk, now);
            if (cheap) predicted++;
            else later++;
        }
        return due;
    }

    private static void ask(Waiting chunk, long now) {
        chunk.asked = now;
        chunk.wasAsked = true;
    }

    static int distance(long position, int chunkX, int chunkZ) {
        return Math.max(Math.abs((int) position - chunkX), Math.abs((int) (position >> 32) - chunkZ));
    }
}
