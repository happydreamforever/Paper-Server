package net.solecraft.networkcompression.chunkcodec;

import java.util.Arrays;

/**
 * A chunk without the terrain that cannot be seen from above: everything some blocks below the ground is
 * written as plain rock without light or block entities. Such a chunk is sent first and costs far less; the
 * whole chunk follows later. Pure byte work, so it may run on any thread.
 * <p>
 * Only columns of this chunk are known, so a cave that opens into a cliff or under an overhang looks filled
 * until the whole chunk arrives.
 */
public final class SurfaceCut {
    /** What the server knows about its blocks. */
    public interface Terrain {
        /** Natural solid ground. Trees and anything players build with must not count. */
        boolean ground(int state);

        /** The rock written in place of hidden blocks at this height. */
        int filler(int worldY);
    }

    /** Columns around a column whose lowest ground limits its cut. */
    private static final int REACH = 2;
    /** Blocks kept below the lowest ground nearby; more at the chunk's edge, whose neighbours are unknown. */
    private static final int KEPT = 4, KEPT_AT_EDGE = 12;

    private SurfaceCut() {}

    /**
     * {@code body} with hidden terrain replaced, or null when nothing would be left out or the body is not
     * understood.
     *
     * @param keepFrom world height from which everything is kept whatever lies above it, such as a little below
     *                 a player who is underground
     */
    static byte[] apply(ChunkBodyCodec codec, Terrain terrain, byte[] body, int minY, int keepFrom) {
        ChunkBodyCodec.Parsed parsed = ChunkBodyCodec.parse(body);
        int count = parsed.sections.size();
        for (ChunkBodyCodec.Sec section : parsed.sections) if (section.cells == null) return null;
        LightModel.Tail tail = LightModel.parse(body, parsed.tailStart, parsed.end);
        if (tail == null) return null;

        int[] cut = cuts(terrain, parsed, (int) Math.min(Integer.MAX_VALUE, (long) keepFrom - minY));
        int lowest = Integer.MAX_VALUE, highest = 0;
        for (int height : cut) { lowest = Math.min(lowest, height); highest = Math.max(highest, height); }
        if (highest <= 0) return null;

        ChunkBodyCodec.Out sections = new ChunkBodyCodec.Out();
        boolean changed = false;
        for (int s = 0; s < count; s++) {
            ChunkBodyCodec.Sec section = parsed.sections.get(s);
            int[] cells = s * 16 < highest ? hide(terrain, section.cells, s * 16, cut, minY) : null;
            int[] palette = cells == null ? null : ChunkBodyCodec.firstAppearance(cells);
            int mark = sections.len;
            if (palette != null && codec.writeWithPalette(sections, cells, palette)) {
                sections.bytes(body, section.biomeStart, section.biomeEnd - section.biomeStart);
                changed = true;
            } else {
                sections.len = mark;
                sections.bytes(body, section.start, section.end - section.start);
            }
        }
        if (!changed) return null;

        ChunkBodyCodec.Out out = new ChunkBodyCodec.Out();
        // The heightmaps follow the topmost blocks, which all stay.
        out.bytes(body, parsed.hmStart, parsed.hmEnd - parsed.hmStart);
        out.varint(sections.len);
        out.bytes(sections.buf, 0, sections.len);
        writeBlockEntities(out, body, tail, cut, minY);
        writeLight(out, body, tail, cut, lowest, highest, count);
        return out.toArray();
    }

