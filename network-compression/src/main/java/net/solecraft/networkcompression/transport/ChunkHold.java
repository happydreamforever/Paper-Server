package net.solecraft.networkcompression.transport;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongPredicate;

/**
 * Chunks that are worth a short wait: one sent as its differences from terrain the client generated itself
 * costs about a tenth of one sent before that terrain exists (as right after a join or a long teleport).
 * Such a chunk waits here, together with every later packet about it, until both ends hold the terrain, the
 * player comes near, or its time is up. When nothing becomes ready any more (a client too slow to keep up),
 * everything is sent and holding pauses for a while. Positions are packed chunk coordinates (z high, x low);
 * times are nanoseconds. Not thread-safe: the connection's event loop owns it.
 */
final class ChunkHold<P> {
    /** Chunks this close to the player never wait. */
    static final int NEAR = 1;
    /** Most chunks held at once; beyond that new ones are sent straight away. */
    static final int MAX_CHUNKS = 1024;
    private static final long SECOND = 1_000_000_000L;
    /** Longest wait of a chunk next to the near ones, and of any other. */
    static final long NEIGHBOUR_NANOS = 6 * SECOND, FAR_NANOS = 30 * SECOND;
    /** Longest time without anything becoming ready: before the first (a joining client is still starting) and after. */
    static final long FIRST_NANOS = 25 * SECOND, STALL_NANOS = 12 * SECOND;
    static final long PAUSE_NANOS = 60 * SECOND;

    private static final class Waiting<P> {
        final long since;
        final List<P> packets = new ArrayList<>(1);
        Waiting(long since) { this.since = since; }
    }

    private final Map<Long, Waiting<P>> waiting = new LinkedHashMap<>();
    private int centerX, centerZ;
    /** The last time a held chunk became ready, or since when chunks have been waiting for the first one. */
    private long progressed, pausedUntil;
    private boolean anyReady, paused;
    long released, timedOut;

    void center(int chunkX, int chunkZ) {
        centerX = chunkX;
        centerZ = chunkZ;
    }

    private int distance(long position) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(Math.abs((long) (int) position - centerX), Math.abs((long) (int) (position >> 32) - centerZ)));
    }

    /** Whether a new chunk at this position may be held at all. */
    boolean mayWait(long position, long now) {
        if (paused && now - pausedUntil < 0) return false;
        paused = false;
        return waiting.size() < MAX_CHUNKS && distance(position) > NEAR;
    }

    void add(long position, P packet, long now) {
        if (waiting.isEmpty()) {
            progressed = now;
            anyReady = false;
        }
        waiting.computeIfAbsent(position, key -> new Waiting<>(now)).packets.add(packet);
    }

    boolean holds(long position) { return waiting.containsKey(position); }

    boolean isEmpty() { return waiting.isEmpty(); }

    /** Another packet about a held chunk: it follows the chunk. */
    void append(long position, P packet) { waiting.get(position).packets.add(packet); }

    /** Takes a held chunk's packets out, in order; empty when it is not held. */
    List<P> take(long position) {
        Waiting<P> found = waiting.remove(position);
        return found == null ? List.of() : found.packets;
    }

    List<P> takeAll() {
        List<P> all = new ArrayList<>();
        waiting.values().forEach(chunk -> all.addAll(chunk.packets));
        waiting.clear();
        return all;
    }

    /** The packets of every chunk to send now, nearest chunk first. */
    List<P> due(long now, LongPredicate ready) {
        if (waiting.isEmpty()) return List.of();
        List<Long> send = new ArrayList<>();
        for (var entry : waiting.entrySet()) {
            long position = entry.getKey();
            int distance = distance(position);
            if (distance <= NEAR) send.add(position);
            else if (ready.test(position)) {
                send.add(position);
                progressed = now;
                anyReady = true;
                released++;
            } else if (now - entry.getValue().since >= (distance <= NEAR + 1 ? NEIGHBOUR_NANOS : FAR_NANOS)) {
                send.add(position);
                timedOut++;
            }
        }
        if (now - progressed >= (anyReady ? STALL_NANOS : FIRST_NANOS)) {
            paused = true;
            pausedUntil = now + PAUSE_NANOS;
            for (long position : waiting.keySet()) if (!send.contains(position)) {
                send.add(position);
                timedOut++;
            }
        }
        send.sort(Comparator.comparingInt(this::distance));
        List<P> packets = new ArrayList<>();
        for (long position : send) packets.addAll(take(position));
        return packets;
    }
}
