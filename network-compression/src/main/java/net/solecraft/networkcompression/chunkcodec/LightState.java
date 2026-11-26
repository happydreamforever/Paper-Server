package net.solecraft.networkcompression.chunkcodec;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The light one client holds, so that a light update can be sent as {@link LightFrame} differences. Arrays
 * are kept run-length packed, since most of a light array repeats. Not thread-safe: one per connection,
 * used on its network thread.
 */
public final class LightState {
    private static final int MAX_CHUNKS = 4096;
    /** Per chunk position, the packed array last sent, keyed by {@code kind * 64 + mask bit}. */
    private final Map<Long, Map<Integer, byte[]>> sent = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Map<Integer, byte[]>> eldest) { return size() > MAX_CHUNKS; }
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
     * Records a light update ({@code data}: its four masks and arrays) and returns it as a {@link LightFrame}
     * against what the client held before, or null when it has to be sent as it is.
     */
    public byte[] update(long position, byte[] data) {
        Map<Integer, byte[]> known = sent.get(position);
        // A chunk never sent to this client stays unknown: it would ignore the update.
        if (known == null) return null;
        try {
            LightFrame.Update update = LightFrame.readVanilla(data);
            byte[] frame = LightFrame.encode(update, (kind, bit) -> unpack(known.get(kind * 64 + bit)));
            int array = 0;
            for (int kind = 0; kind < 2; kind++) {
                for (int bit = 0; bit < 64; bit++) {
                    if ((update.masks()[2 + kind] >>> bit & 1) != 0) known.remove(kind * 64 + bit);
                    if ((update.masks()[kind] >>> bit & 1) != 0) known.put(kind * 64 + bit, pack(update.arrays()[array++]));
                }
            }
            return frame;
        } catch (IllegalArgumentException | IndexOutOfBoundsException unusual) {
            sent.remove(position);
            return null;
        }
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
