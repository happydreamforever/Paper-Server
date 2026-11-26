package net.solecraft.networkcompression.chunkcodec;

import java.util.ArrayList;
import java.util.List;

/**
 * Light data of a chunk packet: the trailing block entities, the four section masks and the sky and
 * block light arrays. Light is smooth, so each nibble is coded with the nibbles around it and whether
 * the block at that cell is air; the statistics live in the shared {@link Prior}.
 */
final class LightModel {
    static final int EDGE = 16, ARRAY_BYTES = 2048, NIBBLES = 4096;
    static final int KINDS = 2;

    /** Where the pieces of a tail sit inside the body. */
    static final class Tail {
        int beStart, beEnd, masksEnd;
        long skyMask, blockMask;
        int skyCount, blockCount;
        int[] arrayStart = new int[0];  // sky arrays first, then block arrays
    }

    /** Splits a tail into block entities, masks and arrays, or returns null when it is not the usual layout. */
    static Tail parse(byte[] b, int start, int end) {
        try {
            ChunkBodyCodec.Reader r = new ChunkBodyCodec.Reader(b, start, end);
            Tail t = new Tail();
            t.beStart = r.p;
            int blockEntities = r.varint();
            if (blockEntities < 0 || blockEntities > 65536) return null;
            for (int i = 0; i < blockEntities; i++) {
                r.skip(3);
                r.varint();
                skipNbt(r);
            }
            t.beEnd = r.p;
            long[] masks = new long[4];
            for (int m = 0; m < 4; m++) {
                int longs = r.varint();
                if (longs < 0 || longs > 1) return null;
                for (int i = 0; i < longs; i++) { masks[m] = r.int64(r.skip(8)); }
            }
            t.masksEnd = r.p;
            t.skyMask = masks[0]; t.blockMask = masks[1];
            t.skyCount = r.varint();
            if (t.skyCount != Long.bitCount(t.skyMask)) return null;
            List<Integer> starts = new ArrayList<>();
            for (int i = 0; i < t.skyCount; i++) {
                if (r.varint() != ARRAY_BYTES) return null;
                starts.add(r.skip(ARRAY_BYTES));
            }
            t.blockCount = r.varint();
            if (t.blockCount != Long.bitCount(t.blockMask)) return null;
            for (int i = 0; i < t.blockCount; i++) {
                if (r.varint() != ARRAY_BYTES) return null;
                starts.add(r.skip(ARRAY_BYTES));
            }
            if (r.p != end) return null;
            t.arrayStart = starts.stream().mapToInt(Integer::intValue).toArray();
            return t;
        } catch (IllegalArgumentException | IndexOutOfBoundsException unsupported) {
            return null;
        }
    }

    /** Whether the array at {@code from} is dark everywhere or fully lit everywhere. */
    static boolean uniform(byte[] b, int from) {
        byte first = b[from];
        if (first != 0 && first != -1) return false;
        for (int i = 1; i < ARRAY_BYTES; i++) if (b[from + i] != first) return false;
        return true;
    }

    private record BlockEntity(int y, int xz, int type, byte[] bytes) {}

    /** Keys of a block entity that some servers leave out of what they send, so that players cannot read them. */
    private static final byte[][] PRIVATE_KEYS = {"LootTable".getBytes(java.nio.charset.StandardCharsets.UTF_8),
        "LootTableSeed".getBytes(java.nio.charset.StandardCharsets.UTF_8)};

