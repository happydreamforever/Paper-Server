package net.solecraft.networkcompression.chunkcodec;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What light one client holds, so that an array it already has need not be sent again. A server often
 * resends light arrays that did not change; a capable client keeps the server's last arrays and puts them
 * back, so its vanilla handler still receives the complete light update. Not thread-safe: one per
 * connection, used on its network thread.
 */
public final class LightReuse {
    private static final int MAX_CHUNKS = 4096;
    /** Per chunk position, the hash of each array last sent, keyed by {@code kind * 64 + mask bit}. */
    private final Map<Long, Map<Integer, Long>> sent = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Map<Integer, Long>> eldest) { return size() > MAX_CHUNKS; }
    };

    public void clear() { sent.clear(); }

    public void forget(long chunk) { sent.remove(chunk); }

    /** Records the light of a chunk packet; {@code body} is everything after its X and Z. */
    public void chunk(long position, byte[] body) {
        sent.remove(position);
        try {
            ChunkBodyCodec.Parsed parsed = ChunkBodyCodec.parse(body);
            LightModel.Tail tail = LightModel.parse(body, parsed.tailStart, parsed.end);
            if (tail == null) return;
            Map<Integer, Long> known = new HashMap<>();
            int array = 0;
            for (int kind = 0; kind < 2; kind++) {
                long mask = kind == 0 ? tail.skyMask : tail.blockMask;
                for (int bit = 0; bit < 64; bit++) {
                    if ((mask >>> bit & 1) != 0) known.put(kind * 64 + bit, hash(body, tail.arrayStart[array++]));
                }
            }
            sent.put(position, known);
        } catch (IllegalArgumentException | IndexOutOfBoundsException unusual) {
            // Nothing is remembered, so the next update for this chunk is sent whole.
        }
    }

    /**
     * Records a light update ({@code data}: its four masks and arrays) and returns the same data with every
     * array the client already holds written as length zero, or null when nothing can be left out.
     */
    public byte[] update(long position, byte[] data) {
        try {
            ChunkBodyCodec.Reader r = new ChunkBodyCodec.Reader(data, 0, data.length);
            long[] masks = new long[4];
            for (int m = 0; m < 4; m++) {
                int longs = r.varint();
                if (longs < 0 || longs > 1) throw new IllegalArgumentException("light masks");
                if (longs == 1) masks[m] = r.int64(r.skip(8));
            }
            ChunkBodyCodec.Out out = new ChunkBodyCodec.Out();
            out.bytes(data, 0, r.p);
            Map<Integer, Long> known = sent.get(position);
            Map<Integer, Long> next = known == null ? new HashMap<>() : new HashMap<>(known);
            int reused = 0;
            for (int kind = 0; kind < 2; kind++) {
                int count = r.varint();
                if (count != Long.bitCount(masks[kind])) throw new IllegalArgumentException("light arrays");
                out.varint(count);
                for (int bit = 0; bit < 64; bit++) {
                    if ((masks[2 + kind] >>> bit & 1) != 0) next.remove(kind * 64 + bit);
                    if ((masks[kind] >>> bit & 1) == 0) continue;
                    if (r.varint() != LightModel.ARRAY_BYTES) throw new IllegalArgumentException("light array length");
                    int at = r.skip(LightModel.ARRAY_BYTES);
                    long value = hash(data, at);
                    Long before = next.put(kind * 64 + bit, value);
                    if (known != null && before != null && before == value) { out.varint(0); reused++; }
                    else { out.varint(LightModel.ARRAY_BYTES); out.bytes(data, at, LightModel.ARRAY_BYTES); }
                }
            }
            if (r.p != r.end) throw new IllegalArgumentException("trailing light data");
            // A chunk never sent to this client stays unknown: it would ignore the update.
            if (known != null) sent.put(position, next);
            return reused == 0 ? null : out.toArray();
        } catch (IllegalArgumentException | IndexOutOfBoundsException unusual) {
            sent.remove(position);
            return null;
        }
    }

    private static long hash(byte[] bytes, int from) {
        long hash = 0xcbf29ce484222325L;
        for (int i = from; i < from + LightModel.ARRAY_BYTES; i++) hash = (hash ^ (bytes[i] & 0xff)) * 0x100000001b3L;
        return hash;
    }
}
