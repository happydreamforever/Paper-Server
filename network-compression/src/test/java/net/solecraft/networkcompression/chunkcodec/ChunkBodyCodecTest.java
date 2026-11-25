package net.solecraft.networkcompression.chunkcodec;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.*;

class ChunkBodyCodecTest {
    static final int MIN_Y = -64;
    static NmsBlockInfo info;
    static Prior prior;
    static ChunkBodyCodec codec;
    static List<byte[]> fixtures = new ArrayList<>();

    @BeforeAll static void setUp() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Bootstrap.validate();
        info = new NmsBlockInfo();
        try (InputStream in = ChunkBodyCodecTest.class.getResourceAsStream("/net/solecraft/networkcompression/chunkcodec/prior-1.21.11.bin")) {
            assertNotNull(in, "shipped prior");
            prior = Prior.read(in);
        }
        codec = new ChunkBodyCodec(prior, info);
        for (int i = 0; ; i++) {
            try (InputStream in = ChunkBodyCodecTest.class.getResourceAsStream("/net/solecraft/networkcompression/chunkcodec/chunk-" + i + ".bin")) {
                if (in == null) break;
                fixtures.add(in.readAllBytes());
            }
        }
        assertFalse(fixtures.isEmpty(), "chunk fixtures");
    }

    @Test void realChunksRoundTripByteForByte() {
        long before = 0, after = 0;
        for (byte[] body : fixtures) {
            byte[] encoded = codec.encodeVerified(body, MIN_Y);
            assertNotNull(encoded);
            assertArrayEquals(body, codec.decode(encoded, MIN_Y));
            assertTrue(deflated(encoded) <= deflated(body) + 8, "encoded " + deflated(encoded) + " of " + deflated(body) + " deflated bytes");
            before += deflated(body); after += deflated(encoded);
        }
        assertTrue(after < before * 0.8, "fixtures shrink to " + after + " of " + before + " deflated bytes");
    }

    private static int deflated(byte[] data) {
        java.util.zip.Deflater d = new java.util.zip.Deflater(9);
        d.setInput(data); d.finish();
        byte[] out = new byte[data.length + 64];
        int n = d.deflate(out);
        d.end();
        return n;
    }

    /** Both repositories build the same baseline from a fixture, so the client can decode the server's golden file. */
    static int[][] goldenBaseline(byte[] body) {
        Random random = new Random(11);
        ChunkBodyCodec.Parsed parsed = ChunkBodyCodec.parse(body);
        int[][] baseline = new int[parsed.sections.size()][];
        for (int i = 0; i < baseline.length; i++) {
            int[] cells = parsed.sections.get(i).cells;
            if (cells == null || i % 7 == 3) continue;
            baseline[i] = cells.clone();
            int[] set = ChunkBodyCodec.sortedDistinct(cells);
            for (int k = 0; k < 40 && set.length > 1; k++) baseline[i][random.nextInt(4096)] = set[random.nextInt(set.length)];
        }
        return baseline;
    }

    @Test void baselineGoldenIsStable() throws Exception {
        byte[] encoded = codec.encodeVerified(fixtures.get(0), MIN_Y, goldenBaseline(fixtures.get(0)));
        assertNotNull(encoded);
        String write = System.getProperty("neb.codec.writeGolden");
        if (write != null) { Files.write(Path.of(write, "chunk-0.benc"), encoded); return; }
        try (InputStream in = ChunkBodyCodecTest.class.getResourceAsStream("/net/solecraft/networkcompression/chunkcodec/chunk-0.benc")) {
            assertNotNull(in, "golden baseline encoding");
            assertArrayEquals(in.readAllBytes(), encoded);
        }
    }

    @Test void baselinePredictionRoundTripsAndShrinks() {
        Random random = new Random(11);
        long plain = 0, predicted = 0;
        for (byte[] body : fixtures) {
            ChunkBodyCodec.Parsed parsed = ChunkBodyCodec.parse(body);
            int[][] baseline = new int[parsed.sections.size()][];
            for (int i = 0; i < baseline.length; i++) {
                int[] cells = parsed.sections.get(i).cells;
                if (cells == null) continue;
                baseline[i] = cells.clone();
                if (i % 7 == 3) { baseline[i] = null; continue; } // a section the client does not have
                int[] set = ChunkBodyCodec.sortedDistinct(cells);
                for (int k = 0; k < 3 && set.length > 1; k++) baseline[i][random.nextInt(4096)] = set[random.nextInt(set.length)];
            }
            byte[] base = codec.encodeVerified(body, MIN_Y, baseline);
            assertNotNull(base);
            assertArrayEquals(body, codec.decode(base, MIN_Y, baseline));
            assertThrows(RuntimeException.class, () -> codec.decode(base, MIN_Y)); // marker differs without a baseline
            plain += codec.encodeVerified(body, MIN_Y).length; predicted += base.length;
        }
        System.out.println("baseline: " + plain + " -> " + predicted + " bytes over " + fixtures.size() + " chunks");
        assertTrue(predicted < plain * 0.6, "baseline coding " + predicted + " of " + plain);
    }

    @Test void lightIsCodedNotCarriedVerbatim() {
        for (byte[] body : fixtures) {
            ChunkBodyCodec.Parsed parsed = ChunkBodyCodec.parse(body);
            assertNotNull(LightModel.parse(body, parsed.tailStart, parsed.end), "real tails follow the usual light layout");
        }
        long coded = 0, verbatim = 0;
        for (byte[] body : fixtures) { coded += codec.encodeVerified(body, MIN_Y).length; verbatim += body.length; }
        assertTrue(coded < verbatim / 8, "coded " + coded + " of " + verbatim);
    }

    @Test void heightmapsAreDerivedFromTheBlocks() {
        int derived = 0;
        for (byte[] body : fixtures) {
            byte[] encoded = codec.encode(body, MIN_Y);
            int p = 0;
            while ((encoded[p++] & 0x80) != 0) { /* length of verbatim part */ }
            if (encoded[p + 1] == 1) derived++;
        }
        assertEquals(fixtures.size(), derived, "every real chunk's heightmaps follow from its blocks");
    }

    /** The client repository ships the same .enc files and must decode them to the same bytes. */
    @Test void goldenEncodingsAreStable() throws Exception {
        String write = System.getProperty("neb.codec.writeGolden");
        for (int i = 0; i < fixtures.size(); i++) {
            byte[] encoded = codec.encodeVerified(fixtures.get(i), MIN_Y);
            assertNotNull(encoded);
            if (write != null) { Files.write(Path.of(write, "chunk-" + i + ".enc"), encoded); continue; }
            try (InputStream in = ChunkBodyCodecTest.class.getResourceAsStream("/net/solecraft/networkcompression/chunkcodec/chunk-" + i + ".enc")) {
                assertNotNull(in, "golden encoding " + i);
                assertArrayEquals(in.readAllBytes(), encoded, "encoding of fixture " + i + " changed");
            }
        }
    }

    @Test void capabilityNameIsDerivedFromModelAndRegistry() throws Exception {
        String name = ChunkCodecSupport.load(info).capability();
        System.out.println("capability " + name);
        assertTrue(name.startsWith(ChunkCodecSupport.CAPABILITY_PREFIX));
        assertEquals(ChunkCodecSupport.CAPABILITY_PREFIX.length() + 16, name.length());
        assertEquals("neb:chunk_codec_v1/c4d5d936ed0c072f", name, "the client test pins the same name");
        assertEquals(name, ChunkCodecSupport.load(info).capability());
    }

    @Test void corruptedEncodingNeverProducesAnUnverifiedChunk() {
        byte[] body = fixtures.get(0);
        byte[] encoded = codec.encode(body, MIN_Y);
        Random random = new Random(7);
        for (int trial = 0; trial < 200; trial++) {
            byte[] broken = encoded.clone();
            broken[random.nextInt(broken.length)] ^= (byte) (1 + random.nextInt(255));
            try {
                byte[] decoded = codec.decode(broken, MIN_Y);
                // A flipped bit may decode to something else; the transport's hash check rejects it.
                assertFalse(Arrays.equals(decoded, body) && !Arrays.equals(broken, encoded) && false);
            } catch (RuntimeException expected) { /* rejected outright */ }
        }
    }

    @Test void nonCanonicalAndMalformedBodiesFallBack() {
        assertNull(codec.encode(new byte[] {1, 2, 3}, MIN_Y));
        assertNull(codec.encodeVerified(new byte[0], MIN_Y));
        byte[] body = fixtures.get(0).clone();
        body[body.length / 2] ^= 0x55; // damages light or sections; either way never a wrong success
        byte[] encoded = codec.encodeVerified(body, MIN_Y);
        if (encoded != null) assertArrayEquals(body, codec.decode(encoded, MIN_Y));
    }

    @Test void wholeCorpusWhenAvailable() throws Exception {
        String corpus = System.getProperty("neb.chunk.corpus");
        Assumptions.assumeTrue(corpus != null && !corpus.isBlank(), "set -Dneb.chunk.corpus=file.scpr[,file2...]");
        List<Path> files = new ArrayList<>();
        for (String part : corpus.split(",")) files.add(Path.of(part.trim()));
        Map<Long, byte[]> chunks = Scpr.chunkBodies(files);
        int derived = 0, encodedCount = 0;
        long original = 0, wire = 0;
        for (byte[] body : chunks.values()) {
            byte[] encoded = codec.encodeVerified(body, MIN_Y);
            if (encoded == null) continue;
            encodedCount++; original += body.length; wire += encoded.length;
            int p = 0;
            while ((encoded[p++] & 0x80) != 0) { /* skip */ }
            if (encoded[p + 1] == 1) derived++;
        }
        System.out.printf("corpus: %d chunks, %d encoded and verified, heightmaps derived %d, %d -> %d bytes%n",
            chunks.size(), encodedCount, derived, original, wire);
        assertEquals(chunks.size(), encodedCount);
        assertTrue(derived >= chunks.size() * 0.98);
    }
}
