package net.solecraft.networkcompression.chunkcodec;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Static statistics shared by both ends of a connection: how block states follow their neighbours,
 * which states appear together in a section and which uniform sections follow which. They are trained
 * offline from real chunks and shipped inside the jar, so no per-session learning state exists and a
 * lost or reordered chunk can never desynchronise the two sides.
 */
public final class Prior {
    static final int MAGIC = 0x4E435033; // "NCP3"
    static final int PRESENCE_IDS = 512;
    static final int UNIFORM_CONTEXTS = 9;
    static final int ESCAPE = -1;

    /** Counts of the states seen in one context. */
    static final class Ctx {
        final int[] ids;
        final int[] counts;
        final long total;

        Ctx(int[] ids, int[] counts) {
            this.ids = ids; this.counts = counts;
            long sum = 0;
            for (int count : counts) sum += count;
            this.total = sum;
        }

        int count(int id) {
            for (int i = 0; i < ids.length; i++) if (ids[i] == id) return counts[i];
            return 0;
        }
    }

    final long[] c0;
    final long t0;
    final Map<Long, Ctx> c1;
    final Map<Long, Ctx> c3;
    final int[] presenceIds;
    final int[] presenceAfterPresent;
    final int[] presenceAfterAbsent;
    final int[] uniformContextIds;
    final Ctx[] uniformDistribution;
    /** modeFreq[previousMode][mode] out of 65536; modes: 0 uniform, 1 modelled, 2 raw, previous 3 = none. */
    final int[][] modeFreq;
    /** Light nibble statistics keyed by {@link LightModel#fullKey} and {@link LightModel#reducedKey}. */
    final Map<Long, Ctx> light;
    private final java.util.concurrent.ConcurrentHashMap<Long, int[]> lightCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int[] FLAT_LIGHT = new int[17];
    static { for (int i = 0; i <= 16; i++) FLAT_LIGHT[i] = i * 4096; }
    private final int[][] uniformFreq = new int[UNIFORM_CONTEXTS][];

    /** {@link #c1} and {@link #c3} again, for quick lookups while coding; only read afterwards. */
    private final LongMap<Ctx> quick1, quick3;

    Ctx context1(long key) { return quick1.get(key); }

    Ctx context3(long key) { return quick3.get(key); }

    private static LongMap<Ctx> quick(Map<Long, Ctx> contexts) {
        LongMap<Ctx> quick = new LongMap<>(contexts.size());
        contexts.forEach(quick::add);
        return quick;
    }

    Prior(long[] c0, Map<Long, Ctx> c1, Map<Long, Ctx> c3, int[] presenceIds, int[] presenceAfterPresent,
          int[] presenceAfterAbsent, int[] uniformContextIds, Ctx[] uniformDistribution, int[][] modeFreq, Map<Long, Ctx> light) {
        this.c0 = c0; this.c1 = c1; this.c3 = c3;
        this.quick1 = quick(c1); this.quick3 = quick(c3);
        long sum = 0;
        for (long count : c0) sum += count;
        this.t0 = sum;
        this.presenceIds = presenceIds; this.presenceAfterPresent = presenceAfterPresent;
        this.presenceAfterAbsent = presenceAfterAbsent;
        this.uniformContextIds = uniformContextIds; this.uniformDistribution = uniformDistribution;
        this.modeFreq = modeFreq;
        this.light = light;
    }

    /** Cumulative frequencies (17 entries out of 65536) of the next light nibble in this context. */
    int[] lightCum(int kind, int air, int above, int west, int north) {
        long full = LightModel.fullKey(kind, air, above, west, north);
        int[] cached = lightCache.get(full);
        if (cached != null) return cached;
        Ctx ctx = light.get(full);
        if (ctx == null) {
            long reduced = LightModel.reducedKey(kind, air, above, west);
            cached = lightCache.get(reduced);
            if (cached != null) return cached;
            ctx = light.get(reduced);
            if (ctx == null) return FLAT_LIGHT;
            cached = lightQuantise(ctx);
            lightCache.put(reduced, cached);
            return cached;
        }
        cached = lightQuantise(ctx);
        lightCache.put(full, cached);
        return cached;
    }

    private static int[] lightQuantise(Ctx ctx) {
        long[] weight = new long[16];
        long sum = 16;
        java.util.Arrays.fill(weight, 1);
        for (int i = 0; i < ctx.ids.length; i++) { weight[ctx.ids[i]] += 32L * ctx.counts[i]; sum += 32L * ctx.counts[i]; }
        long room = 65536 - 16;
        long[] freq = new long[16];
        long total = 0;
        int best = 0;
        for (int i = 0; i < 16; i++) {
            freq[i] = 1 + weight[i] * room / sum;
            total += freq[i];
            if (weight[i] > weight[best]) best = i;
        }
        freq[best] += 65536 - total;
        int[] cum = new int[17];
        for (int i = 0; i < 16; i++) cum[i + 1] = cum[i] + (int) freq[i];
        return cum;
    }

    int uniformContext(int previousTopId) {
        for (int i = 0; i < uniformContextIds.length; i++) if (uniformContextIds[i] == previousTopId) return i;
        return UNIFORM_CONTEXTS - 1;
    }

