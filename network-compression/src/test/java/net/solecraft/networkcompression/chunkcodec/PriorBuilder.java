package net.solecraft.networkcompression.chunkcodec;

import java.util.*;

/** Offline trainer for {@link Prior}; run through {@link ChunkCodecBench}. */
final class PriorBuilder {
    private final Map<Long, Map<Integer, Integer>> c1 = new HashMap<>(), c3 = new HashMap<>();
    private long[] c0 = new long[1 << 15];
    private final int[][] modeCounts = new int[4][3];
    private final List<int[]> uniformObservations = new ArrayList<>();
    private final long[] presentAfterPresent = new long[1 << 15], presentAfterAbsent = new long[1 << 15], belowPresent = new long[1 << 15];
    private long modelledSections;
    int minCount3 = 3;

    private final Map<Long, int[]> light = new HashMap<>();
    int minLight = 2;

    void add(ChunkBodyCodec codec, byte[] body, int minY) {
        ChunkBodyCodec.Parsed parsed = ChunkBodyCodec.parse(body);
        ChunkBodyCodec.State state = new ChunkBodyCodec.State();
        for (int index = 0; index < parsed.sections.size(); index++) {
            ChunkBodyCodec.Sec s = parsed.sections.get(index);
            int mode = codec.classify(body, s);
            modeCounts[state.prevMode][mode]++;
            if (mode == ChunkBodyCodec.MODE_UNIFORM) uniformObservations.add(new int[] {state.prevTopId, s.block.palette[0]});
            if (mode == ChunkBodyCodec.MODE_MODELLED) {
                int[] cells = s.cells;
                int[] set = ChunkBodyCodec.sortedDistinct(cells);
                modelledSections++;
                for (int id : state.prevSet) belowPresent[id]++;
                for (int id : set) {
                    if (Arrays.binarySearch(state.prevSet, id) >= 0) presentAfterPresent[id]++; else presentAfterAbsent[id]++;
                }
                for (int i = 0; i < ChunkBodyCodec.CELLS; i++) {
                    int x = i & 15, z = (i >> 4) & 15, y = i >> 8;
                    int below = y > 0 ? cells[i - 256] : state.below != null ? state.below[i] : -1;
                    int west = x > 0 ? cells[i - 1] : -2, north = z > 0 ? cells[i - 16] : -3;
                    int yc = ChunkBodyCodec.yClass(minY + index * 16 + y, minY);
                    int id = cells[i];
                    c3.computeIfAbsent(ChunkBodyCodec.key3(yc, below, west, north), k -> new HashMap<>()).merge(id, 1, Integer::sum);
                    c1.computeIfAbsent(ChunkBodyCodec.key1(yc, below), k -> new HashMap<>()).merge(id, 1, Integer::sum);
                    c0[id]++;
                }
            }
            codec.advance(state, mode, s.cells);
        }
    }

    void addLight(ChunkBodyCodec codec, byte[] body) {
        ChunkBodyCodec.Parsed parsed = ChunkBodyCodec.parse(body);
        LightModel.Tail tail = LightModel.parse(body, parsed.tailStart, parsed.end);
        if (tail == null) return;
        int array = 0;
        for (int kind = 0; kind < LightModel.KINDS; kind++) {
            long mask = kind == 0 ? tail.skyMask : tail.blockMask;
            for (int bit = 0; bit < 64; bit++) {
                if ((mask >>> bit & 1) == 0) continue;
                int[] n = LightModel.unpack(body, tail.arrayStart[array++]);
                int index = bit - 1;
                int[] air = index >= 0 && index < parsed.sections.size() && parsed.sections.get(index).cells != null
                    ? LightModel.airMap(parsed.sections.get(index).cells, ChunkCodecBench.INFO) : LightModel.unknownAir();
                for (int step = 0; step < LightModel.NIBBLES; step++) {
                    int at = LightModel.order(step);
                    int above = LightModel.above(n, at), west = LightModel.west(n, at), north = LightModel.north(n, at);
                    light.computeIfAbsent(LightModel.fullKey(kind, air[at], above, west, north), k -> new int[16])[n[at]]++;
                    light.computeIfAbsent(LightModel.reducedKey(kind, air[at], above, west), k -> new int[16])[n[at]]++;
                }
            }
        }
    }

