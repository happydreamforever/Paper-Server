package net.solecraft.networkcompression.chunkcodec;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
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
