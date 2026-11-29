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
 * <p>Right after a join ({@link #joinWait}) or a teleport ({@link #teleportWait}) both ends first get time to
 * generate the terrain: until that wait ends, every new chunk waits, the nearest ones too, without the limits
 * above, and leaves as soon as its terrain is ready; what still waits at the end is sent then. Outside those
 * waits, chunks wait in the way above only when {@code holdOtherwise}.
 * Positions are packed chunk coordinates (z high, x low); times are nanoseconds. Not thread-safe: the connection's
 * event loop owns it.
 */
final class ChunkHold<P> {
    /** Chunks this close to the player never wait, except during a join or teleport wait. */
    static final int NEAR = 1;
    /** Most chunks held at once; beyond that new ones are sent straight away. */
    static final int MAX_CHUNKS = 1024;
    private static final long SECOND = 1_000_000_000L;
    /** Longest wait of a chunk next to the near ones, and of any other. */
    static final long NEIGHBOUR_NANOS = 6 * SECOND, FAR_NANOS = 30 * SECOND;
    /** Longest time without anything becoming ready: before the first (a joining client is still starting) and after. */
    static final long FIRST_NANOS = 25 * SECOND, STALL_NANOS = 12 * SECOND;
    static final long PAUSE_NANOS = 60 * SECOND;
    /** Kinds of wait: none (the usual holding), after a join, after a teleport. */
    static final int USUAL = 0, JOIN = 1, TELEPORT = 2;

    private static final class Waiting<P> {
        final long since;
        /** The wait it was added in ({@link #JOIN}, {@link #TELEPORT}), or {@link #USUAL}. */
        final int kind;
        final List<P> packets = new ArrayList<>(1);
        Waiting(long since, int kind) { this.since = since; this.kind = kind; }
    }

    private final Map<Long, Waiting<P>> waiting = new LinkedHashMap<>();
    /** Waiting chunks that were added outside a join or teleport wait. */
    private int usual;
    private int centerX, centerZ;
    /** The last time a held chunk became ready, or since when chunks have been waiting for the first one. */
    private long progressed, pausedUntil;
    private boolean anyReady, paused;
    long released, timedOut;
    /** Whether chunks also wait outside a join or teleport wait (transport.near-terrain-first). */
    private final boolean holdOtherwise;
    /** The wait that lasts, or {@link #USUAL} for none. */
    private int kind;
    private long started, until;
    /** By kind of wait: chunks that left once their terrain was ready, and when the wait ended. */
    final long[] readyByKind = new long[3], endedByKind = new long[3];
    /** By kind: waits ended, and their total length. */
    final long[] waitsByKind = new long[3], nanosByKind = new long[3];
    /** The last wait that ended: its kind, its length, and its chunks that left once ready and at its end. */
    int lastKind = USUAL;
    long lastNanos = -1, lastReady, lastEnded;
    private long currentReady, currentEnded;
    /** Waits that have ended so far. */
    int waitsEnded;

    ChunkHold() { this(true); }

    ChunkHold(boolean holdOtherwise) { this.holdOtherwise = holdOtherwise; }

    /** From now until {@code nanos} later, every new chunk waits for its terrain. Nothing happens for 0 or less. */
    void joinWait(long now, long nanos) { startWait(JOIN, now, nanos); }

    /** As {@link #joinWait}, after the player was moved far away. A wait that lasts already is lengthened instead. */
    void teleportWait(long now, long nanos) { startWait(TELEPORT, now, nanos); }

    private void startWait(int next, long now, long nanos) {
        if (nanos <= 0) return;
        if (kind != USUAL && !waiting(now)) endWait(now);
        if (kind != USUAL) {
            if (until - (now + nanos) < 0) until = now + nanos;
            return;
        }
        kind = next;
        started = now;
        until = now + nanos;
        currentReady = currentEnded = 0;
    }

    /** Whether a join or teleport wait lasts. */
    boolean waiting(long now) { return kind != USUAL && now - until < 0; }

    /** Whether a join or teleport wait has begun and not yet been ended by {@link #due}. */
    boolean waitOpen() { return kind != USUAL; }

    void center(int chunkX, int chunkZ) {
        centerX = chunkX;
        centerZ = chunkZ;
    }

    private int distance(long position) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(Math.abs((long) (int) position - centerX), Math.abs((long) (int) (position >> 32) - centerZ)));
    }

    /** Whether a new chunk at this position may be held at all. */
    boolean mayWait(long position, long now) {
        if (waiting(now)) return waiting.size() < MAX_CHUNKS;
        if (!holdOtherwise) return false;
        if (paused && now - pausedUntil < 0) return false;
        paused = false;
        return waiting.size() < MAX_CHUNKS && distance(position) > NEAR;
    }

    void add(long position, P packet, long now) {
        int in = waiting(now) ? kind : USUAL;
        if (in == USUAL && usual == 0) {
            progressed = now;
            anyReady = false;
        }
        waiting.computeIfAbsent(position, key -> {
            if (in == USUAL) usual++;
            return new Waiting<>(now, in);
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
        if (found.kind == USUAL) usual--;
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
        if (kind != USUAL && !waiting(now)) endWait(now);
        if (waiting.isEmpty()) return List.of();
        List<Long> send = new ArrayList<>();
        for (var entry : waiting.entrySet()) {
            long position = entry.getKey();
            int in = entry.getValue().kind;
            if (in != USUAL) {
                if (kind != USUAL) {
                    if (!ready.test(position)) continue;
                    readyByKind[in]++;
                    currentReady++;
                } else endedByKind[in]++; // its wait is over: it goes, ready or not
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
            for (var entry : waiting.entrySet()) if (entry.getValue().kind == USUAL && !send.contains(entry.getKey())) {
                send.add(entry.getKey());
                timedOut++;
            }
        }
        return packets(send);
    }

    /** Ends the wait that lasts; the chunks still waiting for it leave at the next {@link #due}. */
    private void endWait(long now) {
        long left = 0;
        for (Waiting<P> chunk : waiting.values()) if (chunk.kind != USUAL) left++;
        waitsEnded++;
        waitsByKind[kind]++;
        nanosByKind[kind] += now - started;
        lastKind = kind;
        lastNanos = now - started;
        lastReady = currentReady;
        lastEnded = left; // they leave at the next due, ready or not

        kind = USUAL;
    }

    private List<P> packets(List<Long> send) {
        send.sort(Comparator.comparingInt(this::distance));
        List<P> packets = new ArrayList<>();
        for (long position : send) packets.addAll(take(position));
        return packets;
    }
}
