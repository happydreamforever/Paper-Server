package net.solecraft.networkcompression.chunkcodec;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * What a client says about the baseline terrain it generates itself (neb:baseline_ready, client to server).
 * <ul>
 * <li>When they changed: the regions it has generated or is generating, in that order (the server generates
 * the same ones in the same order), and the regions it holds now (fingerprints of any other region are void).</li>
 * <li>Fingerprints of chunks it holds and the server may be about to send; each chunk is reported once.</li>
 * </ul>
 * A region key has z in the high and x in the low 32 bits. A fingerprint is laid out as
 * {@link ChunkCodecSupport} builds it: two bytes over the light, a 24-bit mask of the sections with more
 * than one block state, one byte over the other sections, one byte for each mixed one.
 *
 * @param wanted null when the report carries no region lists
 * @param held   null exactly when {@code wanted} is
 */
public record BaselineReport(long[] wanted, long[] held, List<Chunk> chunks) {
    public static final int MAX_REGIONS = 64, MAX_CHUNKS = 1024;
    private static final int SECTIONS = 24, FULL_POSITION = 0xFF, EXPLICIT_MASK = SECTIONS + 1, MASK_END = 5;

    public record Chunk(int x, int z, byte[] fingerprint) {}

    public byte[] write() {
        if ((wanted == null) != (held == null)) throw new IllegalArgumentException("one region list without the other");
        if (chunks.size() > MAX_CHUNKS) throw new IllegalArgumentException("too many chunks");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(wanted != null ? 1 : 0);
        if (wanted != null) for (long[] list : new long[][] {wanted, held}) {
            if (list.length > MAX_REGIONS) throw new IllegalArgumentException("too many regions");
            varint(out, list.length);
            for (long key : list) { signed(out, (int) key); signed(out, (int) (key >> 32)); }
        }
        varint(out, chunks.size());
        Chunk previous = null;
        for (Chunk chunk : chunks) {
            long dx = previous == null ? 99 : (long) chunk.x - previous.x, dz = previous == null ? 99 : (long) chunk.z - previous.z;
            if (Math.abs(dx) <= 7 && Math.abs(dz) <= 7) out.write((int) ((dx + 7) << 4 | (dz + 7)));
            else { out.write(FULL_POSITION); signed(out, chunk.x); signed(out, chunk.z); }
            byte[] print = chunk.fingerprint;
            int mask = (print[2] & 0xFF) << 16 | (print[3] & 0xFF) << 8 | (print[4] & 0xFF);
            if (print.length != ChunkCodecSupport.FINGERPRINT_HEAD + Integer.bitCount(mask)) throw new IllegalArgumentException("fingerprint length");
            out.write(print, 0, 2);
            // Usually the lowest sections are the mixed ones and everything above is sky: then one byte says how many.
            if ((mask & (mask + 1)) == 0) out.write(Integer.bitCount(mask));
            else { out.write(EXPLICIT_MASK); out.write(print, 2, 3); }
            // The byte over the single-state sections and those over the mixed ones follow as they are.
            out.write(print, MASK_END, print.length - MASK_END);
            previous = chunk;
        }
        return out.toByteArray();
    }

    /** Throws IllegalArgumentException on malformed data. */
    public static BaselineReport read(byte[] data) {
        int[] at = {0};
        int flags = next(data, at);
        if (flags > 1) throw new IllegalArgumentException("report flags");
        long[][] lists = new long[2][];
        if (flags == 1) for (int list = 0; list < 2; list++) {
            int n = varint(data, at);
            if (n < 0 || n > MAX_REGIONS) throw new IllegalArgumentException("region count");
            lists[list] = new long[n];
            for (int i = 0; i < n; i++) {
                int x = signed(data, at), z = signed(data, at);
                lists[list][i] = ((long) z << 32) | (x & 0xffffffffL);
            }
        }
        int count = varint(data, at);
        if (count < 0 || count > MAX_CHUNKS) throw new IllegalArgumentException("chunk count");
        List<Chunk> chunks = new ArrayList<>(count);
        int x = 0, z = 0;
        for (int i = 0; i < count; i++) {
            int position = next(data, at);
            if (position == FULL_POSITION) { x = signed(data, at); z = signed(data, at); }
            else {
                if (i == 0 || (position >>> 4) > 14 || (position & 15) > 14) throw new IllegalArgumentException("chunk position");
                x += (position >>> 4) - 7;
                z += (position & 15) - 7;
            }
            int first = next(data, at), second = next(data, at), code = next(data, at);
            int mask;
            if (code <= SECTIONS) mask = (int) ((1L << code) - 1);
            else if (code == EXPLICIT_MASK) mask = next(data, at) << 16 | next(data, at) << 8 | next(data, at);
            else throw new IllegalArgumentException("section mask");
            int rest = ChunkCodecSupport.FINGERPRINT_HEAD - MASK_END + Integer.bitCount(mask);
            if (rest > data.length - at[0]) throw new IllegalArgumentException("truncated report");
            byte[] print = new byte[MASK_END + rest];
            print[0] = (byte) first;
            print[1] = (byte) second;
            print[2] = (byte) (mask >>> 16);
            print[3] = (byte) (mask >>> 8);
            print[4] = (byte) mask;
            System.arraycopy(data, at[0], print, MASK_END, rest);
            at[0] += rest;
            chunks.add(new Chunk(x, z, print));
        }
        if (at[0] != data.length) throw new IllegalArgumentException("trailing report bytes");
        return new BaselineReport(lists[0], lists[1], chunks);
    }

    private static void varint(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7F) != 0) { out.write(value & 0x7F | 0x80); value >>>= 7; }
        out.write(value);
    }

    private static void signed(ByteArrayOutputStream out, int value) { varint(out, (value << 1) ^ (value >> 31)); }

    private static int next(byte[] data, int[] at) {
        if (at[0] >= data.length) throw new IllegalArgumentException("truncated report");
        return data[at[0]++] & 0xFF;
    }

    private static int varint(byte[] data, int[] at) {
        int value = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int b = next(data, at);
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return value;
        }
        throw new IllegalArgumentException("number too long");
    }

    private static int signed(byte[] data, int[] at) {
        int value = varint(data, at);
        return (value >>> 1) ^ -(value & 1);
    }
}
