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
 * everything is sent and holding pauses for a while.
 *
 * <p>Right after a join the client first gets time to generate its terrain: until {@link #joinWait} ends, every new
 * chunk waits, the nearest ones too, without the limits above, and leaves as soon as its terrain is ready; what
 * still waits at the end is sent then. After that, chunks wait in the way above only when {@code holdAfterJoin}.
 * Positions are packed chunk coordinates (z high, x low); times are nanoseconds. Not thread-safe: the connection's
 * event loop owns it.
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
        /** Added during the join wait: waits for its terrain until that ends, however near. */
        final boolean join;
        final List<P> packets = new ArrayList<>(1);
        Waiting(long since, boolean join) { this.since = since; this.join = join; }
    }

    private final Map<Long, Waiting<P>> waiting = new LinkedHashMap<>();
    /** Waiting chunks that were added outside the join wait. */
    private int usual;
    private int centerX, centerZ;
    /** The last time a held chunk became ready, or since when chunks have been waiting for the first one. */
    private long progressed, pausedUntil;
    private boolean anyReady, paused;
    long released, timedOut;
    /** Whether chunks also wait after the join wait (transport.near-terrain-first). */
    private final boolean holdAfterJoin;
    private boolean joining;
    private long joinStarted, joinUntil;
    /** Chunks that waited during the join wait: left once their terrain was ready, or when it ended. */
    long joinReleased, joinTimedOut;
    /** How long the join wait lasted, or -1 while it lasts or when it never began. */
    long joinNanos = -1;

    ChunkHold() { this(true); }

    ChunkHold(boolean holdAfterJoin) { this.holdAfterJoin = holdAfterJoin; }

    /** From now until {@code nanos} later, every new chunk waits for its terrain. Nothing happens for 0 or less. */
    void joinWait(long now, long nanos) {
        if (nanos <= 0) return;
        joining = true;
        joinStarted = now;
        joinUntil = now + nanos;
    }

    /** Whether the join wait still lasts. */
    boolean joining(long now) { return joining && now - joinUntil < 0; }

    void center(int chunkX, int chunkZ) {
        centerX = chunkX;
        centerZ = chunkZ;
    }

    private int distance(long position) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(Math.abs((long) (int) position - centerX), Math.abs((long) (int) (position >> 32) - centerZ)));
    }

    /** Whether a new chunk at this position may be held at all. */
    boolean mayWait(long position, long now) {
        if (joining(now)) return waiting.size() < MAX_CHUNKS;
        if (!holdAfterJoin) return false;
        if (paused && now - pausedUntil < 0) return false;
        paused = false;
        return waiting.size() < MAX_CHUNKS && distance(position) > NEAR;
    }

    void add(long position, P packet, long now) {
        boolean join = joining(now);
        if (!join && usual == 0) {
            progressed = now;
            anyReady = false;
        }
        waiting.computeIfAbsent(position, key -> {
            if (!join) usual++;
            return new Waiting<>(now, join);
        }).packets.add(packet);
    }

    boolean holds(long position) { return waiting.containsKey(position); }

    boolean isEmpty() { return waiting.isEmpty(); }

    /** Another packet about a held chunk: it follows the chunk. */
    void append(long position, P packet) { waiting.get(position).packets.add(packet); }

    /** Takes a held chunk's packets out, in order; empty when it is not held. */
    List<P> take(long position) {
        Waiting<P> found = waiting.remove(position);
        if (found == null) return List.of();
        if (!found.join) usual--;
        return found.packets;
    }

    List<P> takeAll() {
        List<P> all = new ArrayList<>();
        waiting.values().forEach(chunk -> all.addAll(chunk.packets));
        waiting.clear();
        usual = 0;
        return all;
    }

    /** The packets of every chunk to send now, nearest chunk first. */
    List<P> due(long now, LongPredicate ready) {
        if (joining && !joining(now)) endJoinWait(now);
        if (waiting.isEmpty()) return List.of();
        List<Long> send = new ArrayList<>();
        for (var entry : waiting.entrySet()) {
            long position = entry.getKey();
            if (entry.getValue().join) {
                if (ready.test(position)) joinReleased++;
                else if (!joining) joinTimedOut++;
                else continue;
                send.add(position);
                continue;
            }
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
        if (usual > 0 && now - progressed >= (anyReady ? STALL_NANOS : FIRST_NANOS)) {
            paused = true;
            pausedUntil = now + PAUSE_NANOS;
            for (var entry : waiting.entrySet()) if (!entry.getValue().join && !send.contains(entry.getKey())) {
                send.add(entry.getKey());
                timedOut++;
            }
        }
        return packets(send);
    }

    /** Ends the join wait now; chunks still waiting for it leave at the next {@link #due}. */
    void endJoinWait(long now) {
        if (!joining) return;
        joining = false;
        joinNanos = now - joinStarted;
    }

    private List<P> packets(List<Long> send) {
        send.sort(Comparator.comparingInt(this::distance));
        List<P> packets = new ArrayList<>();
        for (long position : send) packets.addAll(take(position));
        return packets;
    }
}
