package net.solecraft.networkcompression.chunkcodec;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.Deflater;

/** Offline benchmark/trainer: java ChunkCodecBench [--write prior.bin] capture.scpr... */
public final class ChunkCodecBench {
    static final BlockInfo INFO = new BlockInfo() {
        public boolean isAir(int id) { return id == 0 || id == 15090 || id == 15091; }
        public boolean heightmapTest(int type, int id) { return !isAir(id); }
        public int stateCount() { return 29671; }
    };

    public static void main(String[] args) throws Exception {
        Path write = null, fixtures = null;
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--write")) write = Path.of(args[++i]);
            else if (args[i].equals("--fixtures")) fixtures = Path.of(args[++i]);
            else files.add(Path.of(args[i]));
        }
        List<byte[]> chunks = new ArrayList<>(Scpr.chunkBodies(files).values());
        System.out.println("unique chunks: " + chunks.size());
        if (fixtures != null) {
            Files.createDirectories(fixtures);
            for (int i = 0; i < 6; i++) Files.write(fixtures.resolve("chunk-" + i + ".bin"), chunks.get(i * chunks.size() / 6));
            System.out.println("wrote 6 fixtures to " + fixtures);
        }
        int minY = -64;
        List<byte[]> train = new ArrayList<>(), test = new ArrayList<>();
        int stride = Integer.getInteger("train.stride", 1);
        for (int i = 0; i < chunks.size(); i++) { if (i % 2 == 0) { if ((i / 2) % stride == 0) train.add(chunks.get(i)); } else test.add(chunks.get(i)); }
        evaluate("half/half (train on even chunks, test on odd)", train, test, minY);
        if (write != null) {
            PriorBuilder all = new PriorBuilder();
            ChunkBodyCodec bootstrap = new ChunkBodyCodec(emptyPrior(), INFO);
            for (byte[] body : chunks) { all.add(bootstrap, body, minY); all.addLight(bootstrap, body); }
            Prior prior = all.build();
            try (OutputStream out = Files.newOutputStream(write)) { prior.write(out); }
            System.out.println("wrote " + write + " (" + Files.size(write) + " bytes), c3 contexts " + prior.c3.size() + ", c1 " + prior.c1.size());
            evaluate("trained on everything (optimistic)", chunks, chunks, minY);
        }
    }

    static void evaluate(String label, List<byte[]> train, List<byte[]> test, int minY) {
        PriorBuilder builder = new PriorBuilder();
        ChunkBodyCodec bootstrap = new ChunkBodyCodec(emptyPrior(), INFO);
        for (byte[] body : train) { builder.add(bootstrap, body, minY); builder.addLight(bootstrap, body); }
        Prior prior = builder.build();
        ChunkBodyCodec codec = new ChunkBodyCodec(prior, INFO);
        long original = 0, rangeBytes = 0, rawBytes = 0, deflated = 0, failed = 0, nanos = 0, decodeNanos = 0, hmFollowed = 0;
        for (byte[] body : test) {
            long t0 = System.nanoTime();
            byte[] encoded = codec.encode(body, minY);
            nanos += System.nanoTime() - t0;
            if (encoded == null) { failed++; continue; }
            long t1 = System.nanoTime();
            byte[] decoded = codec.decode(encoded, minY);
            decodeNanos += System.nanoTime() - t1;
            if (!Arrays.equals(decoded, body)) { failed++; continue; }
            int rawLength = 0, shift = 0, p = 0;
            while (true) { int b = encoded[p++] & 0xFF; rawLength |= (b & 0x7F) << shift; shift += 7; if (b < 0x80) break; }
            original += body.length; rawBytes += rawLength; rangeBytes += encoded.length - p - rawLength;
            deflated += deflate(Arrays.copyOfRange(encoded, p, p + rawLength));
            if (encoded[p + 1] == 1) hmFollowed++;
        }
        int n = test.size() - (int) failed;
        System.out.printf("%s: %d chunks (%d failed round trip), heightmaps derived in %d%n", label, test.size(), failed, hmFollowed);
        System.out.printf("  per chunk: original %d B | range-coded %d B | verbatim part %d B raw, ~%d B deflated | encode %.1f ms, decode %.1f ms%n",
            original / n, rangeBytes / n, rawBytes / n, deflated / n, nanos / 1e6 / n, decodeNanos / 1e6 / n);
    }

    static int deflate(byte[] data) {
        Deflater d = new Deflater(9);
        d.setInput(data); d.finish();
        byte[] buffer = new byte[data.length + 64];
        int n = d.deflate(buffer);
        d.end();
        return n;
    }

    static Prior emptyPrior() {
        return new Prior(new long[1], new HashMap<>(), new HashMap<>(), new int[0], new int[0], new int[0],
            new int[] {-1, -2, -2, -2, -2, -2, -2, -2},
            new Prior.Ctx[] {e(), e(), e(), e(), e(), e(), e(), e(), e()}, new int[][] {{21845, 21845, 21846}, {21845, 21845, 21846}, {21845, 21845, 21846}, {21845, 21845, 21846}}, new HashMap<>());
    }
    private static Prior.Ctx e() { return new Prior.Ctx(new int[] {Prior.ESCAPE}, new int[] {1}); }
}
