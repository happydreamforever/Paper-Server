package net.solecraft.networkcompression.chunkcodec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lossless codec for the body of a 1.21.11 chunk-with-light packet (everything after the chunk X/Z).
 * <p>
 * The decoder rebuilds the exact bytes the server would otherwise have sent, so the vanilla client
 * handler and the terrain cache keep working on unmodified packets. Block states are coded with an
 * arithmetic coder driven by a static {@link Prior}; heightmaps that follow from the blocks are not
 * sent; everything the model does not understand (biomes, block entities, light, unusual sections)
 * is carried verbatim and left to the transport's stream compression.
 * <p>
 * Every encoded chunk is meant to be verified by decoding it again ({@link #encodeVerified}); callers
 * fall back to the ordinary packet when that returns {@code null}.
 */
public final class ChunkBodyCodec {
    public static final int FORMAT = 6;
    /** Stream marker for chunks coded as differences from a baseline chunk body (the client's own world generation). */
    public static final int BASELINE_FORMAT = 8;
    /**
     * The first byte of a stream holds the format in its low four bits; these flags above it spare a few bytes
     * on every chunk: the light arrays may be taken from the baseline, every section may, the heightmaps are
     * the usual three computed from the blocks, and the block entities and light masks may be taken too.
     */
    private static final int FORMAT_BITS = 15, LIGHT_TRUSTED = 16, ALL_TRUSTED = 32, USUAL_HEIGHTMAPS = 64, REST_TRUSTED = 128;
    /** World surface, motion blocking and motion blocking without leaves: the heightmaps a client receives. */
    private static final int[] USUAL_TYPES = {1, 4, 5};
    /**
     * Which parts of the baseline body a baseline stream relies on: bit {@code i} for the blocks and biomes
     * of section {@code i}, {@link #USE_LIGHT} for the light arrays and {@link #USE_REST} for the block entities
     * and light masks.
     */
    public static final long USE_LIGHT = 1L << 63, USE_REST = 1L << 62, USE_ALL_SECTIONS = ~(USE_LIGHT | USE_REST);
    static final int CELLS = 4096;
    private static final long SCALE = 1L << 30;
    private static final int[] OTHER_FREQ = {49152, 8192, 4096, 2048, 1024, 512, 256, 256};
    private static final int[] OTHER_CUM = new int[OTHER_FREQ.length + 1];
    static {
        for (int i = 0; i < OTHER_FREQ.length; i++) OTHER_CUM[i + 1] = OTHER_CUM[i] + OTHER_FREQ[i];
    }
    static final int MODE_UNIFORM = 0, MODE_MODELLED = 1, MODE_RAW = 2, MODE_NONE = 3;
    private static final int MAX_SECTIONS = 64;

    private final Prior prior;
    private final BlockInfo info;
    private final int[] presenceSorted;

    public ChunkBodyCodec(Prior prior, BlockInfo info) {
        this.prior = prior; this.info = info;
        this.presenceSorted = prior.presenceIds.clone();
        Arrays.sort(presenceSorted);
    }

    // ---- byte helpers -----------------------------------------------------------------------

    static final class Reader {
        final byte[] b;
        int p;
        final int end;
        Reader(byte[] b, int p, int end) { this.b = b; this.p = p; this.end = end; }
        int u8() { if (p >= end) throw new IllegalArgumentException("truncated"); return b[p++] & 0xFF; }
        int varint() {
            int value = 0;
            for (int shift = 0; shift < 35; shift += 7) {
                int x = u8();
                value |= (x & 0x7F) << shift;
                if (x < 0x80) return value;
            }
            throw new IllegalArgumentException("varint too long");
        }
        long varlong() {
            long v = 0;
            for (int shift = 0; shift < 70; shift += 7) {
                int x = u8();
                v |= (long) (x & 0x7F) << shift;
                if (x < 0x80) return v;
            }
            throw new IllegalArgumentException("varlong");
        }
        int skip(int n) {
            if (n < 0 || n > end - p) throw new IllegalArgumentException("truncated");
            int from = p; p += n; return from;
        }
        short int16() { int hi = u8(); return (short) ((hi << 8) | u8()); }
        int int32(int at) { return ((b[at] & 0xFF) << 24) | ((b[at + 1] & 0xFF) << 16) | ((b[at + 2] & 0xFF) << 8) | (b[at + 3] & 0xFF); }
        int u16(int at) { return ((b[at] & 0xFF) << 8) | (b[at + 1] & 0xFF); }
        long int64(int at) {
            long v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | (b[at + i] & 0xFFL);
            return v;
        }
    }

    static final class Out {
        byte[] buf = new byte[256];
        int len;
        void u8(int v) { if (len == buf.length) buf = Arrays.copyOf(buf, len * 2); buf[len++] = (byte) v; }
        void varint(int v) { while ((v & ~0x7F) != 0) { u8((v & 0x7F) | 0x80); v >>>= 7; } u8(v); }
        void varlong(long v) { while ((v & ~0x7FL) != 0) { u8((int) (v & 0x7F) | 0x80); v >>>= 7; } u8((int) v); }
        void bytes(byte[] src, int off, int n) {
            if (len + n > buf.length) buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
            System.arraycopy(src, off, buf, len, n); len += n;
        }
        void int16(int v) { u8(v >> 8); u8(v); }
        void int64(long v) { for (int i = 56; i >= 0; i -= 8) u8((int) (v >>> i)); }
        byte[] toArray() { return Arrays.copyOf(buf, len); }
    }

    // ---- parsing ----------------------------------------------------------------------------

    static final class Container {
        int bits;
        int[] palette;     // null for direct (global id) containers
        int dataStart;
        int end;
    }

    static final class Sec {
        int start, end, blockStart, blockEnd, biomeStart, biomeEnd, count;
        Container block;
        int[] cells;       // global state ids; null when the container cannot be unpacked
    }

    static final class Parsed {
        int hmStart, hmEnd, hmCount;
        int[] hmTypes;
        long[][] hmData;
        int secStart, secEnd;
        List<Sec> sections;
        int tailStart, end;
    }

    static Parsed parse(byte[] body) {
        Reader r = new Reader(body, 0, body.length);
        Parsed out = new Parsed();
        out.hmStart = 0;
        out.hmCount = r.varint();
        if (out.hmCount < 0 || out.hmCount > 8) throw new IllegalArgumentException("heightmaps");
        out.hmTypes = new int[out.hmCount];
        out.hmData = new long[out.hmCount][];
        for (int i = 0; i < out.hmCount; i++) {
            out.hmTypes[i] = r.varint();
            int n = r.varint();
            if (n < 0 || n > 1024) throw new IllegalArgumentException("heightmap size");
            int at = r.skip(n * 8);
            long[] data = new long[n];
            for (int k = 0; k < n; k++) data[k] = r.int64(at + k * 8);
            out.hmData[i] = data;
        }
        out.hmEnd = r.p;
        int length = r.varint();
        out.secStart = r.p;
        if (length < 0 || length > body.length - r.p) throw new IllegalArgumentException("sections length");
        out.secEnd = r.p + length;
        out.tailStart = out.secEnd; out.end = body.length;
        out.sections = parseSections(body, out.secStart, out.secEnd);
        return out;
    }

    static List<Sec> parseSections(byte[] b, int start, int end) {
        List<Sec> list = new ArrayList<>();
        Reader r = new Reader(b, start, end);
        while (r.p < end) {
            if (list.size() >= MAX_SECTIONS) throw new IllegalArgumentException("too many sections");
            Sec s = new Sec();
            s.start = r.p;
            s.count = r.int16();
            s.blockStart = r.p;
            s.block = container(r, CELLS, 8);
            s.blockEnd = r.p;
            s.biomeStart = r.p;
            container(r, 64, 3);
            s.biomeEnd = r.p; s.end = r.p;
            s.cells = unpack(b, s.block);
            list.add(s);
        }
        return list;
    }

    private static Container container(Reader r, int cells, int maxLocalBits) {
        Container c = new Container();
        c.bits = r.u8();
        if (c.bits == 0) {
            c.palette = new int[] {r.varint()};
            c.dataStart = r.p; c.end = r.p;
            return c;
        }
        if (c.bits > 15) throw new IllegalArgumentException("container bits");
        if (c.bits <= maxLocalBits) {
            int n = r.varint();
            if (n < 1 || n > (1 << c.bits)) throw new IllegalArgumentException("palette size");
            c.palette = new int[n];
            for (int i = 0; i < n; i++) c.palette[i] = r.varint();
        }
        int per = 64 / c.bits;
        c.dataStart = r.skip(((cells + per - 1) / per) * 8);
        c.end = r.p;
        return c;
    }

    /** Global state ids of a block-state container, or null when an index is out of range. */
    static int[] unpack(byte[] b, Container c) {
        int[] cells = new int[CELLS];
        if (c.bits == 0) { Arrays.fill(cells, c.palette[0]); return cells; }
        int per = 64 / c.bits;
        long mask = (1L << c.bits) - 1;
        int i = 0;
        for (int at = c.dataStart; i < CELLS; at += 8) {
            long word = 0;
            for (int k = 0; k < 8; k++) word = (word << 8) | (b[at + k] & 0xFFL);
            for (int j = 0; j < per && i < CELLS; j++, i++) {
                int v = (int) ((word >>> (j * c.bits)) & mask);
                if (c.palette != null) {
                    if (v >= c.palette.length) return null;
                    v = c.palette[v];
                }
                cells[i] = v;
            }
        }
        return cells;
    }

    // ---- canonical re-serialisation ---------------------------------------------------------

    /** Palette in first-appearance order (what a reloaded chunk has), or null when it would exceed 256 entries. */
    static int[] firstAppearance(int[] cells) {
        int[] palette = new int[257];
        int m = 0, lastId = -1;
        for (int i = 0; i < CELLS; i++) {
            int id = cells[i];
            if (id == lastId) continue;
            lastId = id;
            boolean found = false;
            for (int k = 0; k < m; k++) if (palette[k] == id) { found = true; break; }
            if (!found) { if (m == 256) return null; palette[m++] = id; }
        }
        return Arrays.copyOf(palette, m);
    }

    /**
     * Writes the section header count and block container as vanilla would for these cells with this
     * palette (freshly generated chunks keep insertion order and unused entries), or returns false.
     */
    boolean writeWithPalette(Out out, int[] cells, int[] palette) {
        int m = palette.length;
        if (m < 1 || m > 256) return false;
        int[] index = new int[CELLS];
        int lastId = -1, lastIndex = -1, nonAir = 0;
        for (int i = 0; i < CELLS; i++) {
            int id = cells[i];
            if (id != lastId) {
                int found = -1;
                for (int k = 0; k < m; k++) if (palette[k] == id) { found = k; break; }
                if (found < 0) return false;
                lastId = id; lastIndex = found;
            }
            index[i] = lastIndex;
            if (!info.isAir(id)) nonAir++;
        }
        out.int16(nonAir);
        if (m == 1) { // vanilla keeps single-valued containers at zero bits
            out.u8(0); out.varint(palette[0]);
            return true;
        }
        int bits = m <= 16 ? 4 : 32 - Integer.numberOfLeadingZeros(m - 1);
        out.u8(bits);
        out.varint(m);
        for (int k = 0; k < m; k++) out.varint(palette[k]);
        int per = 64 / bits;
        int longs = (CELLS + per - 1) / per;
        for (int word = 0; word < longs; word++) {
            long v = 0;
            for (int j = 0; j < per; j++) {
                int at = word * per + j;
                if (at >= CELLS) break;
                v |= (long) index[at] << (j * bits);
            }
            out.int64(v);
        }
        return true;
    }

    // ---- section classification -------------------------------------------------------------

    int classify(byte[] body, Sec s) {
        if (s.cells == null) return MODE_RAW;
        if (s.block.bits == 0) {
            int id = s.block.palette[0];
            return s.count == (info.isAir(id) ? 0 : CELLS) && id >= 0 && id < 32768 ? MODE_UNIFORM : MODE_RAW;
        }
        if (s.block.bits > 8) return MODE_RAW;
        Out check = new Out();
        for (int id : s.cells) if (id < 0 || id >= 32768) return MODE_RAW;
        if (!writeWithPalette(check, s.cells, s.block.palette)) return MODE_RAW;
        if (check.len != s.blockEnd - s.start) return MODE_RAW;
        for (int i = 0; i < check.len; i++) if (check.buf[i] != body[s.start + i]) return MODE_RAW;
        return MODE_MODELLED;
    }

    /**
     * The same chunk written one fixed way: heightmaps by type, block and biome palettes in order of first
     * appearance, the block count recomputed. Two generators that produce the same blocks (a Paper server and
     * a Fabric client) serialize them differently; in this form their bytes match. Parts this method does not
     * understand are kept as they are.
     */
    public byte[] canonical(byte[] body) {
        Parsed parsed = parse(body);
        Out out = new Out();
        Integer[] order = new Integer[parsed.hmCount];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Integer.compare(parsed.hmTypes[a], parsed.hmTypes[b]));
        out.varint(parsed.hmCount);
        for (int i : order) {
            out.varint(parsed.hmTypes[i]);
            out.varint(parsed.hmData[i].length);
            for (long v : parsed.hmData[i]) out.int64(v);
        }
        Out sections = new Out();
        for (Sec s : parsed.sections) {
            int[] palette = s.cells == null ? null : firstAppearance(s.cells);
            int mark = sections.len;
            if (palette == null || !writeWithPalette(sections, s.cells, palette)) {
                sections.len = mark;
                sections.bytes(body, s.start, s.blockEnd - s.start);
            }
            writeBiomes(sections, body, s);
        }
        out.varint(sections.len);
        out.bytes(sections.buf, 0, sections.len);
        LightModel.Tail tail = LightModel.parse(body, parsed.tailStart, parsed.end);
        if (tail == null) out.bytes(body, parsed.tailStart, parsed.end - parsed.tailStart);
        else {
            LightModel.canonicalBlockEntities(body, tail.beStart, tail.beEnd, out);
            out.bytes(body, tail.beEnd, parsed.end - tail.beEnd);
        }
        return out.toArray();
    }

    /** Re-packs a biome container with its palette in order of first appearance. */
    private static void writeBiomes(Out out, byte[] body, Sec s) {
        Reader r = new Reader(body, s.biomeStart, s.biomeEnd);
        Container c = container(r, 64, 3);
        if (c.bits > 3) { out.bytes(body, s.biomeStart, s.biomeEnd - s.biomeStart); return; }
        int[] values = new int[64];
        if (c.bits == 0) Arrays.fill(values, c.palette[0]);
        else {
            int per = 64 / c.bits, i = 0;
            for (int at = c.dataStart; i < 64; at += 8) {
                long word = r.int64(at);
                for (int j = 0; j < per && i < 64; j++, i++) {
                    int v = (int) ((word >>> (j * c.bits)) & ((1 << c.bits) - 1));
                    if (v >= c.palette.length) { out.bytes(body, s.biomeStart, s.biomeEnd - s.biomeStart); return; }
                    values[i] = c.palette[v];
                }
            }
        }
        int[] palette = new int[64], index = new int[64];
        int size = 0;
        for (int i = 0; i < 64; i++) {
            int k = 0;
            while (k < size && palette[k] != values[i]) k++;
            if (k == size) palette[size++] = values[i];
            index[i] = k;
        }
        if (size > 8) { out.bytes(body, s.biomeStart, s.biomeEnd - s.biomeStart); return; }
        int bits = 32 - Integer.numberOfLeadingZeros(size - 1);
        out.u8(bits);
        if (bits == 0) { out.varint(palette[0]); return; }
        out.varint(size);
        for (int k = 0; k < size; k++) out.varint(palette[k]);
        int per = 64 / bits;
        for (int word = 0; word < (64 + per - 1) / per; word++) {
            long v = 0;
            for (int j = 0; j < per && word * per + j < 64; j++) v |= (long) index[word * per + j] << (j * bits);
            out.int64(v);
        }
    }

    // ---- shared model pieces ----------------------------------------------------------------

    static int yClass(int worldY, int minY) {
        int fromBottom = worldY - minY;
        if (fromBottom >= 0 && fromBottom < 6) return 1 + fromBottom;
        if (worldY >= 0 && worldY < 8) return 7 + worldY;
        return 0;
    }

    static long key3(int yc, int below, int west, int north) {
        return ((long) yc << 48) | ((long) (below + 4) << 32) | ((long) (west + 4) << 16) | (north + 4);
    }

    static long key1(int yc, int below) { return ((long) yc << 16) | (below + 4); }

    private static final class Freqs {
        final int[] f;
        final int[] cum;
        int total;
        Freqs(int[] f) {
            this.f = f; cum = new int[f.length + 1];
            sum();
        }
        void sum() {
            for (int i = 0; i < f.length; i++) cum[i + 1] = cum[i] + f[i];
            total = cum[f.length];
        }
    }

    private Freqs cellFreqs(int[] set, int yc, int below, int west, int north) {
        int m = set.length;
        Prior.Ctx x3 = prior.context3(key3(yc, below, west, north));
        Prior.Ctx x1 = prior.context1(key1(yc, below));
        long[] p = new long[m];
        long sum = 0;
        long uniform = SCALE / m;
        long d0 = prior.t0 * 10 + 4;
        for (int s = 0; s < m; s++) {
            int id = set[s];
            long c0 = id < prior.c0.length ? prior.c0[id] : 0;
            long p0 = (c0 * 10 * SCALE + 4 * uniform) / d0;
            long p1 = x1 == null ? p0 : ((long) x1.count(id) * 10 * SCALE + 4 * p0) / (x1.total * 10 + 4);
            long p3 = x3 == null ? p1 : ((long) x3.count(id) * 10 * SCALE + 4 * p1) / (x3.total * 10 + 4);
            p[s] = p3; sum += p3;
        }
        int[] f = new int[m];
        long room = 65536 - m;
        for (int s = 0; s < m; s++) f[s] = 1 + (sum == 0 ? (int) (room / m) : (int) (p[s] * room / sum));
        return new Freqs(f);
    }

    static final class State {
        int prevMode = MODE_NONE;
        int prevOrdered = 1;
        int prevTopId = -1;
        int[] prevSet = new int[0];
        int[] below;                // top layer of the previous section; null before the first
        /** Chances that a cell differs from the baseline, by its context; see {@link #differChance}. */
        final Bit[] cellDiffers = new Bit[64];
        /** Codes light arrays as the cells that differ from the baseline's. */
        final LightFrame.Model lightCells = new LightFrame.Model();
        final Bit[] sectionSame = bits(2), lightSame = bits(4), flags = bits(8), lightUniform = bits(2), lightFull = bits(2);
        final LongMap<Context> contexts = new LongMap<>(512);
        /** Counts the mixed sections coded, to tell which section a context's table belongs to. */
        int section;
    }

    private static Bit[] bits(int n) { Bit[] b = new Bit[n]; for (int i = 0; i < n; i++) b[i] = new Bit(); return b; }

    /** An adaptive binary probability. */
    static final class Bit {
        private int one = 32768, rate = 1;
        Bit() {}
        Bit(int one, int rate) { this.one = one; this.rate = rate; }
        void write(RangeEncoder coder, boolean value) {
            if (value) coder.encode(65536 - one, one, 65536); else coder.encode(0, 65536 - one, 65536);
            update(value);
        }
        boolean read(RangeDecoder coder) {
            boolean value = coder.target(65536) >= 65536 - one;
            if (value) coder.update(65536 - one, one); else coder.update(0, 65536 - one);
            update(value);
            return value;
        }
        /** Adapts quickly at first, then settles; probabilities stay within [1/2048, 2047/2048]. */
        private void update(boolean value) {
            one += ((value ? 65536 : 0) - one) >> rate;
            one = Math.max(32, Math.min(65504, one));
            if (rate < 6) rate++;
        }
    }

    // Indexes into State.flags.
    private static final int F_BIOMES = 0, F_PALETTE = 1, F_ENTITIES = 2, F_MASKS = 3;

    /** The parts of a baseline chunk body that a stream may refer to. */
    static final class Base {
        final byte[] body;
        final Parsed parsed;
        final LightModel.Tail tail;
        Base(byte[] body) { this.body = body; this.parsed = parse(body); this.tail = LightModel.parse(body, parsed.tailStart, parsed.end); }
        Sec section(int index) { return index < parsed.sections.size() ? parsed.sections.get(index) : null; }
        /** Offset of the light array for one kind and mask bit, or -1. */
        int light(int kind, int bit) {
            if (tail == null) return -1;
            long mask = kind == 0 ? tail.skyMask : tail.blockMask;
            if ((mask >>> bit & 1) == 0) return -1;
            int index = Long.bitCount(mask & ((1L << bit) - 1)) + (kind == 0 ? 0 : Long.bitCount(tail.skyMask));
            // Arrays of one value are never referred to: they cost next to nothing, and the fingerprint skips them.
            return LightModel.uniform(body, tail.arrayStart[index]) ? -1 : tail.arrayStart[index];
        }
    }

    /**
     * One context: the prior's table for the current section's states, and what this chunk has shown in the
     * context so far, which is blended into that table while coding.
     */
    static final class Context {
        private Freqs table;
        private int section;
        private int[] ids = new int[4], counts = new int[4];
        private int size, total;

        void add(int id) {
            total++;
            for (int i = 0; i < size; i++) if (ids[i] == id) { counts[i]++; return; }
            if (size == ids.length) { ids = Arrays.copyOf(ids, size * 2); counts = Arrays.copyOf(counts, size * 2); }
            ids[size] = id;
            counts[size++] = 1;
        }
    }

    /** The context of a cell, with its table made for the current section. */
    private Context context(State state, long key, int[] set, int yc, int below, int west, int north) {
        Context context = state.contexts.get(key);
        if (context == null) state.contexts.add(key, context = new Context());
        if (context.section != state.section) {
            context.table = cellFreqs(set, yc, below, west, north);
            context.section = state.section;
        }
        return context;
    }

    static final int ADAPT_K = 24;

    /**
     * Prior table blended with what the chunk has shown in the same context, written into {@code out}.
     * <p>
     * The quotients are of whole numbers below 2^53, where a division of doubles rounds down to the same whole
     * number as a division of longs, and takes a fraction of the time.
     */
    private static Freqs blend(Context seen, int[] set, Freqs out) {
        Freqs base = seen.table;
        if (seen.total == 0) return base;
        int m = set.length;
        long k = ADAPT_K, n = seen.total;
        int[] f = out.f;
        long room = 65536 - m;
        double divisor = (k + n) * 65536L;
        for (int s = 0; s < m; s++) f[s] = 1 + (int) ((double) (k * base.f[s] * room) / divisor);
        for (int i = 0; i < seen.size; i++) {
            int s = Arrays.binarySearch(set, seen.ids[i]);
            if (s >= 0) f[s] = 1 + (int) ((double) ((k * base.f[s] + seen.counts[i] * 65536L) * room) / divisor);
        }
        out.sum();
        return out;
    }

    static int[] sortedDistinct(int[] cells) {
        long[] seen = new long[512];
        int last = -1, highest = 0;
        boolean small = true;
        for (int id : cells) {
            if (id < 0 || id >= 32768) { small = false; break; }
            if (id == last) continue;
            seen[id >> 6] |= 1L << id;
            last = id;
            if (id > highest) highest = id;
        }
        if (small && cells.length > 0) {
            int count = 0;
            for (int w = 0; w <= highest >> 6; w++) count += Long.bitCount(seen[w]);
            int[] distinct = new int[count];
            for (int w = 0, n = 0; n < count; w++) {
                for (long bits = seen[w]; bits != 0; bits &= bits - 1) distinct[n++] = w << 6 | Long.numberOfTrailingZeros(bits);
            }
            return distinct;
        }
        int[] copy = cells.clone();
        Arrays.sort(copy);
        int n = 0;
        for (int i = 0; i < copy.length; i++) if (i == 0 || copy[i] != copy[i - 1]) copy[n++] = copy[i];
        return Arrays.copyOf(copy, n);
    }

    private static int topCenter(int[] cells) { return cells[15 * 256 + 8 * 16 + 8]; }

    private static int[] topLayer(int[] cells) { return Arrays.copyOfRange(cells, CELLS - 256, CELLS); }

    void advance(State state, int mode, int[] cells) {
        state.prevMode = mode;
        if (cells == null) { state.prevSet = new int[0]; state.below = null; state.prevTopId = -1; return; }
        state.prevSet = sortedDistinct(cells);
        state.below = topLayer(cells);
        state.prevTopId = topCenter(cells);
    }

    // ---- palette layout (freshly generated chunks) ------------------------------------------

    private static final int[] RANK_FREQ = {26000, 12500, 6600, 3800, 2800, 2000, 1350, 950, 400, 250, 170, 100, 60, 90, 60, 3900};
    private static final int RANK_ESCAPE = 14, RANK_UNUSED = 15;
    private static final int[] UNUSED_COUNT_FREQ = {28000, 26000, 7000, 2000, 1000, 500, 500, 536};
    private static final int[] UNUSED_COUNT_CUM = new int[UNUSED_COUNT_FREQ.length + 1];
    private static final int ORDERED_AFTER_ORDERED = 60000; // probability (of 65536) that "palette in first-appearance order" repeats
    static {
        for (int i = 0; i < UNUSED_COUNT_FREQ.length; i++) UNUSED_COUNT_CUM[i + 1] = UNUSED_COUNT_CUM[i] + UNUSED_COUNT_FREQ[i];
    }

    private static int orderedProbability(int prevOrdered) {
        return prevOrdered == 1 ? ORDERED_AFTER_ORDERED : 65536 - ORDERED_AFTER_ORDERED;
    }

    private void encodeOrderedFlag(RangeEncoder coder, boolean ordered, int prevOrdered) {
        int one = orderedProbability(prevOrdered);
        if (ordered) coder.encode(0, one, 65536); else coder.encode(one, 65536 - one, 65536);
    }

    private boolean decodeOrderedFlag(RangeDecoder coder, int prevOrdered) {
        int one = orderedProbability(prevOrdered);
        boolean ordered = coder.target(65536) < one;
        if (ordered) coder.update(0, one); else coder.update(one, 65536 - one);
        return ordered;
    }

    /** Active symbols' total and the cumulative start of {@code symbol}, with impossible symbols excluded. */
    private static int rankTotal(int remaining, int unusedLeft) {
        int total = 0;
        for (int s = 0; s < RANK_FREQ.length; s++) if (rankAllowed(s, remaining, unusedLeft)) total += RANK_FREQ[s];
        return total;
    }

    private static boolean rankAllowed(int symbol, int remaining, int unusedLeft) {
        if (symbol == RANK_UNUSED) return unusedLeft > 0;
        if (symbol == RANK_ESCAPE) return remaining > RANK_ESCAPE;
        return symbol < remaining;
    }

    private static int rankCumulative(int symbol, int remaining, int unusedLeft) {
        int cumulative = 0;
        for (int s = 0; s < symbol; s++) if (rankAllowed(s, remaining, unusedLeft)) cumulative += RANK_FREQ[s];
        return cumulative;
    }

    private void encodePaletteLayout(RangeEncoder coder, int[] cells, int[] palette) {
        List<Integer> remaining = new ArrayList<>();
        for (int id : firstAppearance(cells)) remaining.add(id);
        // a duplicate of a used id counts as unused: ids are consumed as they are met
        List<Integer> probe = new ArrayList<>(remaining);
        int unused = 0;
        for (int id : palette) { if (!probe.remove((Integer) id)) unused++; }
        int symbol = Math.min(unused, 7);
        coder.encode(UNUSED_COUNT_CUM[symbol], UNUSED_COUNT_FREQ[symbol], 65536);
        if (symbol == 7) coder.encode(unused - 7, 1, 256);
        int unusedLeft = unused;
        for (int id : palette) {
            int rank = remaining.indexOf(id);
            int total = rankTotal(remaining.size(), unusedLeft);
            if (rank < 0) {
                coder.encode(rankCumulative(RANK_UNUSED, remaining.size(), unusedLeft), RANK_FREQ[RANK_UNUSED], total);
                coder.encode(id, 1, 32768);
                unusedLeft--;
            } else {
                int sym = Math.min(rank, RANK_ESCAPE);
                coder.encode(rankCumulative(sym, remaining.size(), unusedLeft), RANK_FREQ[sym], total);
                if (sym == RANK_ESCAPE) coder.encode(rank - RANK_ESCAPE, 1, 256);
                remaining.remove(rank);
            }
        }
    }

    private int[] decodePaletteLayout(RangeDecoder coder, int[] cells) {
        List<Integer> remaining = new ArrayList<>();
        for (int id : firstAppearance(cells)) remaining.add(id);
        int target = coder.target(65536), symbol = 0;
        while (symbol < 7 && UNUSED_COUNT_CUM[symbol + 1] <= target) symbol++;
        coder.update(UNUSED_COUNT_CUM[symbol], UNUSED_COUNT_FREQ[symbol]);
        int unused = symbol;
        if (symbol == 7) { int extra = coder.target(256); coder.update(extra, 1); unused = 7 + extra; }
        int count = remaining.size() + unused;
        if (count > 256) throw new IllegalArgumentException("palette size");
        int[] palette = new int[count];
        int unusedLeft = unused;
        for (int j = 0; j < count; j++) {
            int total = rankTotal(remaining.size(), unusedLeft);
            int at = coder.target(total), cumulative = 0, sym = 0;
            while (true) {
                if (rankAllowed(sym, remaining.size(), unusedLeft)) {
                    if (cumulative + RANK_FREQ[sym] > at) break;
                    cumulative += RANK_FREQ[sym];
                }
                if (++sym >= RANK_FREQ.length) throw new IllegalArgumentException("palette layout");
            }
            coder.update(cumulative, RANK_FREQ[sym]);
            if (sym == RANK_UNUSED) {
                int id = coder.target(32768);
                coder.update(id, 1);
                palette[j] = id; unusedLeft--;
            } else {
                int rank = sym;
                if (sym == RANK_ESCAPE) { int extra = coder.target(256); coder.update(extra, 1); rank = RANK_ESCAPE + extra; }
                if (rank >= remaining.size()) throw new IllegalArgumentException("palette rank");
                palette[j] = remaining.remove(rank);
            }
        }
        return palette;
    }

    // ---- encoding ---------------------------------------------------------------------------

    /** Encodes {@code body}, or returns null when it is not a chunk body this codec understands. */
    public byte[] encode(byte[] body, int minY) { return encode(body, minY, null, 0L); }

    /**
     * As {@link #encode(byte[], int)}, coding differences from {@code baseline} (a chunk body in the same
     * layout); {@code use} says which of its parts the decoder is known to hold identically.
     */
    public byte[] encode(byte[] body, int minY, byte[] baseline, long use) {
        try {
            return encodeChecked(body, minY, baseline == null || use == 0 ? null : new Base(baseline), use);
        } catch (IllegalArgumentException | IndexOutOfBoundsException unsupported) {
            return null;
        }
    }

    /** Encodes, decodes the result again and returns it only when the round trip reproduces {@code body}. */
    public byte[] encodeVerified(byte[] body, int minY) { return encodeVerified(body, minY, null, 0L); }

    public byte[] encodeVerified(byte[] body, int minY, byte[] baseline, long use) {
        byte[] encoded = encode(body, minY, baseline, use);
        if (encoded == null) return null;
        try {
            return Arrays.equals(decode(encoded, minY, baseline), body) ? encoded : null;
        } catch (RuntimeException broken) {
            return null;
        }
    }

    private static boolean same(byte[] a, int aFrom, int aTo, byte[] b, int bFrom, int bTo) {
        return Arrays.equals(a, aFrom, aTo, b, bFrom, bTo);
    }

    private byte[] encodeChecked(byte[] body, int minY, Base base, long use) {
        Parsed parsed = parse(body);
        Out raw = new Out();
        RangeEncoder coder = new RangeEncoder();
        State state = new State();
        boolean recomputed = heightmapsFollow(parsed, minY);
        boolean usual = recomputed && Arrays.equals(parsed.hmTypes, USUAL_TYPES);
        // Sections the decoder must not use.
        long unusable = base == null ? 0 : ~use & ((1L << Math.min(parsed.sections.size(), 62)) - 1);
        int head = base != null ? BASELINE_FORMAT : FORMAT;
        if (base != null && (use & USE_LIGHT) != 0) head |= LIGHT_TRUSTED;
        if (base != null && (use & USE_REST) != 0) head |= REST_TRUSTED;
        if (base != null && unusable == 0) head |= ALL_TRUSTED;
        if (usual) head |= USUAL_HEIGHTMAPS;
        raw.u8(head);
        if (base != null && unusable != 0) raw.varlong(unusable);
        if (!usual) {
            raw.u8(recomputed ? 1 : 0);
            if (recomputed) {
                raw.varint(parsed.hmCount);
                for (int type : parsed.hmTypes) raw.varint(type);
            } else raw.bytes(body, parsed.hmStart, parsed.hmEnd - parsed.hmStart);
        }
        raw.varint(parsed.sections.size());
        int previousSame = 1;
        for (int index = 0; index < parsed.sections.size(); index++) {
            Sec s = parsed.sections.get(index);
            Sec known = trusted(base, use, index);
            if (known != null && known.cells != null) {
                boolean identical = same(body, s.start, s.end, base.body, known.start, known.end);
                state.sectionSame[previousSame].write(coder, identical);
                previousSame = identical ? 1 : 0;
                if (identical) {
                    advance(state, classify(body, s), s.cells);
                    continue;
                }
            }
            int mode = classify(body, s);
            int[] row = prior.modeFreq[state.prevMode];
            int cumulative = 0;
            for (int k = 0; k < mode; k++) cumulative += row[k];
            coder.encode(cumulative, row[mode], 65536);
            if (mode == MODE_UNIFORM) {
                encodeUniform(coder, s.block.palette[0], state.prevTopId);
                encodeBiomes(coder, raw, state, body, s, base, known);
            } else if (mode == MODE_MODELLED) {
                int[] cells = known != null ? known.cells : null;
                encodePresence(coder, sortedDistinct(s.cells), cells != null ? sortedDistinct(cells) : state.prevSet);
                encodeCells(coder, s.cells, state, index, minY, cells);
                boolean basePalette = false;
                if (cells != null && known.block.palette != null) {
                    basePalette = Arrays.equals(known.block.palette, s.block.palette);
                    state.flags[F_PALETTE].write(coder, basePalette);
                }
                if (!basePalette) {
                    int[] natural = firstAppearance(s.cells);
                    boolean ordered = natural != null && Arrays.equals(natural, s.block.palette);
                    encodeOrderedFlag(coder, ordered, state.prevOrdered);
                    if (!ordered) encodePaletteLayout(coder, s.cells, s.block.palette);
                    state.prevOrdered = ordered ? 1 : 0;
                }
                encodeBiomes(coder, raw, state, body, s, base, known);
            } else {
                raw.varint(s.end - s.start);
                raw.bytes(body, s.start, s.end - s.start);
            }
            advance(state, mode, mode == MODE_RAW && s.cells == null ? null : s.cells);
        }
        LightModel.Tail tail = LightModel.parse(body, parsed.tailStart, parsed.end);
        if (tail == null) {
            raw.u8(0);
            raw.varint(parsed.end - parsed.tailStart);
            raw.bytes(body, parsed.tailStart, parsed.end - parsed.tailStart);
        } else {
            raw.u8(1);
            // Light arrays and the rest after the sections are trusted separately.
            Base lit = base != null && (use & USE_LIGHT) != 0 && base.tail != null ? base : null;
            Base rest = base != null && (use & USE_REST) != 0 && base.tail != null ? base : null;
            boolean sameEntities = false, sameMasks = false;
            if (rest != null) {
                sameEntities = same(body, tail.beStart, tail.beEnd, rest.body, rest.tail.beStart, rest.tail.beEnd);
                state.flags[F_ENTITIES].write(coder, sameEntities);
            }
            if (!sameEntities) {
                raw.varint(tail.beEnd - tail.beStart);
                raw.bytes(body, tail.beStart, tail.beEnd - tail.beStart);
            }
            if (rest != null) {
                sameMasks = same(body, tail.beEnd, tail.masksEnd, rest.body, rest.tail.beEnd, rest.tail.masksEnd);
                state.flags[F_MASKS].write(coder, sameMasks);
            }
            if (!sameMasks) {
                raw.varint(tail.masksEnd - tail.beEnd);
                raw.bytes(body, tail.beEnd, tail.masksEnd - tail.beEnd);
            }
            List<int[]> cellsBySection = new ArrayList<>();
            for (Sec s : parsed.sections) cellsBySection.add(s.cells);
            encodeLight(coder, body, tail, cellsBySection, lit, state);
        }
        byte[] rangeBytes = coder.finish();
        Out out = new Out();
        out.varint(raw.len);
        out.bytes(raw.buf, 0, raw.len);
        out.bytes(rangeBytes, 0, rangeBytes.length);
        return out.toArray();
    }

    /** The baseline section the decoder is known to hold identically, or null. */
    private static Sec trusted(Base base, long use, int index) {
        return base != null && (use & (1L << index)) != 0 && index < 63 ? base.section(index) : null;
    }

    private static void encodeBiomes(RangeEncoder coder, Out raw, State state, byte[] body, Sec s, Base blocks, Sec known) {
        if (known != null) {
            boolean identical = same(body, s.biomeStart, s.biomeEnd, blocks.body, known.biomeStart, known.biomeEnd);
            state.flags[F_BIOMES].write(coder, identical);
            if (identical) return;
        }
        raw.bytes(body, s.biomeStart, s.biomeEnd - s.biomeStart);
    }

    private static void decodeBiomes(RangeDecoder coder, Reader raw, State state, Out sections, Base blocks, Sec known) {
        if (known != null && state.flags[F_BIOMES].read(coder)) {
            sections.bytes(blocks.body, known.biomeStart, known.biomeEnd - known.biomeStart);
            return;
        }
        int from = raw.p;
        skipBiomes(raw);
        sections.bytes(raw.b, from, raw.p - from);
    }

    private void encodeUniform(RangeEncoder coder, int id, int prevTopId) {
        int ctx = prior.uniformContext(prevTopId);
        Prior.Ctx dist = prior.uniformDistribution[ctx];
        int[] f = prior.uniformFreq(ctx);
        int symbol = -1, escape = -1;
        for (int i = 0; i < dist.ids.length; i++) {
            if (dist.ids[i] == id) symbol = i;
            if (dist.ids[i] == Prior.ESCAPE) escape = i;
        }
        int use = symbol >= 0 ? symbol : escape;
        int cumulative = 0;
        for (int i = 0; i < use; i++) cumulative += f[i];
        int total = 0;
        for (int v : f) total += v;
        coder.encode(cumulative, f[use], total);
        if (symbol < 0) coder.encode(id, 1, 32768);
    }

    private int decodeUniform(RangeDecoder coder, int prevTopId) {
        int ctx = prior.uniformContext(prevTopId);
        Prior.Ctx dist = prior.uniformDistribution[ctx];
        int[] f = prior.uniformFreq(ctx);
        int total = 0;
        for (int v : f) total += v;
        int target = coder.target(total), cumulative = 0, symbol = 0;
        while (symbol < f.length - 1 && cumulative + f[symbol] <= target) cumulative += f[symbol++];
        coder.update(cumulative, f[symbol]);
        if (dist.ids[symbol] != Prior.ESCAPE) return dist.ids[symbol];
        int raw = coder.target(32768);
        coder.update(raw, 1);
        return raw;
    }

    private void encodePresence(RangeEncoder coder, int[] set, int[] prevSet) {
        for (int k = 0; k < prior.presenceIds.length; k++) {
            int id = prior.presenceIds[k];
            boolean present = Arrays.binarySearch(set, id) >= 0;
            boolean before = Arrays.binarySearch(prevSet, id) >= 0;
            int one = clamp(before ? prior.presenceAfterPresent[k] : prior.presenceAfterAbsent[k]);
            if (present) coder.encode(65536 - one, one, 65536); else coder.encode(0, 65536 - one, 65536);
        }
        int[] others = new int[set.length];
        int c = 0;
        for (int id : set) if (Arrays.binarySearch(presenceSorted, id) < 0) others[c++] = id;
        int symbol = Math.min(c, 7);
        coder.encode(OTHER_CUM[symbol], OTHER_FREQ[symbol], 65536);
        if (symbol == 7) coder.encode(c - 7, 1, 256);
        for (int i = 0; i < c; i++) coder.encode(others[i], 1, 32768);
    }

    private int[] decodePresence(RangeDecoder coder, int[] prevSet) {
        int[] found = new int[prior.presenceIds.length + 264];
        int n = 0;
        for (int k = 0; k < prior.presenceIds.length; k++) {
            int id = prior.presenceIds[k];
            boolean before = Arrays.binarySearch(prevSet, id) >= 0;
            int one = clamp(before ? prior.presenceAfterPresent[k] : prior.presenceAfterAbsent[k]);
            int target = coder.target(65536);
            if (target >= 65536 - one) { coder.update(65536 - one, one); found[n++] = id; }
            else coder.update(0, 65536 - one);
        }
        int target = coder.target(65536), symbol = 0;
        while (symbol < 7 && OTHER_CUM[symbol + 1] <= target) symbol++;
        coder.update(OTHER_CUM[symbol], OTHER_FREQ[symbol]);
        int c = symbol;
        if (symbol == 7) { int extra = coder.target(256); coder.update(extra, 1); c = 7 + extra; }
        for (int i = 0; i < c; i++) {
            int id = coder.target(32768);
            coder.update(id, 1);
            found[n++] = id;
        }
        int[] set = Arrays.copyOf(found, n);
        Arrays.sort(set);
        return set;
    }

    private static int clamp(int p) { return Math.max(16, Math.min(65520, p)); }

    /**
     * The chance that a cell differs from the baseline, by which of the cells already coded around it do and
     * whether the baseline has air there: differences come in clumps, such as the edge of a tree.
     */
    private Bit differChance(State state, boolean[] differs, int i, int baseId) {
        int x = i & 15, z = (i >> 4) & 15, y = i >> 8;
        int context = (y > 0 && differs[i - 256] ? 1 : 0) | (x > 0 && differs[i - 1] ? 2 : 0) | (z > 0 && differs[i - 16] ? 4 : 0)
            | (x > 1 && differs[i - 2] ? 8 : 0) | (z > 0 && x < 15 && differs[i - 15] ? 16 : 0) | (info.isAir(baseId) ? 32 : 0);
        Bit chance = state.cellDiffers[context];
        if (chance == null) state.cellDiffers[context] = chance = (context & 31) == 0 ? new Bit(120, 4) : new Bit(24000, 3);
        return chance;
    }

    private void encodeCells(RangeEncoder coder, int[] cells, State state, int sectionIndex, int minY, int[] base) {
        int[] set = sortedDistinct(cells);
        int m = set.length;
        if (m <= 1) return;
        state.section++;
        Freqs blended = new Freqs(new int[m]);
        boolean[] differs = base == null ? null : new boolean[CELLS];
        for (int i = 0; i < CELLS; i++) {
            int x = i & 15, z = (i >> 4) & 15, y = i >> 8;
            int below = y > 0 ? cells[i - 256] : state.below != null ? state.below[i] : -1;
            int west = x > 0 ? cells[i - 1] : -2, north = z > 0 ? cells[i - 16] : -3;
            int yc = yClass(minY + sectionIndex * 16 + y, minY);
            long key = key3(yc, below, west, north);
            // Where the baseline's value sits in this section's set, or negative when it cannot be the value.
            int expected = base == null ? -1 : Arrays.binarySearch(set, base[i]);
            boolean hit = false;
            if (expected >= 0) {
                hit = cells[i] == base[i];
                differChance(state, differs, i, base[i]).write(coder, !hit);
            }
            Context context = state.contexts.get(key);
            if (!hit) {
                context = context(state, key, set, yc, below, west, north);
                Freqs table = blend(context, set, blended);
                int symbol = Arrays.binarySearch(set, cells[i]);
                if (expected < 0) coder.encode(table.cum[symbol], table.f[symbol], table.total);
                else coder.encode(table.cum[symbol] - (symbol > expected ? table.f[expected] : 0), table.f[symbol], table.total - table.f[expected]);
            }
            if (differs != null) differs[i] = cells[i] != base[i];
            if (context == null) state.contexts.add(key, context = new Context());
            context.add(cells[i]);
        }
    }

    private int[] decodeCells(RangeDecoder coder, int[] set, State state, int sectionIndex, int minY, int[] base) {
        int m = set.length;
        int[] cells = new int[CELLS];
        if (m == 1) { Arrays.fill(cells, set[0]); return cells; }
        state.section++;
        Freqs blended = new Freqs(new int[m]);
        boolean[] differs = base == null ? null : new boolean[CELLS];
        for (int i = 0; i < CELLS; i++) {
            int x = i & 15, z = (i >> 4) & 15, y = i >> 8;
            int below = y > 0 ? cells[i - 256] : state.below != null ? state.below[i] : -1;
            int west = x > 0 ? cells[i - 1] : -2, north = z > 0 ? cells[i - 16] : -3;
            int yc = yClass(minY + sectionIndex * 16 + y, minY);
            long key = key3(yc, below, west, north);
            int expected = base == null ? -1 : Arrays.binarySearch(set, base[i]);
            boolean hit = expected >= 0 && !differChance(state, differs, i, base[i]).read(coder);
            Context context = state.contexts.get(key);
            if (hit) cells[i] = base[i];
            else {
                context = context(state, key, set, yc, below, west, north);
                Freqs table = blend(context, set, blended);
                if (expected < 0) {
                    int target = coder.target(table.total);
                    int symbol = 0;
                    while (symbol < m - 1 && table.cum[symbol + 1] <= target) symbol++;
                    coder.update(table.cum[symbol], table.f[symbol]);
                    cells[i] = set[symbol];
                } else {
                    // The baseline's value is left out of the choice.
                    int target = coder.target(table.total - table.f[expected]);
                    int last = expected == m - 1 ? m - 2 : m - 1;
                    int symbol = 0, cumulative = 0;
                    while (true) {
                        if (symbol != expected) {
                            if (symbol == last || cumulative + table.f[symbol] > target) break;
                            cumulative += table.f[symbol];
                        }
                        symbol++;
                    }
                    coder.update(cumulative, table.f[symbol]);
                    cells[i] = set[symbol];
                }
            }
            if (differs != null) differs[i] = cells[i] != base[i];
            if (context == null) state.contexts.add(key, context = new Context());
            context.add(cells[i]);
        }
        return cells;
    }

    // ---- heightmaps -------------------------------------------------------------------------

    private boolean heightmapsFollow(Parsed parsed, int minY) {
        if (parsed.hmCount == 0) return false;
        int[][] cells = new int[parsed.sections.size()][];
        for (int i = 0; i < cells.length; i++) {
            cells[i] = parsed.sections.get(i).cells;
            if (cells[i] == null) return false;
        }
        for (int i = 0; i < parsed.hmCount; i++) {
            int type = parsed.hmTypes[i];
            if (type < 0 || type > 5) return false;
            long[] expected = computeHeightmap(cells, type);
            if (!Arrays.equals(expected, parsed.hmData[i])) return false;
        }
        return true;
    }

    private long[] computeHeightmap(int[][] sections, int type) {
        int total = sections.length * 16;
        int bits = 32 - Integer.numberOfLeadingZeros(total); // ceilLog2(total + 1)
        int per = 64 / bits;
        long[] longs = new long[(256 + per - 1) / per];
        for (int column = 0; column < 256; column++) {
            int height = 0;
            find:
            for (int section = sections.length - 1; section >= 0; section--) {
                int[] cells = sections[section];
                for (int y = 15; y >= 0; y--) {
                    if (info.heightmapTest(type, cells[(y << 8) | column])) {
                        height = section * 16 + y + 1;
                        break find;
                    }
                }
            }
            longs[column / per] |= (long) height << ((column % per) * bits);
        }
        return longs;
    }

    // ---- decoding ---------------------------------------------------------------------------

    public byte[] decode(byte[] encoded, int minY) { return decode(encoded, minY, null); }

    /** Whether the stream needs a baseline body to be decoded. */
    public static boolean usesBaseline(byte[] encoded) {
        Reader head = new Reader(encoded, 0, encoded.length);
        head.varint();
        return (head.u8() & FORMAT_BITS) == BASELINE_FORMAT;
    }

    public byte[] decode(byte[] encoded, int minY, byte[] baseline) {
        Reader head = new Reader(encoded, 0, encoded.length);
        int rawLength = head.varint();
        int rawStart = head.p;
        if (rawLength < 0 || rawLength > encoded.length - rawStart) throw new IllegalArgumentException("raw length");
        Reader raw = new Reader(encoded, rawStart, rawStart + rawLength);
        RangeDecoder coder = new RangeDecoder(encoded, rawStart + rawLength, encoded.length);
        State state = new State();
        int flags = raw.u8(), format = flags & FORMAT_BITS;
        Base base = null;
        long use = 0;
        if (format == BASELINE_FORMAT) {
            if (baseline == null) throw new IllegalArgumentException("baseline needed");
            use = ~((flags & ALL_TRUSTED) != 0 ? 0 : raw.varlong()) & USE_ALL_SECTIONS;
            if ((flags & LIGHT_TRUSTED) != 0) use |= USE_LIGHT;
            if ((flags & REST_TRUSTED) != 0) use |= USE_REST;
            base = new Base(baseline);
        } else if (format != FORMAT || (flags & (LIGHT_TRUSTED | ALL_TRUSTED | REST_TRUSTED)) != 0) throw new IllegalArgumentException("format");
        boolean usual = (flags & USUAL_HEIGHTMAPS) != 0;
        boolean recomputed = usual || raw.u8() == 1;
        int hmCount = 0;
        int[] hmTypes = null;
        int hmFrom = 0, hmLength = 0;
        if (usual) {
            hmCount = USUAL_TYPES.length;
            hmTypes = USUAL_TYPES;
        } else if (recomputed) {
            hmCount = raw.varint();
            if (hmCount < 0 || hmCount > 8) throw new IllegalArgumentException("heightmaps");
            hmTypes = new int[hmCount];
            for (int i = 0; i < hmCount; i++) hmTypes[i] = raw.varint();
        } else {
            int begin = raw.p;
            int n = raw.varint();
            if (n < 0 || n > 8) throw new IllegalArgumentException("heightmaps");
            for (int i = 0; i < n; i++) { raw.varint(); raw.skip(raw.varint() * 8); }
            hmFrom = begin; hmLength = raw.p - begin;
        }
        int count = raw.varint();
        if (count < 0 || count > MAX_SECTIONS) throw new IllegalArgumentException("sections");
        Out sections = new Out();
        List<int[]> decodedCells = new ArrayList<>();
        int previousSame = 1;
        for (int index = 0; index < count; index++) {
            Sec known = trusted(base, use, index);
            if (known != null && known.cells != null) {
                boolean identical = state.sectionSame[previousSame].read(coder);
                previousSame = identical ? 1 : 0;
                if (identical) {
                    sections.bytes(base.body, known.start, known.end - known.start);
                    advance(state, classify(base.body, known), known.cells);
                    decodedCells.add(known.cells);
                    continue;
                }
            }
            int[] row = prior.modeFreq[state.prevMode];
            int target = coder.target(65536), mode = 0, cumulative = 0;
            while (mode < 2 && cumulative + row[mode] <= target) cumulative += row[mode++];
            coder.update(cumulative, row[mode]);
            int[] cells;
            if (mode == MODE_UNIFORM) {
                int id = decodeUniform(coder, state.prevTopId);
                sections.int16(info.isAir(id) ? 0 : CELLS);
                sections.u8(0); sections.varint(id);
                decodeBiomes(coder, raw, state, sections, base, known);
                cells = new int[CELLS];
                Arrays.fill(cells, id);
            } else if (mode == MODE_MODELLED) {
                int[] guess = known != null ? known.cells : null;
                int[] set = decodePresence(coder, guess != null ? sortedDistinct(guess) : state.prevSet);
                if (set.length == 0) throw new IllegalArgumentException("empty palette");
                cells = decodeCells(coder, set, state, index, minY, guess);
                int[] palette;
                if (guess != null && known.block.palette != null && state.flags[F_PALETTE].read(coder)) {
                    palette = known.block.palette;
                } else {
                    boolean ordered = decodeOrderedFlag(coder, state.prevOrdered);
                    palette = ordered ? firstAppearance(cells) : decodePaletteLayout(coder, cells);
                    state.prevOrdered = ordered ? 1 : 0;
                }
                if (palette == null || !writeWithPalette(sections, cells, palette)) throw new IllegalArgumentException("not canonical");
                decodeBiomes(coder, raw, state, sections, base, known);
            } else if (mode == MODE_RAW) {
                int length = raw.varint();
                int from = raw.skip(length);
                sections.bytes(encoded, from, length);
                List<Sec> one = parseSections(encoded, from, from + length);
                cells = one.size() == 1 ? one.get(0).cells : null;
            } else throw new IllegalArgumentException("mode");
            advance(state, mode, cells);
            decodedCells.add(cells);
        }
        int lightMode = raw.u8();
        Out tailOut = new Out();
        if (lightMode == 0) {
            int tailLength = raw.varint();
            int tailFrom = raw.skip(tailLength);
            tailOut.bytes(encoded, tailFrom, tailLength);
        } else if (lightMode == 1) {
            Base lit = base != null && (use & USE_LIGHT) != 0 && base.tail != null ? base : null;
            Base rest = base != null && (use & USE_REST) != 0 && base.tail != null ? base : null;
            if (rest != null && state.flags[F_ENTITIES].read(coder)) {
                tailOut.bytes(rest.body, rest.tail.beStart, rest.tail.beEnd - rest.tail.beStart);
            } else {
                int beLength = raw.varint();
                tailOut.bytes(encoded, raw.skip(beLength), beLength);
            }
            byte[] masks = encoded;
            int masksFrom, masksLength;
            if (rest != null && state.flags[F_MASKS].read(coder)) {
                masks = rest.body; masksFrom = rest.tail.beEnd; masksLength = rest.tail.masksEnd - rest.tail.beEnd;
            } else {
                masksLength = raw.varint();
                masksFrom = raw.skip(masksLength);
            }
            tailOut.bytes(masks, masksFrom, masksLength);
            decodeLight(coder, masks, masksFrom, masksLength, decodedCells, tailOut, lit, state);
        } else throw new IllegalArgumentException("light mode");
        if (raw.p != raw.end) throw new IllegalArgumentException("trailing data");
        Out body = new Out();
        if (recomputed) {
            int[][] grid = decodedCells.toArray(new int[0][]);
            for (int[] cells : grid) if (cells == null) throw new IllegalArgumentException("heightmaps without cells");
            body.varint(hmCount);
            for (int type : hmTypes) {
                long[] longs = computeHeightmap(grid, type);
                body.varint(type); body.varint(longs.length);
                for (long v : longs) body.int64(v);
            }
        } else body.bytes(encoded, hmFrom, hmLength);
        body.varint(sections.len);
        body.bytes(sections.buf, 0, sections.len);
        body.bytes(tailOut.buf, 0, tailOut.len);
        return body.toArray();
    }

    // ---- light ------------------------------------------------------------------------------

    private int[] lightAir(List<int[]> cellsBySection, int bit, Map<Integer, int[]> cache) {
        int index = bit - 1;
        int[] cells = index >= 0 && index < cellsBySection.size() ? cellsBySection.get(index) : null;
        if (cells == null) return LightModel.unknownAir();
        return cache.computeIfAbsent(index, k -> LightModel.airMap(cells, info));
    }

    private void encodeLight(RangeEncoder coder, byte[] body, LightModel.Tail tail, List<int[]> cellsBySection, Base lit, State state) {
        Map<Integer, int[]> cache = new HashMap<>();
        int array = 0;
        for (int kind = 0; kind < LightModel.KINDS; kind++) {
            long mask = kind == 0 ? tail.skyMask : tail.blockMask;
            int previousSame = 1;
            for (int bit = 0; bit < 64; bit++) {
                if ((mask >>> bit & 1) == 0) continue;
                int at = tail.arrayStart[array++];
                boolean uniform = LightModel.uniform(body, at);
                state.lightUniform[kind].write(coder, uniform);
                if (uniform) { state.lightFull[kind].write(coder, body[at] != 0); continue; }
                int known = lit == null ? -1 : lit.light(kind, bit);
                if (known >= 0) {
                    boolean identical = same(body, at, at + LightModel.ARRAY_BYTES, lit.body, known, known + LightModel.ARRAY_BYTES);
                    state.lightSame[kind * 2 + previousSame].write(coder, identical);
                    previousSame = identical ? 1 : 0;
                    if (identical) continue;
                }
                if (known >= 0) {
                    state.lightCells.writeArray(coder, kind, Arrays.copyOfRange(body, at, at + LightModel.ARRAY_BYTES),
                        Arrays.copyOfRange(lit.body, known, known + LightModel.ARRAY_BYTES));
                } else LightModel.encode(prior, coder, kind, LightModel.unpack(body, at), lightAir(cellsBySection, bit, cache));
            }
        }
    }

    private void decodeLight(RangeDecoder coder, byte[] source, int masksFrom, int masksLength,
                             List<int[]> cellsBySection, Out out, Base lit, State state) {
        Reader r = new Reader(source, masksFrom, masksFrom + masksLength);
        long[] masks = new long[4];
        for (int m = 0; m < 4; m++) {
            int longs = r.varint();
            if (longs < 0 || longs > 1) throw new IllegalArgumentException("light masks");
            for (int i = 0; i < longs; i++) masks[m] = r.int64(r.skip(8));
        }
        if (r.p != r.end) throw new IllegalArgumentException("light masks");
        Map<Integer, int[]> cache = new HashMap<>();
        for (int kind = 0; kind < LightModel.KINDS; kind++) {
            long mask = masks[kind];
            out.varint(Long.bitCount(mask));
            int previousSame = 1;
            for (int bit = 0; bit < 64; bit++) {
                if ((mask >>> bit & 1) == 0) continue;
                out.varint(LightModel.ARRAY_BYTES);
                if (state.lightUniform[kind].read(coder)) {
                    int value = state.lightFull[kind].read(coder) ? 0xFF : 0;
                    for (int i = 0; i < LightModel.ARRAY_BYTES; i++) out.u8(value);
                    continue;
                }
                int known = lit == null ? -1 : lit.light(kind, bit);
                if (known >= 0) {
                    boolean identical = state.lightSame[kind * 2 + previousSame].read(coder);
                    previousSame = identical ? 1 : 0;
                    if (identical) { out.bytes(lit.body, known, LightModel.ARRAY_BYTES); continue; }
                }
                if (known >= 0) {
                    out.bytes(state.lightCells.readArray(coder, kind, Arrays.copyOfRange(lit.body, known, known + LightModel.ARRAY_BYTES)),
                        0, LightModel.ARRAY_BYTES);
                } else LightModel.pack(LightModel.decode(prior, coder, kind, lightAir(cellsBySection, bit, cache)), out);
            }
        }
    }

    private static void skipBiomes(Reader raw) {
        int bits = raw.u8();
        if (bits == 0) { raw.varint(); return; }
        if (bits <= 3) { int n = raw.varint(); for (int i = 0; i < n; i++) raw.varint(); }
        int per = 64 / bits;
        raw.skip(((64 + per - 1) / per) * 8);
    }
}