    /** For each column (z * 16 + x) the height, from the bottom of the world, below which blocks are hidden. */
    private static int[] cuts(Terrain terrain, ChunkBodyCodec.Parsed parsed, int keepFrom) {
        int[] ground = new int[256];
        Arrays.fill(ground, -1);
        int open = 256;
        for (int s = parsed.sections.size() - 1; s >= 0 && open > 0; s--) {
            int[] cells = parsed.sections.get(s).cells;
            for (int y = 15; y >= 0; y--) {
                for (int column = 0; column < 256; column++) {
                    if (ground[column] < 0 && terrain.ground(cells[y << 8 | column])) { ground[column] = s * 16 + y; open--; }
                }
            }
        }
        int[] cut = new int[256];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int low = Integer.MAX_VALUE;
                for (int nz = Math.max(0, z - REACH); nz <= Math.min(15, z + REACH); nz++) {
                    for (int nx = Math.max(0, x - REACH); nx <= Math.min(15, x + REACH); nx++) low = Math.min(low, ground[nz << 4 | nx]);
                }
                boolean edge = x < REACH || x > 15 - REACH || z < REACH || z > 15 - REACH;
                cut[z << 4 | x] = Math.max(0, Math.min(low - (edge ? KEPT_AT_EDGE : KEPT), keepFrom));
            }
        }
        return cut;
    }

    /** The section's blocks with the hidden ones replaced, or null when all of them stay as they are. */
    private static int[] hide(Terrain terrain, int[] cells, int base, int[] cut, int minY) {
        int[] hidden = null;
        for (int i = 0; i < ChunkBodyCodec.CELLS; i++) {
            int y = base + (i >> 8);
            if (y >= cut[i & 255]) continue;
            int rock = terrain.filler(minY + y);
            if (cells[i] == rock) continue;
            if (hidden == null) hidden = cells.clone();
            hidden[i] = rock;
        }
        return hidden;
    }

    private static void writeBlockEntities(ChunkBodyCodec.Out out, byte[] body, LightModel.Tail tail, int[] cut, int minY) {
        ChunkBodyCodec.Reader r = new ChunkBodyCodec.Reader(body, tail.beStart, tail.beEnd);
        int count = r.varint(), kept = 0;
        ChunkBodyCodec.Out list = new ChunkBodyCodec.Out();
        for (int i = 0; i < count; i++) {
            int from = r.p, xz = r.u8();
            int y = r.int16();
            r.varint();
            LightModel.skipNbt(r);
            if (y - minY < cut[(xz & 15) << 4 | xz >> 4]) continue;
            list.bytes(body, from, r.p - from);
            kept++;
        }
        out.varint(kept);
        out.bytes(list.buf, 0, list.len);
    }

    /**
     * Light sections wholly hidden are declared dark instead of being sent; in partly hidden ones the hidden
     * cells are dark.
     */
    private static void writeLight(ChunkBodyCodec.Out out, byte[] body, LightModel.Tail tail, int[] cut,
                                   int lowest, int highest, int sections) {
        ChunkBodyCodec.Reader r = new ChunkBodyCodec.Reader(body, tail.beEnd, tail.masksEnd);
        long[] masks = new long[4];
        for (int m = 0; m < 4; m++) if (r.varint() == 1) masks[m] = r.int64(r.skip(8));
        ChunkBodyCodec.Out arrays = new ChunkBodyCodec.Out();
        int next = 0;
        for (int kind = 0; kind < LightModel.KINDS; kind++) {
            long data = masks[kind];
            ChunkBodyCodec.Out of = new ChunkBodyCodec.Out();
            int kept = 0;
            for (int bit = 0; bit < 64; bit++) {
                if ((data >>> bit & 1) == 0) continue;
                int from = tail.arrayStart[next++];
                // The first light section lies below the world.
                int section = bit - 1;
                if (section >= 0 && section < sections && (section + 1) * 16 <= lowest) {
                    masks[kind] &= ~(1L << bit);
                    masks[kind + 2] |= 1L << bit;
                    continue;
                }
                of.varint(LightModel.ARRAY_BYTES);
                int at = of.len;
                of.bytes(body, from, LightModel.ARRAY_BYTES);
                if (section >= 0 && section < sections && section * 16 < highest) {
                    for (int i = 0; i < ChunkBodyCodec.CELLS; i++) {
                        if (section * 16 + (i >> 8) < cut[i & 255]) of.buf[at + (i >> 1)] &= (byte) ((i & 1) == 0 ? 0xF0 : 0x0F);
                    }
                }
                kept++;
            }
            arrays.varint(kept);
            arrays.bytes(of.buf, 0, of.len);
        }
        for (long mask : masks) {
            if (mask == 0) out.varint(0);
            else { out.varint(1); out.int64(mask); }
        }
        out.bytes(arrays.buf, 0, arrays.len);
    }
}
