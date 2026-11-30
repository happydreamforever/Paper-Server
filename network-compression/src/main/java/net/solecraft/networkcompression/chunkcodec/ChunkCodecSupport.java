package net.solecraft.networkcompression.chunkcodec;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Process-wide chunk codec for this server: the shipped prior, this server's block registry and the
 * channel name that tells clients which exact model to use. A client advertises the same name only
 * when its own prior and registry digests are identical, so mismatched builds simply never negotiate.
 */
public final class ChunkCodecSupport {
    public static final String CAPABILITY_PREFIX = "neb:chunk_codec_v1/";
    private static final String PRIOR_RESOURCE = "/net/solecraft/networkcompression/chunkcodec/prior-1.21.11.bin";
    private static volatile ChunkCodecSupport instance;
    private static volatile boolean failed;

    private final ChunkBodyCodec codec;
    private final String capability;
    private final Map<Long, byte[]> cache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) { return size() > 256; }
    };

    private ChunkCodecSupport(ChunkBodyCodec codec, String capability) {
        this.codec = codec; this.capability = capability;
    }

    /** The shared instance, or null when the prior cannot be loaded (the codec stays off then). */
    public static ChunkCodecSupport get() {
        ChunkCodecSupport current = instance;
        if (current != null || failed) return current;
        synchronized (ChunkCodecSupport.class) {
            if (instance == null && !failed) {
                try { instance = load(new NmsBlockInfo()); }
                catch (IOException | RuntimeException | LinkageError unavailable) { failed = true; }
            }
            return instance;
        }
    }

    static ChunkCodecSupport load(BlockInfo info) throws IOException {
        byte[] priorBytes;
        try (InputStream in = ChunkCodecSupport.class.getResourceAsStream(PRIOR_RESOURCE)) {
            if (in == null) throw new IOException("Missing chunk prior");
            priorBytes = in.readAllBytes();
        }
        Prior prior = Prior.read(new java.io.ByteArrayInputStream(priorBytes));
        return new ChunkCodecSupport(new ChunkBodyCodec(prior, info), CAPABILITY_PREFIX + digest(priorBytes, info));
    }

    /** First 8 bytes of SHA-256 over the codec format, the prior file and the registry fingerprint, in hex. */
    static String digest(byte[] priorBytes, BlockInfo info) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update((byte) ChunkBodyCodec.FORMAT);
            sha.update(priorBytes);
            sha.update(ByteBuffer.allocate(8).putLong(info.fingerprint()).array());
            return HexFormat.of().formatHex(Arrays.copyOf(sha.digest(), 8));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    /** Channel clients advertise (in minecraft:register) when they can decode this exact codec. */
    public String capability() { return capability; }

    /** Capability prefix of the baseline (client-side world generation) coding; the name adds a digest of the codec and the game version. */
    public static final String BASELINE_PREFIX = "neb:baseline_v2/";

    /** Channel clients advertise when they also generate the same baseline world; it changes with the codec or Minecraft version. */
    public String baselineCapability() {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(capability.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            sha.update((byte) ChunkBodyCodec.BASELINE_FORMAT);
            sha.update(BASELINE_GENERATOR.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return BASELINE_PREFIX + HexFormat.of().formatHex(Arrays.copyOf(sha.digest(), 8));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    /** Bump when generation order or region layout changes; both ends hash it into the capability. */
    static final String BASELINE_GENERATOR = "1.21.11/fresh-8x8-canonical-mixed/v15";

    public static String baselineGenerator() { return BASELINE_GENERATOR; }

    /** Bytes at the front of a fingerprint that are checked chunk by chunk: those over light and block entities. */
    public static final int CHECKED_BY_CHUNK = 2;

    /**
     * One value for the block terrain of a whole region: its chunks' fingerprints without their first
     * {@link #CHECKED_BY_CHUNK} bytes, row by row, each preceded by its length. Blocks and biomes come out the
     * same on both ends; light and block entities differ in some chunks, so those are told one by one
     * ({@link #regionParts}).
     */
    public static long regionDigest(byte[][] fingerprints) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (byte[] fingerprint : fingerprints) {
                sha.update((byte) fingerprint.length);
                sha.update(fingerprint, CHECKED_BY_CHUNK, fingerprint.length - CHECKED_BY_CHUNK);
            }
            return ByteBuffer.wrap(sha.digest()).getLong();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    /** The first {@link #CHECKED_BY_CHUNK} bytes of each fingerprint, row by row. */
    public static byte[] regionParts(byte[][] fingerprints) {
        byte[] parts = new byte[fingerprints.length * CHECKED_BY_CHUNK];
        for (int i = 0; i < fingerprints.length; i++) System.arraycopy(fingerprints[i], 0, parts, i * CHECKED_BY_CHUNK, CHECKED_BY_CHUNK);
        return parts;
    }

    /** Encodes against the parts of {@code baseline} named by {@code use}, verified; null when it cannot be coded. */
    public byte[] encodeWithBaseline(byte[] body, int minY, byte[] baseline, long use) {
        return codec.encodeVerified(body, minY, baseline, use);
    }

    public byte[] decode(byte[] encoded, int minY, byte[] baseline) { return codec.decode(encoded, minY, baseline); }

    /** The body without the terrain hidden from above, or null when nothing would be left out; see {@link SurfaceCut}. */
    public byte[] surfaceOnly(byte[] body, SurfaceCut.Terrain terrain, int minY, int keepFrom) {
        return SurfaceCut.apply(codec, terrain, body, minY, keepFrom);
    }

    /** The chunk body written in the one form both ends use; see {@link ChunkBodyCodec#canonical}. */
    public byte[] canonical(byte[] body) { return codec.canonical(body); }

    /**
     * Fixed part of a chunk fingerprint: one byte over the light arrays, one over the block entities and light
     * masks, a 24-bit mask of mixed sections and one byte over the other sections.
     */
    public static final int FINGERPRINT_HEAD = 6;
    private static final int FINGERPRINT_SECTIONS = 24, SINGLES = 5;

    /**
     * What both ends compare before relying on a baseline chunk: one byte over the light arrays that hold more
     * than one value, one over the block entities and light masks, a mask of the sections holding more than one
     * block state, one byte over all sections of a single state together (mostly sky, but their biomes can differ
     * too), and one byte over each mixed section.
     */
    public static byte[] fingerprint(byte[] baseline) {
        ChunkBodyCodec.Parsed parsed = ChunkBodyCodec.parse(baseline);
        byte[] out = new byte[FINGERPRINT_HEAD + FINGERPRINT_SECTIONS];
        LightModel.Tail tail = LightModel.parse(baseline, parsed.tailStart, parsed.end);
        int light = START, rest = START, mask = 0, length = FINGERPRINT_HEAD, singles = START;
        if (tail == null) light = rest = hash(START, baseline, parsed.tailStart, parsed.end);
        else {
            rest = hash(START, baseline, tail.beStart, tail.masksEnd);
            int array = 0;
            for (int kind = 0; kind < LightModel.KINDS; kind++) {
                long arrays = kind == 0 ? tail.skyMask : tail.blockMask;
                for (int bit = 0; bit < 64; bit++) {
                    if ((arrays >>> bit & 1) == 0) continue;
                    int at = tail.arrayStart[array++];
                    if (LightModel.uniform(baseline, at)) continue;
                    light = (light ^ (kind * 64 + bit)) * 0x01000193;
                    light = hash(light, baseline, at, at + LightModel.ARRAY_BYTES);
                }
            }
        }
        for (int i = 0; i < parsed.sections.size() && i < FINGERPRINT_SECTIONS; i++) {
            var section = parsed.sections.get(i);
            if (section.block.bits == 0) {
                singles = hash(singles, baseline, section.start, section.end);
                continue;
            }
            mask |= 1 << i;
            out[length++] = (byte) fold(baseline, section.start, section.end);
        }
        out[SINGLES] = (byte) mix(singles);
        out[0] = (byte) mix(light);
        out[1] = (byte) mix(rest);
        out[2] = (byte) (mask >>> 16);
        out[3] = (byte) (mask >>> 8);
        out[4] = (byte) mask;
        return Arrays.copyOf(out, length);
    }

    /**
     * The share (0-1) of block cells, over every section, whose block state is the same in both chunk bodies;
     * -1 when they cannot be compared (a container that does not unpack, or a different number of sections).
     */
    public static double identicalBlockShare(byte[] body, byte[] other) { return identicalBlockShare(body, other, null); }

    /**
     * As {@link #identicalBlockShare(byte[], byte[])}, where two states of the same leaf that differ only in the
     * distance to a log count as identical when {@code alike} is given: they look the same.
     */
    public static double identicalBlockShare(byte[] body, byte[] other, LeafUpdates.Leaves alike) {
        List<ChunkBodyCodec.Sec> ours, theirs;
        try {
            ours = ChunkBodyCodec.parse(body).sections;
            theirs = ChunkBodyCodec.parse(other).sections;
        } catch (RuntimeException unreadable) { return -1; }
        if (ours.size() != theirs.size() || ours.isEmpty()) return -1;
        long differing = 0;
        for (int i = 0; i < ours.size(); i++) {
            int[] a = ours.get(i).cells, b = theirs.get(i).cells;
            if (a == null || b == null) return -1;
            for (int cell = 0; cell < ChunkBodyCodec.CELLS; cell++) {
                if (a[cell] == b[cell]) continue;
                if (alike != null) {
                    int kind = alike.kind(a[cell]);
                    if (kind != 0 && kind == alike.kind(b[cell])) continue;
                }
                differing++;
            }
        }
        long cells = (long) ours.size() * ChunkBodyCodec.CELLS;
        return (cells - differing) / (double) cells;
    }

    /** Which parts of a baseline chunk may be relied on, given both ends' fingerprints. */
    public static long trusted(byte[] ours, byte[] theirs) {
        long use = (ours[0] == theirs[0] ? ChunkBodyCodec.USE_LIGHT : 0) | (ours[1] == theirs[1] ? ChunkBodyCodec.USE_REST : 0);
        int a = FINGERPRINT_HEAD, b = FINGERPRINT_HEAD;
        for (int i = 0; i < FINGERPRINT_SECTIONS; i++) {
            boolean mine = mixed(ours, i), other = mixed(theirs, i);
            if (mine == other && (mine ? ours[a] == theirs[b] : ours[SINGLES] == theirs[SINGLES])) use |= 1L << i;
            if (mine) a++;
            if (other) b++;
        }
        return use;
    }

    private static boolean mixed(byte[] fingerprint, int section) {
        return (fingerprint[4 - section / 8] >>> (section % 8) & 1) != 0;
    }

    private static final int START = 0x811c9dc5;

    /** Sixteen bits over a part of a body. */
    private static int fold(byte[] bytes, int from, int to) { return mix(hash(START, bytes, from, to)); }

    private static int hash(int hash, byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) hash = (hash ^ (bytes[i] & 0xff)) * 0x01000193;
        return hash;
    }

    /**
     * The final mixing matters: without it a single changed block went unnoticed in a one-byte check about
     * one time in 25 instead of one in 256.
     */
    private static int mix(int hash) {
        hash = (hash ^ (hash >>> 16)) * 0x85ebca6b;
        hash = (hash ^ (hash >>> 13)) * 0xc2b2ae35;
        return (hash ^ (hash >>> 16)) & 0xffff;
    }

    /** Inverse of {@link #encode}; used by tests and diagnostics. */
    public byte[] decode(byte[] encoded, int minY) { return codec.decode(encoded, minY); }

    /**
     * Encoded form of a chunk body (everything after X/Z), verified by decoding it again, or null when it
     * cannot be coded. Results are shared between players because the output depends only on the input.
     */
    public byte[] encode(byte[] body, long hash, int minY) {
        long key = hash * 31 + minY;
        synchronized (cache) {
            byte[] hit = cache.get(key);
            if (hit != null) return hit;
        }
        byte[] encoded = codec.encodeVerified(body, minY);
        if (encoded != null) synchronized (cache) { cache.put(key, encoded); }
        return encoded;
    }
}
