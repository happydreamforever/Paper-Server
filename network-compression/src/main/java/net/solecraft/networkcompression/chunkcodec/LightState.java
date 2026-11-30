package net.solecraft.networkcompression.chunkcodec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The light one client holds, and the light updates that wait to be sent to it together as one
 * {@link LightFrame} batch of differences. Arrays are kept run-length packed, since most of a light array
 * repeats. Not thread-safe: one per connection, used on its network thread.
 */
public final class LightState {
    private static final int MAX_CHUNKS = 4096;
    /** A batch is due at once when this many chunks or arrays wait, so that it stays small. */
    private static final int FULL_CHUNKS = 256, FULL_ARRAYS = 64;
    private static final int OVERFULL_CHUNKS = 768, OVERFULL_ARRAYS = 768;

    /** The updates of one chunk that wait, merged: the newest array or emptiness of each section. */
    private static final class Waiting {
        /** Keyed by {@code kind * 64 + mask bit}. */
        final TreeMap<Integer, byte[]> arrays = new TreeMap<>();
        final long[] empty = new long[2];
        /** When the first of these updates came. */
        final long since;
        Waiting(long since) { this.since = since; }
    }

    /** Per chunk position, the packed array last sent, keyed by {@code kind * 64 + mask bit}. */
    private final Map<Long, Map<Integer, byte[]>> sent = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Map<Integer, byte[]>> eldest) { return size() > MAX_CHUNKS; }
    };
    private final Map<Long, Waiting> waiting = new LinkedHashMap<>();
    private final LightFrame.Sender sender = new LightFrame.Sender();
    private int waitingArrays;

    /** Forgets everything, as the client does when it changes worlds. */
    public void clear() {
        sent.clear();
        dropWaiting();
        sender.restart();
    }

    /** The client no longer holds this chunk; updates waiting for it no longer matter. */
    public void forget(long chunk) {
        sent.remove(chunk);
        drop(chunk);
    }

    /** The client could not follow a batch: the next one must not depend on earlier ones. */
    public void restart() { sender.restart(); }

    /**
     * Records the light of a chunk packet; {@code body} is everything after its X and Z. Its light is newer
     * than any update that still waits for the chunk.
     */
    public void chunk(long position, byte[] body) {
        forget(position);
        try {
            ChunkBodyCodec.Parsed parsed = ChunkBodyCodec.parse(body);
            LightModel.Tail tail = LightModel.parse(body, parsed.tailStart, parsed.end);
            if (tail == null) return;
            Map<Integer, byte[]> known = new HashMap<>();
            int array = 0;
            for (int kind = 0; kind < 2; kind++) {
                long mask = kind == 0 ? tail.skyMask : tail.blockMask;
                for (int bit = 0; bit < 64; bit++) {
                    if ((mask >>> bit & 1) == 0) continue;
                    int from = tail.arrayStart[array++];
                    known.put(kind * 64 + bit, pack(Arrays.copyOfRange(body, from, from + LightFrame.ARRAY_BYTES)));
                }
            }
            sent.put(position, known);
        } catch (IllegalArgumentException | IndexOutOfBoundsException unusual) {
            // Nothing is remembered, so updates for this chunk are sent whole.
        }
    }

    /**
     * Takes a light update ({@code data}: its four masks and arrays) into the next batch. False when it has to
     * be sent as it is, now: the caller must then {@link #take} what waits first.
     */
    public boolean add(long position, byte[] data) { return add(position, data, 0); }

    /** As {@link #add(long, byte[])}, at this time (nanoseconds), for {@link #takeDue}. */
    public boolean add(long position, byte[] data, long now) {
        // A chunk never sent to this client stays unknown: it would ignore the update.
        if (!sent.containsKey(position)) return false;
        LightFrame.Update update;
        try { update = LightFrame.readVanilla(data); }
        catch (IllegalArgumentException | IndexOutOfBoundsException unusual) {
            forget(position);
            return false;
        }
        Waiting chunk = waiting.computeIfAbsent(position, key -> new Waiting(now));
        int before = chunk.arrays.size(), array = 0;
        for (int kind = 0; kind < 2; kind++) {
            for (int bit = 0; bit < 64; bit++) {
                if ((update.masks()[2 + kind] >>> bit & 1) != 0) {
                    chunk.arrays.remove(kind * 64 + bit);
                    chunk.empty[kind] |= 1L << bit;
                }
                if ((update.masks()[kind] >>> bit & 1) != 0) {
                    chunk.arrays.put(kind * 64 + bit, update.arrays()[array++]);
                    chunk.empty[kind] &= ~(1L << bit);
                }
            }
        }
        waitingArrays += chunk.arrays.size() - before;
        return true;
    }

    /** Records a light update that goes to the client as it is. */
    public void sentAsIs(long position, byte[] data) {
        Map<Integer, byte[]> known = sent.get(position);
        if (known == null) return;
        try {
            LightFrame.Update update = LightFrame.readVanilla(data);
            Waiting older = waiting.get(position);
            int array = 0;
            for (int kind = 0; kind < 2; kind++) {
                for (int bit = 0; bit < 64; bit++) {
                    boolean emptied = (update.masks()[2 + kind] >>> bit & 1) != 0, set = (update.masks()[kind] >>> bit & 1) != 0;
                    if (emptied) known.remove(kind * 64 + bit);
                    if (set) known.put(kind * 64 + bit, pack(update.arrays()[array++]));
                    // What still waits for this section is older than what the client now gets.
                    if (older != null && (emptied || set)) {
                        if (older.arrays.remove(kind * 64 + bit) != null) waitingArrays--;
                        older.empty[kind] &= ~(1L << bit);
                    }
                }
            }
            if (older != null && older.arrays.isEmpty() && older.empty[0] == 0 && older.empty[1] == 0) waiting.remove(position);
        } catch (IllegalArgumentException | IndexOutOfBoundsException unusual) {
            forget(position);
        }
    }

    public boolean isWaiting() { return !waiting.isEmpty(); }

    /** Whether so much waits that it should go now. */
    public boolean isFull() { return waiting.size() >= FULL_CHUNKS || waitingArrays >= FULL_ARRAYS; }

    /** As {@link #isFull}, when far chunks wait longer ({@link #takeDue}): they are many more. */
    public boolean isOverfull() { return waiting.size() >= OVERFULL_CHUNKS || waitingArrays >= OVERFULL_ARRAYS; }

    /** The batch of everything that waits, recorded as held by the client; null when nothing waits. */
    public byte[] take() {
        if (waiting.isEmpty()) return null;
        return take(new ArrayList<>(waiting.keySet()));
    }

    /**
     * A batch of the chunks that have waited long enough: {@code wait} gives the time (nanoseconds) a chunk at a
     * position may wait. At most about {@link #FULL_ARRAYS} arrays go into one batch; call again until null.
     */
    public byte[] takeDue(long now, java.util.function.LongUnaryOperator wait) {
        List<Long> due = new ArrayList<>();
        int arrays = 0;
        for (var entry : waiting.entrySet()) {
            if (now - entry.getValue().since < wait.applyAsLong(entry.getKey())) continue;
            due.add(entry.getKey());
            arrays += entry.getValue().arrays.size();
            if (arrays >= FULL_ARRAYS || due.size() >= FULL_CHUNKS) break;
        }
        return due.isEmpty() ? null : take(due);
    }

    private byte[] take(List<Long> positions) {
        // Neighbouring chunks follow each other, so their positions cost little.
        positions.sort((a, b) -> {
            int along = Integer.compare((int) (a >> 32), (int) (b >> 32));
            return along != 0 ? along : Integer.compare((int) (long) a, (int) (long) b);
        });
        List<LightFrame.Entry> entries = new ArrayList<>(positions.size());
        for (long position : positions) {
            Waiting chunk = waiting.get(position);
            long[] masks = {0, 0, chunk.empty[0], chunk.empty[1]};
            for (int key : chunk.arrays.keySet()) masks[key / 64] |= 1L << (key % 64);
            entries.add(new LightFrame.Entry((int) position, (int) (position >> 32),
                new LightFrame.Update(masks, chunk.arrays.values().toArray(new byte[0][]))));
        }
        byte[] frame = sender.write(entries, (x, z) -> {
            Map<Integer, byte[]> known = sent.getOrDefault(((long) z << 32) | (x & 0xffffffffL), Map.of());
            return (kind, bit) -> unpack(known.get(kind * 64 + bit));
        });
        for (long position : positions) {
            Waiting chunk = waiting.get(position);
            Map<Integer, byte[]> known = sent.computeIfAbsent(position, key -> new HashMap<>());
            for (int kind = 0; kind < 2; kind++) {
                for (long rest = chunk.empty[kind]; rest != 0; rest &= rest - 1) known.remove(kind * 64 + Long.numberOfTrailingZeros(rest));
            }
            chunk.arrays.forEach((key, array) -> known.put(key, pack(array)));
        }
        for (long position : positions) drop(position);
        return frame;
    }

    private void drop(long position) {
        Waiting chunk = waiting.remove(position);
        if (chunk != null) waitingArrays -= chunk.arrays.size();
    }

    private void dropWaiting() {
        waiting.clear();
        waitingArrays = 0;
    }

    /** One byte for a uniform array, (length, value) pairs when that is shorter, otherwise the array itself. */
    static byte[] pack(byte[] array) {
        byte[] runs = new byte[LightFrame.ARRAY_BYTES];
        int length = 0;
        for (int i = 0; i < array.length; ) {
            int end = i + 1;
            while (end < array.length && end - i < 255 && array[end] == array[i]) end++;
            if (length + 2 >= runs.length) return array.clone();
            runs[length++] = (byte) (end - i);
            runs[length++] = array[i];
            i = end;
        }
        for (int i = 1; i < array.length; i++) if (array[i] != array[0]) return Arrays.copyOf(runs, length);
        return new byte[] {array[0]};
    }

    static byte[] unpack(byte[] packed) {
        if (packed == null) return null;
        if (packed.length == LightFrame.ARRAY_BYTES) return packed;
        byte[] out = new byte[LightFrame.ARRAY_BYTES];
        if (packed.length == 1) {
            Arrays.fill(out, packed[0]);
            return out;
        }
        int at = 0;
        for (int i = 0; i < packed.length; i += 2) {
            int end = at + (packed[i] & 0xFF);
            Arrays.fill(out, at, end, packed[i + 1]);
            at = end;
        }
        return out;
    }
}