    /** Quantised frequencies (each at least 1, total at most 65536) of one uniform-id context. */
    synchronized int[] uniformFreq(int context) {
        int[] cached = uniformFreq[context];
        if (cached == null) cached = uniformFreq[context] = quantise(uniformDistribution[context].counts);
        return cached;
    }

    static int[] quantise(int[] counts) {
        long sum = 0;
        for (int count : counts) sum += count;
        if (sum <= 0) sum = 1;
        int[] out = new int[counts.length];
        long room = 65536 - counts.length;
        for (int i = 0; i < counts.length; i++) out[i] = 1 + (int) (counts[i] * room / sum);
        return out;
    }

    // ---- serialisation ----------------------------------------------------------------------

    public static Prior read(InputStream stream) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(stream)))) {
            if (in.readInt() != MAGIC) throw new IOException("Not a chunk prior");
            int maxId = readVar(in);
            long[] c0 = new long[maxId + 1];
            int n0 = readVar(in);
            for (int i = 0; i < n0; i++) { int id = readVar(in); c0[id] = readVar(in); }
            Map<Long, Ctx> c1 = readContexts(in), c3 = readContexts(in);
            int k = readVar(in);
            int[] ids = new int[k], afterPresent = new int[k], afterAbsent = new int[k];
            for (int i = 0; i < k; i++) { ids[i] = readVar(in); afterPresent[i] = readVar(in); afterAbsent[i] = readVar(in); }
            int[] uniformContextIds = new int[UNIFORM_CONTEXTS - 1];
            for (int i = 0; i < uniformContextIds.length; i++) uniformContextIds[i] = readVar(in) - 1;
            Ctx[] uniform = new Ctx[UNIFORM_CONTEXTS];
            for (int i = 0; i < UNIFORM_CONTEXTS; i++) uniform[i] = readContext(in);
            int[][] modeFreq = new int[4][3];
            for (int[] row : modeFreq) for (int j = 0; j < 3; j++) row[j] = readVar(in);
            Map<Long, Ctx> light = readContexts(in);
            return new Prior(c0, c1, c3, ids, afterPresent, afterAbsent, uniformContextIds, uniform, modeFreq, light);
        }
    }

    public void write(OutputStream stream) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(stream)))) {
            out.writeInt(MAGIC);
            writeVar(out, c0.length - 1);
            int n0 = 0;
            for (long count : c0) if (count > 0) n0++;
            writeVar(out, n0);
            for (int id = 0; id < c0.length; id++) if (c0[id] > 0) { writeVar(out, id); writeVar(out, (int) c0[id]); }
            writeContexts(out, c1); writeContexts(out, c3);
            writeVar(out, presenceIds.length);
            for (int i = 0; i < presenceIds.length; i++) {
                writeVar(out, presenceIds[i]); writeVar(out, presenceAfterPresent[i]); writeVar(out, presenceAfterAbsent[i]);
            }
            for (int id : uniformContextIds) writeVar(out, id + 1);
            for (Ctx ctx : uniformDistribution) writeContext(out, ctx);
            for (int[] row : modeFreq) for (int value : row) writeVar(out, value);
            writeContexts(out, light);
        }
    }

    private static Map<Long, Ctx> readContexts(DataInputStream in) throws IOException {
        int n = readVar(in);
        Map<Long, Ctx> map = new HashMap<>(n * 2);
        long key = 0;
        for (int i = 0; i < n; i++) {
            key += readVarLong(in);
            map.put(key, readContext(in));
        }
        return map;
    }

    private static void writeContexts(DataOutputStream out, Map<Long, Ctx> map) throws IOException {
        long[] keys = map.keySet().stream().mapToLong(Long::longValue).sorted().toArray();
        writeVar(out, keys.length);
        long previous = 0;
        for (long key : keys) {
            writeVarLong(out, key - previous); previous = key;
            writeContext(out, map.get(key));
        }
    }

    private static Ctx readContext(DataInputStream in) throws IOException {
        int n = readVar(in);
        int[] ids = new int[n], counts = new int[n];
        for (int i = 0; i < n; i++) { ids[i] = readVar(in) - 1; counts[i] = readVar(in); }
        return new Ctx(ids, counts);
    }

    private static void writeContext(DataOutputStream out, Ctx ctx) throws IOException {
        writeVar(out, ctx.ids.length);
        for (int i = 0; i < ctx.ids.length; i++) { writeVar(out, ctx.ids[i] + 1); writeVar(out, ctx.counts[i]); }
    }

    static int readVar(DataInput in) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int b = in.readUnsignedByte();
            value |= (b & 0x7F) << shift;
            if (b < 0x80) return value;
        }
        throw new IOException("VarInt too long");
    }

    static long readVarLong(DataInput in) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 70; shift += 7) {
            int b = in.readUnsignedByte();
            value |= (long) (b & 0x7F) << shift;
            if (b < 0x80) return value;
        }
        throw new IOException("VarLong too long");
    }

    static void writeVar(DataOutput out, int value) throws IOException {
        while ((value & ~0x7F) != 0) { out.writeByte((value & 0x7F) | 0x80); value >>>= 7; }
        out.writeByte(value);
    }

    static void writeVarLong(DataOutput out, long value) throws IOException {
        while ((value & ~0x7FL) != 0) { out.writeByte((int) ((value & 0x7F) | 0x80)); value >>>= 7; }
        out.writeByte((int) value);
    }
}
