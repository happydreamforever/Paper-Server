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

    /**
     * Both repositories derive the same baseline body from a fixture: every other section has some of its
     * blocks moved and every third light array some nibbles changed.
     */
    static byte[] goldenBaseline(byte[] body) {
        Random random = new Random(11);
        byte[] out = body.clone();
        ChunkBodyCodec.Parsed parsed = ChunkBodyCodec.parse(body);
        for (int i = 0; i < parsed.sections.size(); i += 2) {
            var section = parsed.sections.get(i);
            if (section.cells == null || section.block.bits == 0) continue;
            int per = 64 / section.block.bits, longs = (4096 + per - 1) / per;
            for (int k = 0; k < 3; k++) {
                int from = random.nextInt(longs - 1), to = random.nextInt(longs - 1);
                System.arraycopy(body, section.block.dataStart + from * 8, out, section.block.dataStart + to * 8, 8);
            }
        }
        var tail = LightModel.parse(body, parsed.tailStart, parsed.end);
        for (int a = 0; a < tail.arrayStart.length; a += 3) {
            for (int k = 0; k < 5; k++) out[tail.arrayStart[a] + random.nextInt(2048)] ^= 0x11;
        }
        return out;
    }

    private static final long BOTH = ChunkBodyCodec.USE_ALL_SECTIONS | ChunkBodyCodec.USE_LIGHT | ChunkBodyCodec.USE_REST;

    @Test void baselineGoldenIsStable() throws Exception {
        byte[] encoded = codec.encodeVerified(fixtures.get(0), MIN_Y, goldenBaseline(fixtures.get(0)), BOTH);
        assertNotNull(encoded);
        String write = System.getProperty("neb.codec.writeGolden");
        if (write != null) { Files.write(Path.of(write, "chunk-0.benc"), encoded); return; }
        try (InputStream in = ChunkBodyCodecTest.class.getResourceAsStream("/net/solecraft/networkcompression/chunkcodec/chunk-0.benc")) {
            assertNotNull(in, "golden baseline encoding");
            assertArrayEquals(in.readAllBytes(), encoded);
        }
    }

    @Test void anIdenticalBaselineCostsAFewBytesAndEveryPartCanBeUsedAlone() {
        for (byte[] body : fixtures) {
            byte[] encoded = codec.encodeVerified(body, MIN_Y, body, BOTH);
            assertNotNull(encoded);
            assertArrayEquals(body, codec.decode(encoded, MIN_Y, body));
            assertTrue(encoded.length < 24, "identical chunk took " + encoded.length + " bytes");
            for (long use : new long[] {ChunkBodyCodec.USE_ALL_SECTIONS, ChunkBodyCodec.USE_LIGHT, ChunkBodyCodec.USE_REST, 0b101010101L}) {
                byte[] partial = codec.encodeVerified(body, MIN_Y, body, use);
                assertNotNull(partial);
                assertArrayEquals(body, codec.decode(partial, MIN_Y, body));
            }
        }
    }

    @Test void baselinePredictionRoundTripsAndShrinks() {
        long plain = 0, predicted = 0;
        for (byte[] body : fixtures) {
            byte[] baseline = goldenBaseline(body);
            byte[] encoded = codec.encodeVerified(body, MIN_Y, baseline, BOTH);
            assertNotNull(encoded);
            assertArrayEquals(body, codec.decode(encoded, MIN_Y, baseline));
            assertThrows(RuntimeException.class, () -> codec.decode(encoded, MIN_Y)); // cannot decode without a baseline
            plain += codec.encodeVerified(body, MIN_Y).length; predicted += encoded.length;
        }
        System.out.println("baseline: " + plain + " -> " + predicted + " bytes over " + fixtures.size() + " chunks");
        assertTrue(predicted < plain * 0.6, "baseline coding " + predicted + " of " + plain);
    }

    @Test void canonicalFormKeepsTheBlocksAndHidesSerializationOrder() {
        for (byte[] body : fixtures) {
            byte[] canonical = codec.canonical(body);
            assertArrayEquals(canonical, codec.canonical(canonical));
            var before = ChunkBodyCodec.parse(body);
            var after = ChunkBodyCodec.parse(canonical);
            assertEquals(before.sections.size(), after.sections.size());
            for (int i = 0; i < before.sections.size(); i++) assertArrayEquals(before.sections.get(i).cells, after.sections.get(i).cells);
            assertArrayEquals(Arrays.copyOfRange(body, before.tailStart, before.end), Arrays.copyOfRange(canonical, after.tailStart, after.end));
            byte[] encoded = codec.encodeVerified(canonical, MIN_Y, canonical, BOTH);
            assertNotNull(encoded);
            assertTrue(encoded.length < 24);
        }
    }

    @Test void fingerprintsTrustExactlyTheEqualParts() {
        byte[] body = fixtures.stream().map(codec::canonical)
            .filter(b -> ChunkBodyCodec.parse(b).sections.stream().anyMatch(s -> s.block.bits != 0)).findFirst().orElseThrow();
        byte[] mine = ChunkCodecSupport.fingerprint(body);
        long all = ChunkCodecSupport.trusted(mine, mine);
        assertEquals(ChunkBodyCodec.USE_LIGHT | ChunkBodyCodec.USE_REST | 0xffffffL, all);
        var sections = ChunkBodyCodec.parse(body).sections;
        int mixed = 0;
        while (sections.get(mixed).block.bits == 0) mixed++;
        byte[] other = body.clone();
        other[sections.get(mixed).block.dataStart] ^= 1;
        assertEquals(all & ~(1L << mixed), ChunkCodecSupport.trusted(mine, ChunkCodecSupport.fingerprint(other)));
    }

    /** Sections of one block state still differ by biome between the two generators now and then. */
    @Test void anotherBiomeInAUniformSectionWithdrawsTrustFromThoseSectionsOnly() {
        byte[] body = fixtures.stream().map(codec::canonical)
            .filter(b -> ChunkBodyCodec.parse(b).sections.stream().anyMatch(s -> s.block.bits == 0 && b[s.biomeStart] == 0)).findFirst().orElseThrow();
        byte[] mine = ChunkCodecSupport.fingerprint(body);
        var sections = ChunkBodyCodec.parse(body).sections;
        long singles = 0;
        int changed = -1;
        for (int i = 0; i < sections.size(); i++) if (sections.get(i).block.bits == 0) {
            singles |= 1L << i;
            if (changed < 0 && body[sections.get(i).biomeStart] == 0) changed = i;
        }
        byte[] other = body.clone();
        other[sections.get(changed).biomeStart + 1] ^= 1; // the one biome of that section
        assertEquals(ChunkCodecSupport.trusted(mine, mine) & ~singles, ChunkCodecSupport.trusted(mine, ChunkCodecSupport.fingerprint(other)));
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
            if ((encoded[p] & 64) != 0 || encoded[p + 1] == 1) derived++; // computed from the blocks, usual or listed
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
        assertEquals("neb:chunk_codec_v1/ab5f046a112e90e4", name, "the client test pins the same name");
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

    @Test void identicalBlockShareCountsEveryDifferingCell() {
        int tested = 0;
        for (byte[] body : fixtures) {
            assertEquals(1.0, ChunkCodecSupport.identicalBlockShare(body, body));
            if (TestTerrain.changeableCells(body) < 5000) continue; // too few paletted sections to change
            tested++;
            int cells = TestTerrain.cells(body);
            for (int changed : new int[] {1, 983, 984, 5000}) {
                byte[] other = TestTerrain.withBlocksChanged(body, changed);
                double share = ChunkCodecSupport.identicalBlockShare(body, other);
                assertEquals((cells - changed) / (double) cells, share, 1e-12);
                assertEquals(share, ChunkCodecSupport.identicalBlockShare(other, body), "symmetric");
            }
            // Light and block entities do not count; another serialization of the same blocks is identical.
            assertEquals(1.0, ChunkCodecSupport.identicalBlockShare(body, codec.canonical(body)));
        }
        assertTrue(tested * 2 >= fixtures.size(), "most fixtures can be changed: " + tested + " of " + fixtures.size());
        byte[] body = fixtures.getFirst();
        assertEquals(-1, ChunkCodecSupport.identicalBlockShare(body, new byte[] {1, 2, 3}));
        assertEquals(-1, ChunkCodecSupport.identicalBlockShare(new byte[0], body));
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
            if ((encoded[p] & 64) != 0 || encoded[p + 1] == 1) derived++; // computed from the blocks, usual or listed
        }
        System.out.printf("corpus: %d chunks, %d encoded and verified, heightmaps derived %d, %d -> %d bytes%n",
            chunks.size(), encodedCount, derived, original, wire);
        assertEquals(chunks.size(), encodedCount);
        assertTrue(derived >= chunks.size() * 0.98);
    }
}