    /**
     * Writes a block entity list in one form: ordered by position and type, with the keys of every compound
     * sorted, and without loot tables. Game servers and clients otherwise write the same data differently.
     */
    static void canonicalBlockEntities(byte[] b, int start, int end, ChunkBodyCodec.Out out) {
        ChunkBodyCodec.Reader r = new ChunkBodyCodec.Reader(b, start, end);
        int count = r.varint();
        if (count < 0 || count > 65536) throw new IllegalArgumentException("block entities");
        List<BlockEntity> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ChunkBodyCodec.Out one = new ChunkBodyCodec.Out();
            int xz = r.u8(), high = r.u8(), low = r.u8(), type = r.varint();
            one.u8(xz);
            one.u8(high);
            one.u8(low);
            one.varint(type);
            int tag = r.u8();
            ChunkBodyCodec.Out data = new ChunkBodyCodec.Out();
            if (tag != 0) writePayload(r, tag, 0, data);
            // No data and an empty compound mean the same to the game, and the two ends write either.
            if (tag == 10 && data.len == 1) one.u8(0);
            else {
                one.u8(tag);
                one.bytes(data.buf, 0, data.len);
            }
            list.add(new BlockEntity((short) (high << 8 | low), xz, type, one.toArray()));
        }
        if (r.p != end) throw new IllegalArgumentException("block entities");
        list.sort(java.util.Comparator.<BlockEntity>comparingInt(BlockEntity::y).thenComparingInt(BlockEntity::xz).thenComparingInt(BlockEntity::type));
        out.varint(count);
        for (BlockEntity entity : list) out.bytes(entity.bytes(), 0, entity.bytes().length);
    }

    private record Entry(byte[] name, byte[] bytes) {}

    private static void writePayload(ChunkBodyCodec.Reader r, int type, int depth, ChunkBodyCodec.Out out) {
        if (depth > 64) throw new IllegalArgumentException("nbt depth");
        if (type == 10) {
            List<Entry> entries = new ArrayList<>();
            for (int tag = r.u8(); tag != 0; tag = r.u8()) {
                ChunkBodyCodec.Out one = new ChunkBodyCodec.Out();
                one.u8(tag);
                int from = r.p, length = r.u16(r.skip(2));
                r.skip(length);
                one.bytes(r.b, from, r.p - from);
                byte[] name = java.util.Arrays.copyOfRange(r.b, from + 2, r.p);
                writePayload(r, tag, depth + 1, one);
                if (depth > 0 || !privateKey(name)) entries.add(new Entry(name, one.toArray()));
            }
            entries.sort((a, c) -> java.util.Arrays.compareUnsigned(a.name(), c.name()));
            for (Entry entry : entries) out.bytes(entry.bytes(), 0, entry.bytes().length);
            out.u8(0);
        } else if (type == 9) {
            int element = r.u8(), from = r.skip(4), n = r.int32(from);
            if (n < 0) throw new IllegalArgumentException("nbt list");
            out.u8(element);
            out.bytes(r.b, from, 4);
            for (int i = 0; i < n; i++) writePayload(r, element, depth + 1, out);
        } else {
            int from = r.p;
            skipPayload(r, type, depth);
            out.bytes(r.b, from, r.p - from);
        }
    }

    private static boolean privateKey(byte[] name) {
        for (byte[] key : PRIVATE_KEYS) if (java.util.Arrays.equals(name, key)) return true;
        return false;
    }

    private static void skipNbt(ChunkBodyCodec.Reader r) {
        int type = r.u8();
        if (type != 0) skipPayload(r, type, 0);
    }

    private static void skipPayload(ChunkBodyCodec.Reader r, int type, int depth) {
        if (depth > 64) throw new IllegalArgumentException("nbt depth");
        switch (type) {
            case 1 -> r.skip(1);
            case 2 -> r.skip(2);
            case 3, 5 -> r.skip(4);
            case 4, 6 -> r.skip(8);
            case 7 -> r.skip(r.int32(r.skip(4)));
            case 8 -> r.skip(r.u16(r.skip(2)));
            case 9 -> {
                int element = r.u8();
                int n = r.int32(r.skip(4));
                if (n < 0) throw new IllegalArgumentException("nbt list");
                for (int i = 0; i < n; i++) skipPayload(r, element, depth + 1);
            }
            case 10 -> {
                while (true) {
                    int tag = r.u8();
                    if (tag == 0) break;
                    r.skip(r.u16(r.skip(2)));
                    skipPayload(r, tag, depth + 1);
                }
            }
            case 11 -> r.skip(4 * r.int32(r.skip(4)));
            case 12 -> r.skip(8 * r.int32(r.skip(4)));
            default -> throw new IllegalArgumentException("nbt type");
        }
    }

    // ---- contexts ---------------------------------------------------------------------------

    /** Air state of a light section: 0 solid, 1 air, 2 unknown. */
    static int[] airMap(int[] cells, BlockInfo info) {
        int[] air = new int[NIBBLES];
        if (cells == null) { java.util.Arrays.fill(air, 2); return air; }
        for (int i = 0; i < NIBBLES; i++) air[i] = info.isAir(cells[i]) ? 1 : 0;
        return air;
    }

    static int[] unknownAir() {
        int[] air = new int[NIBBLES];
        java.util.Arrays.fill(air, 2);
        return air;
    }

    static long fullKey(int kind, int air, int above, int west, int north) {
        return (((((long) kind * 3 + air) * 17 + above) * 17 + west) * 17 + north) * 2;
    }

    static long reducedKey(int kind, int air, int above, int west) {
        return ((((long) kind * 3 + air) * 17 + above) * 17 + west) * 2 + 1;
    }

    /** Visits the nibbles top layer first; {@code at} is the nibble index (y &lt;&lt; 8 | z &lt;&lt; 4 | x). */
    static int order(int step) {
        int y = 15 - (step >> 8);
        return (y << 8) | (step & 0xFF);
    }

    static int above(int[] n, int at) { return (at >> 8) < 15 ? n[at + 256] : EDGE; }
    static int west(int[] n, int at) { return (at & 15) > 0 ? n[at - 1] : EDGE; }
    static int north(int[] n, int at) { return ((at >> 4) & 15) > 0 ? n[at - 16] : EDGE; }

    static int[] unpack(byte[] b, int from) {
        int[] n = new int[NIBBLES];
        for (int i = 0; i < ARRAY_BYTES; i++) {
            int v = b[from + i] & 0xFF;
            n[2 * i] = v & 15; n[2 * i + 1] = v >> 4;
        }
        return n;
    }

    static void pack(int[] n, ChunkBodyCodec.Out out) {
        for (int i = 0; i < ARRAY_BYTES; i++) out.u8(n[2 * i] | (n[2 * i + 1] << 4));
    }

    // ---- coding -----------------------------------------------------------------------------

    static void encode(Prior prior, RangeEncoder coder, int kind, int[] n, int[] air) {
        for (int step = 0; step < NIBBLES; step++) {
            int at = order(step);
            int[] cum = prior.lightCum(kind, air[at], above(n, at), west(n, at), north(n, at));
            coder.encode(cum[n[at]], cum[n[at] + 1] - cum[n[at]], 65536);
        }
    }

    static int[] decode(Prior prior, RangeDecoder coder, int kind, int[] air) {
        int[] n = new int[NIBBLES];
        for (int step = 0; step < NIBBLES; step++) {
            int at = order(step);
            int[] cum = prior.lightCum(kind, air[at], above(n, at), west(n, at), north(n, at));
            int target = coder.target(65536), s = 0;
            while (s < 15 && cum[s + 1] <= target) s++;
            coder.update(cum[s], cum[s + 1] - cum[s]);
            n[at] = s;
        }
        return n;
    }
}