    Prior build() {
        int maxId = 0;
        for (int i = 0; i < c0.length; i++) if (c0[i] > 0) maxId = i;
        long[] counts0 = Arrays.copyOf(c0, maxId + 1);
        Map<Long, Prior.Ctx> out1 = new HashMap<>(), out3 = new HashMap<>();
        c1.forEach((k, v) -> out1.put(k, context(v)));
        c3.forEach((k, v) -> { Prior.Ctx ctx = context(v); if (ctx.total >= minCount3) out3.put(k, ctx); });

        Integer[] order = new Integer[1 << 15];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Long.compare(presentAfterPresent[b] + presentAfterAbsent[b], presentAfterPresent[a] + presentAfterAbsent[a]));
        int k = 0;
        while (k < Prior.PRESENCE_IDS && presentAfterPresent[order[k]] + presentAfterAbsent[order[k]] > 0) k++;
        int[] ids = new int[k], afterPresent = new int[k], afterAbsent = new int[k];
        for (int i = 0; i < k; i++) {
            int id = order[i];
            ids[i] = id;
            afterPresent[i] = clamp((presentAfterPresent[id] + 0.5) / (belowPresent[id] + 1.0));
            afterAbsent[i] = clamp((presentAfterAbsent[id] + 0.5) / (modelledSections - belowPresent[id] + 1.0));
        }

        Map<Integer, Integer> previousTop = new HashMap<>();
        Map<Integer, Integer> uniformIds = new HashMap<>();
        for (int[] o : uniformObservations) { previousTop.merge(o[0], 1, Integer::sum); uniformIds.merge(o[1], 1, Integer::sum); }
        int[] contextIds = new int[Prior.UNIFORM_CONTEXTS - 1];
        contextIds[0] = -1;
        List<Integer> tops = new ArrayList<>(previousTop.keySet());
        tops.remove(Integer.valueOf(-1));
        tops.sort((a, b) -> previousTop.get(b) - previousTop.get(a));
        int fill = 1;
        for (int id : tops) { if (fill == contextIds.length) break; contextIds[fill++] = id; }
        while (fill < contextIds.length) contextIds[fill++] = -2; // never matches
        List<Integer> common = new ArrayList<>(uniformIds.keySet());
        common.sort((a, b) -> uniformIds.get(b) - uniformIds.get(a));
        if (common.size() > 16) common = common.subList(0, 16);
        Prior.Ctx[] dist = new Prior.Ctx[Prior.UNIFORM_CONTEXTS];
        for (int c = 0; c < dist.length; c++) {
            Map<Integer, Integer> tally = new TreeMap<>();
            for (int id : common) tally.put(id, 1);
            tally.put(Prior.ESCAPE, 1);
            for (int[] o : uniformObservations) {
                int ctx = c < contextIds.length ? (o[0] == contextIds[c] ? c : -1) : -1;
                boolean other = c == dist.length - 1 && !contains(contextIds, o[0]);
                if (ctx == c || other) tally.merge(tally.containsKey(o[1]) ? o[1] : Prior.ESCAPE, 1, Integer::sum);
            }
            dist[c] = context(tally);
        }
        int[][] modeFreq = new int[4][3];
        for (int p = 0; p < 4; p++) {
            int[] counts = new int[3];
            for (int m = 0; m < 3; m++) counts[m] = modeCounts[p][m] + 1;
            modeFreq[p] = Prior.quantise(counts);
        }
        Map<Long, Prior.Ctx> outLight = new HashMap<>();
        light.forEach((key, counts) -> {
            long total = 0;
            for (int c : counts) total += c;
            if ((key & 1) == 0 && total < minLight) return;
            int n = 0;
            for (int c : counts) if (c > 0) n++;
            int[] lids = new int[n], values = new int[n];
            int j = 0;
            for (int sym = 0; sym < 16; sym++) if (counts[sym] > 0) { lids[j] = sym; values[j++] = counts[sym]; }
            outLight.put(key, new Prior.Ctx(lids, values));
        });
        return new Prior(counts0, out1, out3, ids, afterPresent, afterAbsent, contextIds, dist, modeFreq, outLight);
    }

    private static boolean contains(int[] values, int v) { for (int x : values) if (x == v) return true; return false; }
    private static int clamp(double p) { return Math.max(16, Math.min(65520, (int) (p * 65536))); }

    private static Prior.Ctx context(Map<Integer, Integer> counts) {
        int[] ids = new int[counts.size()], values = new int[counts.size()];
        int i = 0;
        for (Map.Entry<Integer, Integer> e : new TreeMap<>(counts).entrySet()) { ids[i] = e.getKey(); values[i++] = e.getValue(); }
        return new Prior.Ctx(ids, values);
    }
}
